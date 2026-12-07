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

import com.badlogicgames.packr.PackrJlink.JavaRelease;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PackrJlinkTest {

	 @Test void parsesReleaseFiles () {
		  assertEquals(Optional.of(new JavaRelease(8, Set.of())), JavaRelease.parse(List.of("JAVA_VERSION=\"1.8.0_332\"", "OS_NAME=\"Linux\"")));
		  assertEquals(Optional.of(new JavaRelease(21, Set.of("java.base", "java.desktop"))),
			  JavaRelease.parse(List.of("JAVA_VERSION=\"21.0.5\"", "JAVA_VERSION_DATE=\"2024-10-15\"", "MODULES=\"java.base java.desktop\"")));
		  assertEquals(25, JavaRelease.parse(List.of("JAVA_VERSION=\"25\"")).orElseThrow().featureVersion());
		  assertEquals(Optional.empty(), JavaRelease.parse(List.of("OS_NAME=\"Linux\"")));
	 }

	 @Test void resolvesModulesForSoftProfile () throws Exception {
		  PackrConfig config = configForPackrClasses("soft");
		  config.addModules = List.of("java.sql");
		  // Pretends the JDK has no jdk.crypto.ec, like Java 22+
		  JavaRelease javaRelease = new JavaRelease(25, Set.of("java.base", "java.logging", "java.sql", "jdk.zipfs", "jdk.unsupported"));

		  List<String> modules = PackrJlink.resolveModules(config, javaRelease);

		  assertTrue(modules.contains("java.base"), modules::toString);
		  assertTrue(modules.contains("jdk.zipfs"), "soft profile extra modules are added: " + modules);
		  assertFalse(modules.contains("jdk.crypto.ec"), "modules the JDK doesn't have are dropped: " + modules);
		  assertTrue(modules.contains("java.sql"), "addModules are added: " + modules);
	 }

	 @Test void resolvesModulesForHardProfile () throws Exception {
		  PackrConfig config = configForPackrClasses("hard");
		  JavaRelease javaRelease = new JavaRelease(25, Set.of("java.base", "java.logging", "java.sql", "jdk.zipfs", "jdk.unsupported"));

		  List<String> modules = PackrJlink.resolveModules(config, javaRelease);

		  assertTrue(modules.contains("java.base"), modules::toString);
		  assertFalse(modules.contains("jdk.zipfs"), "hard profile only has the modules jdeps finds: " + modules);
	 }

	 @Test void removesModules () throws Exception {
		  PackrConfig config = configForPackrClasses("soft");
		  config.removeModules = List.of("jdk.zipfs", "jdk.localedata");
		  JavaRelease javaRelease = new JavaRelease(25, Set.of("java.base", "jdk.localedata", "jdk.zipfs", "jdk.unsupported"));

		  List<String> modules = PackrJlink.resolveModules(config, javaRelease);

		  assertFalse(modules.contains("jdk.zipfs"), modules::toString);
		  assertFalse(modules.contains("jdk.localedata"), modules::toString);
		  assertTrue(modules.contains("jdk.unsupported"), "other soft profile modules stay: " + modules);
	 }

	 @Test void refusesToRemoveJavaBase () throws Exception {
		  PackrConfig config = configForPackrClasses("hard");
		  config.removeModules = List.of("java.base");

		  IOException exception = assertThrows(IOException.class, () -> PackrJlink.resolveModules(config, new JavaRelease(25, Set.of("java.base"))));
		  assertTrue(exception.getMessage().contains("java.base can't be removed"), exception.getMessage());
	 }

	 @Test void refusesModulesThatAreAddedAndRemoved () throws Exception {
		  PackrConfig config = configForPackrClasses("hard");
		  config.addModules = List.of("java.sql", "java.naming");
		  config.removeModules = List.of("java.sql");

		  IOException exception = assertThrows(IOException.class, () -> PackrJlink.resolveModules(config, new JavaRelease(25, Set.of("java.base"))));
		  assertTrue(exception.getMessage().contains("both added and removed: java.sql"), exception.getMessage());
	 }

	 /**
	  * Removing java.desktop, which no other included module requires, takes it out of the JRE. Removing java.xml has no effect, because java.prefs
	  * requires it, and is reported.
	  */
	 @Test void removedModulesThatOtherModulesRequireStayIn (@TempDir Path tempDir) throws Exception {
		  PackrConfig config = configForPackrClasses("hard");
		  config.addModules = List.of("java.prefs");
		  config.removeModules = List.of("java.desktop", "java.xml");
		  Path jreOutput = tempDir.resolve("jre");

		  assertTrue(PackrJlink.createJre(config, Path.of(System.getProperty("java.home")), jreOutput));

		  Set<String> jreModules = JavaRelease.read(jreOutput).orElseThrow().modules();
		  assertFalse(jreModules.contains("java.desktop"), "a module nothing requires is removed: " + jreModules);
		  assertTrue(jreModules.contains("java.prefs"), jreModules::toString);
		  assertEquals(Set.of("java.xml"), PackrJlink.findRemovedModulesStillIncluded(config, jreOutput));
	 }

	 @Test void cdsArchiveIsOnByDefaultOnlyForSoftProfile () throws Exception {
		  JavaRelease java21 = new JavaRelease(21, Set.of("java.base"));
		  assertTrue(PackrJlink.wantsCdsArchive(configForPackrClasses("soft"), java21));
		  assertFalse(PackrJlink.wantsCdsArchive(configForPackrClasses("hard"), java21));

		  PackrConfig softWithout = configForPackrClasses("soft");
		  softWithout.cdsArchive = false;
		  assertFalse(PackrJlink.wantsCdsArchive(softWithout, java21));
		  PackrConfig hardWith = configForPackrClasses("hard");
		  hardWith.cdsArchive = true;
		  assertTrue(PackrJlink.wantsCdsArchive(hardWith, java21));
	 }

	 @Test void aotCacheReplacesCdsArchive () throws Exception {
		  PackrConfig config = configForPackrClasses("soft");
		  config.aotCache = true;

		  assertFalse(PackrJlink.wantsCdsArchive(config, new JavaRelease(25, Set.of("java.base"))), "the AOT cache replaces it on Java 24+");
		  assertTrue(PackrJlink.wantsCdsArchive(config, new JavaRelease(21, Set.of("java.base"))), "there's no AOT cache before Java 24");
	 }

	 @Test void createsJreWithCdsArchive (@TempDir Path tempDir) throws Exception {
		  PackrConfig config = configForPackrClasses("soft");
		  Path jreOutput = tempDir.resolve("jre");

		  assertTrue(PackrJlink.createJre(config, Path.of(System.getProperty("java.home")), jreOutput));

		  try (Stream<Path> paths = Files.walk(jreOutput)) {
				assertTrue(paths.anyMatch(path -> path.getFileName().toString().equals("classes.jsa")), "the JRE contains the default CDS archive");
		  }
	 }

	 @Test void addsCdsArchiveArgument () throws Exception {
		  PackrConfig config = configForPackrClasses("soft");
		  JavaRelease java21 = new JavaRelease(21, Set.of("java.base"));

		  assertTrue(PackrJlink.createJlinkArguments(config, java21, null, List.of("java.base"), true, Path.of("jre")).contains("--generate-cds-archive"));
		  assertFalse(PackrJlink.createJlinkArguments(config, java21, null, List.of("java.base"), false, Path.of("jre")).contains("--generate-cds-archive"));
	 }

	 @Test void onlyHandlesJlinkProfiles () throws Exception {
		  PackrConfig config = configForPackrClasses("path/to/custom-profile.json");
		  assertFalse(PackrJlink.createJre(config, Path.of(System.getProperty("java.home")), Path.of("unused")));
	 }

	 /**
	  * Creates a JRE from the JDK running the tests, which is always for the current platform.
	  */
	 @Test void createsJreFromCurrentJdk (@TempDir Path tempDir) throws Exception {
		  PackrConfig config = configForPackrClasses("hard");
		  Path jreOutput = tempDir.resolve("jre");

		  assertTrue(PackrJlink.createJre(config, Path.of(System.getProperty("java.home")), jreOutput));

		  JavaRelease jreRelease = JavaRelease.read(jreOutput).orElseThrow();
		  assertEquals(Runtime.version().feature(), jreRelease.featureVersion());
		  assertTrue(jreRelease.modules().contains("java.base"), jreRelease::toString);
		  assertFalse(jreRelease.modules().contains("jdk.compiler"), "only modules jdeps finds are included: " + jreRelease);
		  assertFalse(Files.exists(jreOutput.resolve("jmods")));
		  assertFalse(Files.exists(jreOutput.resolve("include")));
		  try (Stream<Path> paths = Files.walk(jreOutput)) {
				assertFalse(paths.anyMatch(path -> path.getFileName().toString().endsWith(".jsa")), "the hard profile has no CDS archive by default");
		  }
		  assertTrue(Files.exists(jreOutput.resolve("bin").resolve(config.platform == PackrConfig.Platform.Windows64 ? "java.exe" : "java")));
	 }

	 /**
	  * A config whose classpath is Packr's own compiled classes.
	  */
	 private static PackrConfig configForPackrClasses (String minimizeJre) throws Exception {
		  PackrConfig config = new PackrConfig();
		  config.platform = PackrConfig.Platform.current();
		  config.minimizeJre = minimizeJre;
		  config.verbose = true;
		  config.classpath = List.of(Path.of(PackrJlink.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString());
		  return config;
	 }
}
