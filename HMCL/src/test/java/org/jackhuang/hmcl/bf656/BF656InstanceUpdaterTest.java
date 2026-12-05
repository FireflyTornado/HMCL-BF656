// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.bf656;

import org.jackhuang.hmcl.util.DigestUtils;
import org.jackhuang.hmcl.util.StringUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.jar.JarFile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Verifies the instance-updater process contract and pinned core.
@NotNullByDefault
public final class BF656InstanceUpdaterTest {
    /// A launch is allowed only on synchronization or verified skip.
    @ParameterizedTest
    @CsvSource({"0,ALLOWED", "2,ALLOWED", "3,CANCELLED", "1,FAILED", "137,FAILED"})
    void mapsExitCodes(int code, BF656InstanceUpdater.Result expected) {
        assertEquals(expected, BF656InstanceUpdater.resultForExitCode(code));
    }

    /// Detection of duplicate updater runs ignores other JVM agents.
    @Test
    void recognizesOnlyTheLegacyUpdaterAgent() {
        assertTrue(BF656InstanceUpdater.usesLegacyAgent("-Xmx2G \"-javaagent:C:\\Game Folder\\UpdateAgent.jar=debug=true\""));
        assertTrue(BF656InstanceUpdater.usesLegacyAgent("-javaagent:./UpdateAgent.jar"));
        assertFalse(BF656InstanceUpdater.usesLegacyAgent("-javaagent:authlib-injector-1.2.8.jar -Dfile=UpdateAgent.jar"));
        assertFalse(BF656InstanceUpdater.usesLegacyAgent("-javaagent:UpdateAgent_core.jar"));
    }

    /// Removing old options preserves other arguments, their quoting and their ordering.
    @Test
    void removesOnlyLegacyAgentArguments() {
        String options = "-Xmx2G \"-javaagent:C:\\Game Folder\\UpdateAgent.jar=debug=true\" "
                + "-Dtitle='literal \"quoted\" value' -javaagent:authlib-injector.jar "
                + "-javaagent:UpdateAgent.jar=debug=false -Dfile=UpdateAgent.jar";
        String expected = "-Xmx2G  -Dtitle='literal \"quoted\" value' -javaagent:authlib-injector.jar  "
                + "-Dfile=UpdateAgent.jar";
        String filtered = BF656InstanceUpdater.removeLegacyAgent(options);
        assertEquals(expected, filtered);
        assertEquals(StringUtils.tokenize(expected), StringUtils.tokenize(filtered));
        assertFalse(BF656InstanceUpdater.usesLegacyAgent(filtered));
    }

    /// Only a configuration in the run directory can authorize starting the updater.
    @Test
    void requiresConfigurationInGameRunDirectory(@TempDir Path directory) throws IOException, InterruptedException {
        Files.writeString(directory.resolve("mc-update.properties"), "server=https://updates.invalid\n");
        Path game = directory.resolve("game");
        Path dependencies = directory.resolve("dependencies");
        Path java = directory.resolve("no-java");
        assertEquals(BF656InstanceUpdater.Result.UNCONFIGURED,
                BF656InstanceUpdater.synchronize(game, dependencies, java));
        assertFalse(Files.exists(game));
        Files.createDirectory(game);
        Files.writeString(game.resolve("mc-update.properties"), "server= \n");
        assertEquals(BF656InstanceUpdater.Result.UNCONFIGURED,
                BF656InstanceUpdater.synchronize(game, dependencies, java));
        assertFalse(Files.exists(dependencies));
    }

    /// The enable and launch checks both require a readable properties file with a server.
    @Test
    void validatesTheConfigurationWithoutContactingTheServer(@TempDir Path directory) throws IOException {
        Path configuration = directory.resolve("mc-update.properties");
        assertFalse(BF656InstanceUpdater.hasServerConfiguration(configuration));
        Files.writeString(configuration, "server=, ,\n");
        assertFalse(BF656InstanceUpdater.hasServerConfiguration(configuration));
        Files.writeString(configuration, "server=127.0.0.1\nbroken=\\u!000\n");
        assertFalse(BF656InstanceUpdater.hasServerConfiguration(configuration));
        Files.writeString(configuration, "server=,https://updates.invalid\n");
        assertTrue(BF656InstanceUpdater.hasServerConfiguration(configuration));
    }

    /// A private directory in the launcher fallback is removed immediately when no child was started.
    @Test
    void cleansTheLauncherTemporaryDirectoryWhenSystemTempIsUnavailable(@TempDir Path directory)
            throws IOException {
        Path blocked = Files.createFile(directory.resolve("system-temp"));
        Path launcherTemp = directory.resolve("launcher-temp/instance-updater");
        Path privateDirectory;
        try (var core = new BF656InstanceUpdater.WorkingCore(launcherTemp,
                () -> Files.createTempDirectory(blocked, "updater-"))) {
            privateDirectory = core.jar.getParent();
            assertEquals(launcherTemp, privateDirectory.getParent());
            Files.writeString(core.jar, "staged updater");
        }
        assertFalse(Files.exists(privateDirectory));
    }

    /// The packaged core is executable, carries its license and repairs corrupt cache entries.
    @Test
    void verifiesAndReusesTheBundledCore(@TempDir Path dependencies) throws IOException {
        Path cached = BF656InstanceUpdater.prepareCore(dependencies);
        String digest = DigestUtils.digestToString("SHA-256", cached);
        assertEquals("bundled", cached.getParent().getFileName().toString());
        try (JarFile jar = new JarFile(cached.toFile())) {
            assertEquals("com.zack88604.autoupdater.bootstrap.StandaloneUpdater",
                    jar.getManifest().getMainAttributes().getValue("Main-Class"));
            assertNotNull(jar.getJarEntry("META-INF/LICENSE"));
            assertNotNull(jar.getJarEntry("META-INF/UPDATER-SOURCE"));
        }
        FileTime earlier = FileTime.fromMillis(1_000_000);
        Files.setLastModifiedTime(cached, earlier);
        assertEquals(cached, BF656InstanceUpdater.prepareCore(dependencies));
        assertEquals(earlier, Files.getLastModifiedTime(cached));

        Files.writeString(cached, "corrupt cached jar");
        assertEquals(cached, BF656InstanceUpdater.prepareCore(dependencies));
        assertEquals(digest, DigestUtils.digestToString("SHA-256", cached));
    }
}
