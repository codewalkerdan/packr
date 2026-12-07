/*
 * Copyright 2020 See AUTHORS file
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.badlogicgames.packr;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Creates an AOT cache (JEP 483, Java 24+) that makes the bundled app start faster.
 * <p>
 * The JVM records which classes the app loads and links in a training run, and then creates the cache from that recording. Both steps run the bundle's own
 * launcher, so the JVM options and classpath match the ones used at runtime exactly, which the JVM requires to use the cache. This is why the cache can
 * only be created for the platform packr runs on.
 */
final class PackrAot {

	 /**
	  * The AOT cache file name, in the resources folder, which is the launcher's working directory.
	  */
	 static final String AOT_CACHE_FILENAME = "packr.aot";

	 /**
	  * The training run's recording, deleted after the cache is created.
	  */
	 static final String AOT_CONFIGURATION_FILENAME = "packr.aotconf";

	 static final int DEFAULT_TRAINING_TIMEOUT_SECONDS = 60;

	 static final int MINIMUM_JAVA_VERSION = 24;

	 private static final String TRAINING_LAUNCHER_CONFIG = "packr-aot-training.json";
	 private static final String CREATE_LAUNCHER_CONFIG = "packr-aot-create.json";
	 private static final long CREATE_TIMEOUT_MINUTES = 10;

	 private PackrAot () {
	 }

	 /**
	  * Creates the AOT cache if {@link PackrConfig#aotCache} is set and it's possible, and adds it to the launcher configuration. Otherwise prints why the
	  * bundle has no AOT cache.
	  *
	  * @param config the packr config
	  * @param output the bundle's folders
	  * @param jrePath the bundled JRE's path relative to the resources folder
	  *
	  * @throws IOException if an IO error occurs
	  */
	 static void createAotCache (PackrConfig config, PackrOutput output, String jrePath) throws IOException {
		  if (!config.aotCache) {
				return;
		  }
		  Optional<String> reasonNotPossible = reasonAotCacheNotPossible(config, output.resourcesFolder().resolve(jrePath));
		  if (reasonNotPossible.isPresent()) {
				System.out.println("Warning: not creating an AOT cache, " + reasonNotPossible.get());
				return;
		  }

		  Path bundleRoot = config.outDir.toPath();
		  Set<Path> filesBeforeTraining = listAllPaths(bundleRoot);
		  Path resourcesFolder = output.resourcesFolder();
		  Path executable = output.executableFolder().resolve(config.executable + (config.platform == PackrConfig.Platform.Windows64 ? ".exe" : ""));
		  try {
				if (!train(config, executable, resourcesFolder)) {
					 return;
				}
				if (!create(config, executable, resourcesFolder)) {
					 return;
				}
				Files.writeString(resourcesFolder.resolve(config.executable + ".json"),
					 Packr.createLauncherConfig(config, List.of("-XX:AOTCache=" + AOT_CACHE_FILENAME)));
				System.out.println("Created the AOT cache " + AOT_CACHE_FILENAME + " (" + Files.size(resourcesFolder.resolve(AOT_CACHE_FILENAME)) / 1024 / 1024
					 + " MiB)");
		  } finally {
				removeFilesCreatedByTraining(config, bundleRoot, filesBeforeTraining);
		  }
	 }

	 /**
	  * @return why an AOT cache can't be created for this bundle, or empty if it can
	  */
	 static Optional<String> reasonAotCacheNotPossible (PackrConfig config, Path bundledJre) throws IOException {
		  if (config.platform != PackrConfig.Platform.current()) {
				return Optional.of("it can only be created for the platform packr runs on, because packr has to run the app once");
		  }
		  Optional<PackrJlink.JavaRelease> release = PackrJlink.JavaRelease.read(bundledJre);
		  if (release.isEmpty()) {
				return Optional.of("the Java version of the bundled JRE is unknown, the AOT cache needs Java " + MINIMUM_JAVA_VERSION + " or newer");
		  }
		  if (release.get().featureVersion() < MINIMUM_JAVA_VERSION) {
				return Optional.of("it needs Java " + MINIMUM_JAVA_VERSION + " or newer, the bundled JRE is Java " + release.get().featureVersion());
		  }
		  return Optional.empty();
	 }

	 /**
	  * Runs the app with the JVM recording what it loads, until the app exits or the training timeout passes.
	  *
	  * @return true if the JVM saved the recording
	  */
	 private static boolean train (PackrConfig config, Path executable, Path resourcesFolder) throws IOException {
		  int timeoutSeconds = config.aotTrainingTimeout != null ? config.aotTrainingTimeout : DEFAULT_TRAINING_TIMEOUT_SECONDS;
		  System.out.println("Running the app to train the AOT cache, for up to " + timeoutSeconds + " seconds ...");
		  Files.writeString(resourcesFolder.resolve(TRAINING_LAUNCHER_CONFIG),
			  Packr.createLauncherConfig(config, List.of("-XX:AOTMode=record", "-XX:AOTConfiguration=" + AOT_CONFIGURATION_FILENAME)));

		  List<String> command = launcherCommand(executable, TRAINING_LAUNCHER_CONFIG, config.aotTrainingArgs);
		  RunResult result = run(config, command, resourcesFolder, timeoutSeconds, TimeUnit.SECONDS);
		  if (result.stopped()) {
				System.out.println("Stopped the AOT training run after " + timeoutSeconds + " seconds");
		  }

		  if (!Files.exists(resourcesFolder.resolve(AOT_CONFIGURATION_FILENAME))) {
				String hint = result.stopped() && config.platform == PackrConfig.Platform.Windows64
					? "On Windows the app has to exit by itself before the training timeout, e.g. by passing it --aotTrainingArgs that make it exit after warming up."
					: "The app has to exit normally, or be stopped by the training timeout.";
				System.out.println("Warning: not creating an AOT cache, the training run didn't save its recording. " + hint + " App output:\n" + result.output());
				return false;
		  }
		  return true;
	 }

