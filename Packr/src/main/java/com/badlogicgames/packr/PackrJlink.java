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
 *
 */

package com.badlogicgames.packr;

import java.io.File;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.spi.ToolProvider;
import java.util.stream.Collectors;

/**
 * Creates a minimized JRE from a Java 9+ JDK with jlink, containing only the modules the application needs.
 * <p>
 * Used for the {@code soft} and {@code hard} minimization profiles. Java 8 JDKs, which have no modules, keep using the file removal profiles in
 * {@link PackrReduce}.
 */
final class PackrJlink {

	 /**
	  * Modules that are often used through reflection or service loading, so jdeps can't see them. The {@code soft} profile adds the ones the JDK has.
	  */
	 static final List<String> SOFT_PROFILE_EXTRA_MODULES = List.of("jdk.charsets", "jdk.crypto.ec", "jdk.localedata", "jdk.unsupported", "jdk.zipfs");

	 private PackrJlink () {
	 }

	 /**
	  * What the {@code release} file of a JDK or JRE says about it.
	  *
	  * @param featureVersion the major Java version, e.g. 21
	  * @param modules the modules in the JDK, empty for Java 8
	  */
	 record JavaRelease(int featureVersion, Set<String> modules) {

		  /**
			* Reads {@code <javaHome>/release}.
			*
			* @return the release information, or empty if there's no release file or it has no Java version
			*/
		  static Optional<JavaRelease> read (Path javaHome) throws IOException {
				Path releaseFile = javaHome.resolve("release");
				if (!Files.isRegularFile(releaseFile)) {
					 return Optional.empty();
				}
				return parse(Files.readAllLines(releaseFile, StandardCharsets.UTF_8));
		  }

		  static Optional<JavaRelease> parse (List<String> releaseFileLines) {
				int featureVersion = 0;
				Set<String> modules = new TreeSet<>();
				for (String line : releaseFileLines) {
					 if (line.startsWith("JAVA_VERSION=")) {
						  featureVersion = parseFeatureVersion(unquote(line.substring("JAVA_VERSION=".length())));
					 } else if (line.startsWith("MODULES=")) {
						  modules.addAll(Arrays.asList(unquote(line.substring("MODULES=".length())).split("\\s+")));
						  modules.remove("");
					 }
				}
				return featureVersion == 0 ? Optional.empty() : Optional.of(new JavaRelease(featureVersion, modules));
		  }

		  private static String unquote (String value) {
				return value.replace("\"", "").trim();
		  }

		  /**
			* Parses "1.8.0_332" as 8 and "21.0.5" or "25" as 21 or 25.
			*/
		  private static int parseFeatureVersion (String version) {
				String withoutLegacyPrefix = version.startsWith("1.") ? version.substring(2) : version;
				int end = 0;
				while (end < withoutLegacyPrefix.length() && Character.isDigit(withoutLegacyPrefix.charAt(end))) {
					 end++;
				}
				return end == 0 ? 0 : Integer.parseInt(withoutLegacyPrefix.substring(0, end));
		  }
	 }

	 /**
	  * @return true if {@code minimizeJre} names a profile that is done with jlink for Java 9+ JDKs
	  */
	 static boolean isJlinkProfile (String minimizeJre) {
		  return "soft".equals(minimizeJre) || "hard".equals(minimizeJre);
	 }

