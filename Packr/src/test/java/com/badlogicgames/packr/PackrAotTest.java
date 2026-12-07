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

import com.lexicalscope.jewel.cli.CliFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PackrAotTest {

	 @Test void possibleForJava24OrNewerOnCurrentPlatform (@TempDir Path jre) throws Exception {
		  Files.writeString(jre.resolve("release"), "JAVA_VERSION=\"25.0.1\"\n");
		  assertEquals(Optional.empty(), PackrAot.reasonAotCacheNotPossible(configFor(PackrConfig.Platform.current()), jre));

		  Files.writeString(jre.resolve("release"), "JAVA_VERSION=\"24\"\n");
		  assertEquals(Optional.empty(), PackrAot.reasonAotCacheNotPossible(configFor(PackrConfig.Platform.current()), jre));
	 }

	 @Test void notPossibleBeforeJava24 (@TempDir Path jre) throws Exception {
		  Files.writeString(jre.resolve("release"), "JAVA_VERSION=\"21.0.5\"\n");

		  String reason = PackrAot.reasonAotCacheNotPossible(configFor(PackrConfig.Platform.current()), jre).orElseThrow();
		  assertTrue(reason.contains("the bundled JRE is Java 21"), reason);
	 }

	 @Test void notPossibleWithoutReleaseFile (@TempDir Path jre) throws Exception {
		  String reason = PackrAot.reasonAotCacheNotPossible(configFor(PackrConfig.Platform.current()), jre).orElseThrow();
		  assertTrue(reason.contains("Java version of the bundled JRE is unknown"), reason);
	 }

	 @Test void notPossibleForOtherPlatforms (@TempDir Path jre) throws Exception {
		  Files.writeString(jre.resolve("release"), "JAVA_VERSION=\"25\"\n");
		  PackrConfig.Platform otherPlatform = Arrays.stream(PackrConfig.Platform.values())
			  .filter(platform -> platform != PackrConfig.Platform.current())
			  .findFirst()
			  .orElseThrow();

		  String reason = PackrAot.reasonAotCacheNotPossible(configFor(otherPlatform), jre).orElseThrow();
		  assertTrue(reason.contains("platform packr runs on"), reason);
	 }

	 @Test void launcherCommandPassesTrainingArgsToTheApp () {
		  Path executable = Path.of("bundle", "app");

		  assertEquals(List.of(executable.toAbsolutePath().toString(), "-c", "--config", "training.json", "--", "--exit-after-warmup", "3"),
			  PackrAot.launcherCommand(executable, "training.json", List.of("--exit-after-warmup", "3")));
		  assertEquals(List.of(executable.toAbsolutePath().toString(), "-c", "--config", "create.json", "--"),
			  PackrAot.launcherCommand(executable, "create.json", null));
	 }

	 @Test void readsOptionsFromCommandLine () throws Exception {
		  PackrConfig config = new PackrConfig(CliFactory.parseArguments(PackrCommandLine.class, "--aotCache", "--aotTrainingArgs=--train",
			  "--aotTrainingArgs", "5", "--aotTrainingArgs=--repeat", "--aotTrainingArgs", "5", "--aotTrainingTimeout", "30"));

		  assertTrue(config.aotCache);
		  assertEquals(List.of("--train", "5", "--repeat", "5"), config.aotTrainingArgs, "duplicates are kept");
		  assertEquals(30, config.aotTrainingTimeout);
	 }

	 @Test void readsOptionsFromJson (@TempDir Path tempDir) throws Exception {
		  Path json = tempDir.resolve("config.json");
		  Files.writeString(json, """
			  {"aotCache": true, "aotTrainingArgs": ["--train", "1"], "aotTrainingTimeout": 10}""");

		  PackrConfig config = new PackrConfig(CliFactory.parseArguments(PackrCommandLine.class, json.toString()));

		  assertTrue(config.aotCache);
		  assertEquals(List.of("--train", "1"), config.aotTrainingArgs);
		  assertEquals(10, config.aotTrainingTimeout);
	 }

	 @Test void disabledByDefault () throws Exception {
		  PackrConfig config = new PackrConfig(CliFactory.parseArguments(PackrCommandLine.class));

		  assertFalse(config.aotCache);
		  assertNull(config.aotTrainingArgs);
		  assertNull(config.aotTrainingTimeout);
	 }

	 private static PackrConfig configFor (PackrConfig.Platform platform) {
		  PackrConfig config = new PackrConfig();
		  config.platform = platform;
		  return config;
	 }
}