	 /**
	  * Creates the AOT cache from the training run's recording.
	  *
	  * @return true if the cache was created
	  */
	 private static boolean create (PackrConfig config, Path executable, Path resourcesFolder) throws IOException {
		  System.out.println("Creating the AOT cache ...");
		  Files.writeString(resourcesFolder.resolve(CREATE_LAUNCHER_CONFIG), Packr.createLauncherConfig(config,
			  List.of("-XX:AOTMode=create", "-XX:AOTConfiguration=" + AOT_CONFIGURATION_FILENAME, "-XX:AOTCache=" + AOT_CACHE_FILENAME)));

		  RunResult result = run(config, launcherCommand(executable, CREATE_LAUNCHER_CONFIG, List.of()), resourcesFolder, CREATE_TIMEOUT_MINUTES,
			  TimeUnit.MINUTES);
		  if (!Files.exists(resourcesFolder.resolve(AOT_CACHE_FILENAME))) {
				System.out.println("Warning: creating the AOT cache failed. Output:\n" + result.output());
				return false;
		  }
		  return true;
	 }

	 /**
	  * The launcher command that uses the given configuration file and passes {@code appArgs} to the app.
	  */
	 static List<String> launcherCommand (Path executable, String launcherConfig, List<String> appArgs) {
		  List<String> command = new ArrayList<>(List.of(executable.toAbsolutePath().toString(), "-c", "--config", launcherConfig, "--"));
		  if (appArgs != null) {
				command.addAll(appArgs);
		  }
		  return command;
	 }

	 /**
	  * The result of running the launcher.
	  *
	  * @param output what the process printed
	  * @param stopped true if the process was stopped because it ran longer than the timeout
	  */
	 private record RunResult(String output, boolean stopped) {
	 }

	 private static RunResult run (PackrConfig config, List<String> command, Path workingDirectory, long timeout, TimeUnit timeoutUnit)
		 throws IOException {
		  if (config.verbose) {
				System.out.println("  # " + String.join(" ", command));
		  }
		  Path outputFile = Files.createTempFile("packr-aot", ".log");
		  try {
				Process process = new ProcessBuilder(command).directory(workingDirectory.toFile())
					 .redirectErrorStream(true)
					 .redirectOutput(outputFile.toFile())
					 .start();
				boolean stopped = false;
				try {
					 if (!process.waitFor(timeout, timeoutUnit)) {
						  stopped = true;
						  // On Linux and macOS this is SIGTERM, so the JVM shuts down normally and saves the training recording. On Windows it ends the process.
						  process.destroy();
						  if (!process.waitFor(1, TimeUnit.MINUTES)) {
								process.destroyForcibly().waitFor();
						  }
					 }
				} catch (InterruptedException exception) {
					 process.destroyForcibly();
					 Thread.currentThread().interrupt();
					 throw new IOException("Interrupted while running " + command.get(0), exception);
				}
				String output = Files.readString(outputFile, StandardCharsets.UTF_8);
				if (config.verbose) {
					 System.out.println(output);
				}
				return new RunResult(output, stopped);
		  } finally {
				Files.deleteIfExists(outputFile);
		  }
	 }

	 private static Set<Path> listAllPaths (Path directory) throws IOException {
		  try (Stream<Path> paths = Files.walk(directory)) {
				return paths.collect(Collectors.toSet());
		  }
	 }

	 /**
	  * Deletes the temporary launcher configurations and recording, and anything else the app created in the bundle during the training run, like log files,
	  * so they don't get distributed. Keeps the AOT cache.
	  */
	 private static void removeFilesCreatedByTraining (PackrConfig config, Path bundleRoot, Set<Path> filesBeforeTraining) throws IOException {
		  List<Path> createdPaths;
		  try (Stream<Path> paths = Files.walk(bundleRoot)) {
				createdPaths = paths.filter(path -> !filesBeforeTraining.contains(path))
					 // Only the top-most new paths, their content is deleted with them
					 .filter(path -> filesBeforeTraining.contains(path.getParent()))
					 .filter(path -> !path.getFileName().toString().equals(AOT_CACHE_FILENAME))
					 .sorted(Comparator.naturalOrder())
					 .toList();
		  }
		  for (Path path : createdPaths) {
				String filename = path.getFileName().toString();
				boolean isPackrFile = filename.equals(AOT_CONFIGURATION_FILENAME) || filename.equals(TRAINING_LAUNCHER_CONFIG)
					|| filename.equals(CREATE_LAUNCHER_CONFIG);
				if (!isPackrFile) {
					 System.out.println("Removing '" + bundleRoot.relativize(path) + "', which the app created during the AOT training run");
				} else if (config.verbose) {
					 System.out.println("  # Removing '" + bundleRoot.relativize(path) + "'");
				}
				if (Files.isDirectory(path)) {
					 PackrFileUtils.deleteDirectory(path);
				} else {
					 Files.deleteIfExists(path);
				}
		  }
	 }
}