	 /**
	  * Creates a minimized JRE in {@code jreOutput} from the JDK in {@code jdkHome}, if the configuration asks for it and it's possible.
	  *
	  * @param config the packr config
	  * @param jdkHome the JDK directory containing bin, lib, and the release file
	  * @param jreOutput the directory to create the JRE in, which must not exist or be empty
	  *
	  * @return true if the JRE was created, false if the caller should bundle {@code jdkHome} as it is
	  *
	  * @throws IOException if jlink fails
	  */
	 static boolean createJre (PackrConfig config, Path jdkHome, Path jreOutput) throws IOException {
		  if (!isJlinkProfile(config.minimizeJre)) {
				return false;
		  }
		  Optional<JavaRelease> release = JavaRelease.read(jdkHome);
		  if (release.isEmpty() || release.get().featureVersion() < 9) {
				// Java 8, minimized with the file removal profiles instead
				return false;
		  }
		  JavaRelease javaRelease = release.get();

		  Path jmods = jdkHome.resolve("jmods");
		  boolean hasJmods = Files.isDirectory(jmods);
		  Path jlinkExecutable = jdkHome.resolve("bin").resolve(config.platform == PackrConfig.Platform.Windows64 ? "jlink.exe" : "jlink");
		  boolean hasJlinkExecutable = Files.isRegularFile(jlinkExecutable);
		  if (!hasJmods && !hasJlinkExecutable) {
				System.out.println("The JRE in '" + jdkHome + "' is already a runtime image without jlink, bundling it without minimizing");
				return false;
		  }

		  boolean canRunTargetJlink = hasJlinkExecutable && config.platform == PackrConfig.Platform.current();
		  boolean canRunOwnJlink = hasJmods && javaRelease.featureVersion() == Runtime.version().feature();
		  if (!canRunTargetJlink && !canRunOwnJlink) {
				System.out.println("Warning: can't run jlink for a Java " + javaRelease.featureVersion() + " JDK for " + config.platform.desc + " on this computer."
					+ " Bundling the JDK without jlink. To minimize it with jlink, run packr on " + config.platform.desc
					+ (hasJmods ? " or with Java " + javaRelease.featureVersion() : "") + ", or pass a JRE created with jlink to --jdk.");
				return false;
		  }

		  List<String> modules = resolveModules(config, javaRelease);
		  boolean generateCdsArchive = false;
		  if (wantsCdsArchive(config, javaRelease)) {
				if (config.platform != PackrConfig.Platform.current()) {
					 System.out.println("Note: not adding the default CDS archive to the JRE, jlink can only create it for the platform packr runs on");
				} else if (!runJlink(config, canRunTargetJlink, jlinkExecutable, List.of("--list-plugins")).contains("--generate-cds-archive")) {
					 System.out.println("Note: not adding the default CDS archive to the JRE, the Java " + javaRelease.featureVersion()
						 + " jlink doesn't support --generate-cds-archive");
				} else {
					 generateCdsArchive = true;
				}
		  }
		  List<String> jlinkArguments = createJlinkArguments(config, javaRelease, hasJmods ? jmods : null, modules, generateCdsArchive, jreOutput);

		  System.out.println("Creating a JRE with jlink, modules: " + String.join(",", modules));
		  Files.createDirectories(jreOutput.getParent());
		  // jlink refuses to write into an existing directory
		  if (Files.isDirectory(jreOutput)) {
				try (var entries = Files.list(jreOutput)) {
					 if (entries.findAny().isEmpty()) {
						  Files.delete(jreOutput);
					 }
				}
		  }

		  String jlinkOutput = runJlink(config, canRunTargetJlink, jlinkExecutable, jlinkArguments);
		  if (config.verbose && !jlinkOutput.isBlank()) {
				System.out.println(jlinkOutput);
		  }

		  Set<String> stillIncluded = findRemovedModulesStillIncluded(config, jreOutput);
		  if (!stillIncluded.isEmpty()) {
				System.out.println("Warning: the JRE still contains the removed modules " + String.join(",", stillIncluded)
					+ ", because other modules in it require them");
		  }
		  return true;
	 }

	 /**
	  * jlink also adds the modules that the requested modules require, so a removed module can still end up in the JRE.
	  *
	  * @return the config's {@code removeModules} that are in the JRE created in {@code jreOutput}
	  */
	 static Set<String> findRemovedModulesStillIncluded (PackrConfig config, Path jreOutput) throws IOException {
		  if (config.removeModules == null || config.removeModules.isEmpty()) {
				return Set.of();
		  }
		  Set<String> jreModules = JavaRelease.read(jreOutput).map(JavaRelease::modules).orElse(Set.of());
		  return config.removeModules.stream().filter(jreModules::contains).collect(Collectors.toCollection(TreeSet::new));
	 }

	 /**
	  * Determines the modules to put in the JRE: the ones the classpath uses according to jdeps, for the {@code soft} profile
	  * {@link #SOFT_PROFILE_EXTRA_MODULES}, without the config's {@code removeModules}, and with its {@code addModules}.
	  *
	  * @throws IOException if {@code removeModules} contains java.base or a module that is also in {@code addModules}
	  */
	 static List<String> resolveModules (PackrConfig config, JavaRelease javaRelease) throws IOException {
		  List<String> removeModules = config.removeModules != null ? config.removeModules : List.of();
		  if (removeModules.contains("java.base")) {
				throw new IOException("java.base can't be removed, every JRE needs it");
		  }
		  if (config.addModules != null) {
				List<String> addedAndRemoved = removeModules.stream().filter(config.addModules::contains).toList();
				if (!addedAndRemoved.isEmpty()) {
					 throw new IOException("Modules can't be both added and removed: " + String.join(",", addedAndRemoved));
				}
		  }

		  Set<String> modules = new TreeSet<>();
		  Optional<Set<String>> jdepsModules = findModulesWithJdeps(config, javaRelease.featureVersion());
		  if (jdepsModules.isPresent()) {
				modules.addAll(jdepsModules.get());
		  } else {
				System.out.println("Warning: jdeps couldn't determine the modules the classpath uses, including all modules of the JDK");
				modules.addAll(javaRelease.modules());
		  }
		  if ("soft".equals(config.minimizeJre)) {
				modules.addAll(SOFT_PROFILE_EXTRA_MODULES);
		  }
		  modules.add("java.base");

		  // jdeps reports modules of the JDK packr runs on, and the soft profile lists modules that newer JDKs dropped, e.g. jdk.crypto.ec in Java 22
		  if (!javaRelease.modules().isEmpty()) {
				modules.retainAll(javaRelease.modules());
		  }
		  removeModules.forEach(modules::remove);
		  // Modules the user asked for are never dropped, so jlink reports a missing one
		  if (config.addModules != null) {
				modules.addAll(config.addModules);
		  }
		  return new ArrayList<>(modules);
	 }

	 /**
	  * Runs jdeps on the classpath.
	  *
	  * @return the modules the classpath depends on, or empty if jdeps failed
	  */
	 private static Optional<Set<String>> findModulesWithJdeps (PackrConfig config, int targetFeatureVersion) {
		  Optional<ToolProvider> jdeps = ToolProvider.findFirst("jdeps");
		  if (jdeps.isEmpty()) {
				return Optional.empty();
		  }

		  List<String> arguments = new ArrayList<>(List.of("--print-module-deps", "--ignore-missing-deps", "-q", "--multi-release",
			  Integer.toString(Math.min(targetFeatureVersion, Runtime.version().feature()))));
		  for (String classpathEntry : config.classpath) {
				if (new File(classpathEntry).exists()) {
					 arguments.add(classpathEntry);
				}
		  }

		  StringWriter output = new StringWriter();
		  StringWriter error = new StringWriter();
		  if (config.verbose) {
				System.out.println("  # jdeps " + String.join(" ", arguments));
		  }
		  int exitCode = jdeps.get().run(new PrintWriter(output), new PrintWriter(error), arguments.toArray(new String[0]));
		  if (exitCode != 0) {
				System.out.println("jdeps failed with exit code " + exitCode + ":\n" + output + error);
				return Optional.empty();
		  }

		  Set<String> modules = new LinkedHashSet<>();
		  for (String module : output.toString().trim().split(",")) {
				if (!module.isBlank()) {
					 modules.add(module.trim());
				}
		  }
		  return modules.isEmpty() ? Optional.empty() : Optional.of(modules);
	 }

	 /**
	  * Whether the JRE should contain the JDK's default CDS archive, a cache of the JDK classes that makes the JVM start faster.
	  * <p>
	  * jlink leaves it out unless asked. It's on by default for the {@code soft} profile, and off for {@code hard} because it adds about 25 MB. It's left out
	  * when packr creates an AOT cache, which replaces it.
	  *
	  * @return true if the config asks for the archive, whether or not jlink can create it
	  */
	 static boolean wantsCdsArchive (PackrConfig config, JavaRelease javaRelease) {
		  boolean aotCacheReplacesIt = config.aotCache && javaRelease.featureVersion() >= PackrAot.MINIMUM_JAVA_VERSION
			  && config.platform == PackrConfig.Platform.current();
		  if (aotCacheReplacesIt) {
				return false;
		  }
		  return config.cdsArchive != null ? config.cdsArchive : "soft".equals(config.minimizeJre);
	 }

	 static List<String> createJlinkArguments (PackrConfig config, JavaRelease javaRelease, Path jmods, List<String> modules, boolean generateCdsArchive,
		 Path jreOutput) {
		  List<String> arguments = new ArrayList<>();
		  if (jmods != null) {
				arguments.add("--module-path");
				arguments.add(jmods.toString());
		  }
		  arguments.add("--add-modules");
		  arguments.add(String.join(",", modules));
		  arguments.add("--strip-debug");
		  arguments.add("--no-header-files");
		  arguments.add("--no-man-pages");
		  if ("hard".equals(config.minimizeJre)) {
				arguments.add("--compress=" + (javaRelease.featureVersion() >= 21 ? "zip-6" : "2"));
		  }
		  if (generateCdsArchive) {
				arguments.add("--generate-cds-archive");
		  }
		  arguments.add("--output");
		  arguments.add(jreOutput.toString());
		  return arguments;
	 }

	 /**
	  * Runs the target JDK's jlink executable, or else the jlink of the Java runtime running packr.
	  *
	  * @return what jlink printed
	  */
	 private static String runJlink (PackrConfig config, boolean canRunTargetJlink, Path jlinkExecutable, List<String> jlinkArguments) throws IOException {
		  return canRunTargetJlink ? runJlinkExecutable(config, jlinkExecutable, jlinkArguments) : runJlinkToolProvider(config, jlinkArguments);
	 }

	 private static String runJlinkExecutable (PackrConfig config, Path jlinkExecutable, List<String> jlinkArguments) throws IOException {
		  List<String> command = new ArrayList<>();
		  command.add(jlinkExecutable.toString());
		  command.addAll(jlinkArguments);
		  if (config.verbose) {
				System.out.println("  # " + String.join(" ", command));
		  }
		  PackrFileUtils.chmodX(jlinkExecutable);
		  Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
		  String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
		  int exitCode;
		  try {
				exitCode = process.waitFor();
		  } catch (InterruptedException exception) {
				Thread.currentThread().interrupt();
				throw new IOException("Interrupted while waiting for jlink", exception);
		  }
		  if (exitCode != 0) {
				throw new IOException("jlink failed with exit code " + exitCode + ":\n" + output);
		  }
		  return output;
	 }

	 private static String runJlinkToolProvider (PackrConfig config, List<String> jlinkArguments) throws IOException {
		  ToolProvider jlink = ToolProvider.findFirst("jlink")
			  .orElseThrow(() -> new IOException("jlink isn't available in the Java runtime running packr, run packr with a JDK"));
		  if (config.verbose) {
				System.out.println("  # jlink " + String.join(" ", jlinkArguments));
		  }
		  StringWriter output = new StringWriter();
		  int exitCode = jlink.run(new PrintWriter(output), new PrintWriter(output), jlinkArguments.toArray(new String[0]));
		  if (exitCode != 0) {
				throw new IOException("jlink failed with exit code " + exitCode + ":\n" + output);
		  }
		  return output.toString();
	 }
}
