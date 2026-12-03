// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.bf656;

import org.jackhuang.hmcl.Metadata;
import org.jackhuang.hmcl.game.HMCLGameInstance;
import org.jackhuang.hmcl.java.JavaRuntime;
import org.jackhuang.hmcl.setting.GameSettings;
import org.jackhuang.hmcl.task.Schedulers;
import org.jackhuang.hmcl.ui.Controllers;
import org.jackhuang.hmcl.ui.FXUtils;
import org.jackhuang.hmcl.ui.construct.MessageDialogPane;
import org.jackhuang.hmcl.ui.construct.MessageDialogPane.MessageType;
import org.jackhuang.hmcl.util.DigestUtils;
import org.jackhuang.hmcl.util.StringUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import static org.jackhuang.hmcl.util.i18n.I18n.i18n;
import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Runs the optional BF656 resource updater before the normal instance launch pipeline.
@NotNullByDefault
public final class BF656InstanceUpdater {
    /// The file shared with the standalone updater's existing configuration format.
    private static final String CONFIGURATION_FILE = "mc-update.properties";

    /// The standalone core built from me-main commit 407cf062920a039e7be3570173beaed88eab9e1d.
    private static final String CORE_RESOURCE = "/assets/bf656/instance-updater/UpdateAgent_core.jar";

    /// The SHA-256 of the bundled core, used both for verification and as its cache directory name.
    private static final String CORE_HASH = "f87f80d0c1d59e7bf1794058e006c8a5e5f9515da36bb82b22e202d784c8edbd";

    /// Pending preflights by instance configuration and game directory, confined to the JavaFX thread.
    private static final Map<Path, Path> PENDING = new HashMap<>();

    /// The launch decision produced by the standalone updater.
    @NotNullByDefault
    enum Result {
        /// Synchronization completed or an explicit skip passed verification.
        ALLOWED,
        /// The player cancelled this launch in the updater.
        CANCELLED,
        /// The configuration file or its server setting is missing.
        UNCONFIGURED,
        /// The updater failed to run or verify the instance.
        FAILED
    }

    /// Utility class for the BF656 launch preflight.
    private BF656InstanceUpdater() {
    }

    /// Checks a user's request to enable the updater before the instance preference changes.
    public static boolean canEnable(HMCLGameInstance instance) {
        return requireConfiguration(configurationOf(instance), MessageType.WARNING);
    }

    /// Runs the continuation on the JavaFX thread when the instance has no updater or its preflight allows launch.
    public static void beforeLaunch(HMCLGameInstance instance, Runnable continuation) {
        FXUtils.checkFxUserThread();
        @Nullable GameSettings.Instance settings = instance.getSettings();
        boolean enabled = settings != null && Boolean.TRUE.equals(settings.useInstanceUpdaterProperty().getValue());
        if (!enabled && PENDING.isEmpty()) {
            continuation.run();
            return;
        }

        Path configuration = configurationOf(instance);
        Path gameDirectory = gameDirectoryOf(instance);
        if (PENDING.containsKey(configuration) || PENDING.containsValue(gameDirectory)) {
            return;
        }
        if (!enabled) {
            continuation.run();
            return;
        }
        if (!requireConfiguration(configuration, MessageType.ERROR)) {
            return;
        }
        PENDING.put(configuration, gameDirectory);
        promptForLegacyAgent(instance, () -> runUpdater(instance, configuration, gameDirectory, continuation));
    }

    /// Warns about duplicate checks without changing inherited settings or blocking a confirmed launch.
    private static void promptForLegacyAgent(HMCLGameInstance instance, Runnable continuation) {
        if (!usesLegacyAgent(instance.getEffectiveSettings().getInheritable(GameSettings::jvmOptionsProperty))) {
            continuation.run();
            return;
        }

        @Nullable GameSettings.Instance settings = instance.getSettings();
        if (settings == null || !settings.getOverrideProperties().contains(GameSettings.PROPERTY_JVM_OPTIONS)) {
            showLegacyAgentNotice("bf656.instance_updater.legacy_agent.inherited", continuation);
        } else if (instance.isSettingsReadOnly()) {
            showLegacyAgentNotice("bf656.instance_updater.legacy_agent.read_only", continuation);
        } else {
            Controllers.dialog(new MessageDialogPane.Builder(i18n("bf656.instance_updater.legacy_agent"),
                    i18n("bf656.instance_updater.title"), MessageType.WARNING)
                    .addCancel(i18n("bf656.instance_updater.legacy_agent.keep"), continuation)
                    .addAction(i18n("bf656.instance_updater.legacy_agent.remove"), () -> {
                        @Nullable String options = settings.jvmOptionsProperty().getValue();
                        if (options != null) {
                            settings.jvmOptionsProperty().setValue(removeLegacyAgent(options));
                        }
                        continuation.run();
                    }).build());
        }
    }

    /// Offers only continuation where local parameter removal cannot be saved.
    private static void showLegacyAgentNotice(String message, Runnable continuation) {
        Controllers.dialog(new MessageDialogPane.Builder(i18n(message),
                i18n("bf656.instance_updater.title"), MessageType.WARNING)
                .addAction(i18n("bf656.instance_updater.legacy_agent.continue"), continuation).build());
    }

    /// Runs the core after any launch warning has been acknowledged.
    private static void runUpdater(HMCLGameInstance instance, Path configuration, Path gameDirectory,
                                   Runnable continuation) {
        CompletableFuture.supplyAsync(() -> {
            try {
                return synchronize(configuration, gameDirectory, Metadata.DEPENDENCIES_DIRECTORY, launcherJava());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new CompletionException(e);
            } catch (IOException e) {
                throw new CompletionException(e);
            }
        }, Schedulers.io()).whenCompleteAsync((@Nullable Result result, @Nullable Throwable error) -> {
            PENDING.remove(configuration);
            if (error != null) {
                LOG.warning("Unable to run the BF656 instance updater", error);
                showError(i18n("bf656.instance_updater.failed"));
            } else if (result == Result.ALLOWED) {
                if (!gameDirectory.equals(gameDirectoryOf(instance))) {
                    showError(i18n("bf656.instance_updater.directory_changed"));
                } else {
                    continuation.run();
                }
            } else if (result == Result.UNCONFIGURED) {
                showError(i18n("bf656.instance_updater.missing_configuration", configuration));
            } else if (result == Result.FAILED) {
                showError(i18n("bf656.instance_updater.failed"));
            }
        }, Schedulers.javafx());
    }

    /// Resolves the updater configuration from the instance root rather than the game directory.
    private static Path configurationOf(HMCLGameInstance instance) {
        return instance.getInstanceRoot().toAbsolutePath().normalize().resolve(CONFIGURATION_FILE);
    }

    /// Resolves the instance's current run directory the same way before and after synchronization.
    private static Path gameDirectoryOf(HMCLGameInstance instance) {
        return instance.getRunDirectory().toAbsolutePath().normalize();
    }

    /// Recognizes the legacy UpdateAgent.jar argument without treating other Java agents as duplicates.
    static boolean usesLegacyAgent(String jvmOptions) {
        return StringUtils.tokenize(jvmOptions).stream().anyMatch(BF656InstanceUpdater::isLegacyAgentArgument);
    }

    /// Removes only legacy agent arguments from the instance JVM options.
    static String removeLegacyAgent(String jvmOptions) {
        return StringUtils.removeTokens(jvmOptions, BF656InstanceUpdater::isLegacyAgentArgument);
    }

    /// Matches the token's JAR name independently of its path and agent options.
    private static boolean isLegacyAgentArgument(String option) {
        String prefix = "-javaagent:";
        if (!option.startsWith(prefix)) {
            return false;
        }
        int options = option.indexOf('=', prefix.length());
        String path = option.substring(prefix.length(), options < 0 ? option.length() : options);
        int separator = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
        return path.substring(separator + 1).equalsIgnoreCase("UpdateAgent.jar");
    }

    /// Shows the configuration location when the user's enable or launch request must stop.
    private static boolean requireConfiguration(Path configuration, MessageType messageType) {
        if (hasServerConfiguration(configuration)) {
            return true;
        }
        Controllers.dialog(i18n("bf656.instance_updater.missing_configuration", configuration),
                i18n("bf656.instance_updater.title"), messageType);
        return false;
    }

    /// Checks that the properties file is readable and contains at least one server.
    static boolean hasServerConfiguration(Path configuration) {
        if (!Files.isRegularFile(configuration)) {
            return false;
        }
        Properties properties = new Properties();
        try (InputStream input = Files.newInputStream(configuration)) {
            properties.load(input);
        } catch (IOException | IllegalArgumentException e) {
            LOG.warning("Unable to read the BF656 instance updater configuration", e);
            return false;
        }
        for (String server : properties.getProperty("server", "").split(",")) {
            if (!server.isBlank()) {
                return true;
            }
        }
        return false;
    }

    /// Starts the verified core with separate configuration and game paths, and waits for its result.
    static Result synchronize(Path configuration, Path gameDirectory, Path dependencies, Path javaExecutable)
            throws IOException, InterruptedException {
        if (!hasServerConfiguration(configuration)) {
            return Result.UNCONFIGURED;
        }

        Path core = prepareCore(dependencies);
        Files.createDirectories(gameDirectory);
        Process process = new ProcessBuilder(javaExecutable.toString(), "-jar", core.toString(),
                "--config", configuration.toString(), "--game-dir", gameDirectory.toString())
                .directory(gameDirectory.toFile())
                .redirectErrorStream(true)
                .start();
        try (BufferedReader output = process.inputReader()) {
            process.getOutputStream().close();
            for (@Nullable String line; (line = output.readLine()) != null; ) {
                LOG.info("[BF656 instance updater] " + line);
            }
        } catch (IOException e) {
            LOG.warning("Could not read BF656 instance updater output", e);
        }
        int exitCode = process.waitFor();
        Result result = resultForExitCode(exitCode);
        if (result == Result.FAILED) {
            LOG.warning("BF656 instance updater exited with code " + exitCode);
        }
        return result;
    }

    /// Maps the standalone process contract to the launch gate, including unexpected exits.
    static Result resultForExitCode(int exitCode) {
        return switch (exitCode) {
            case 0, 2 -> Result.ALLOWED;
            case 3 -> Result.CANCELLED;
            default -> Result.FAILED;
        };
    }

    /// Reuses the pinned core or privately extracts and verifies a replacement before making it available.
    static Path prepareCore(Path dependencies) throws IOException {
        Path cache = dependencies.toAbsolutePath().resolve("universal/instance-updater").resolve(CORE_HASH);
        Path core = cache.resolve("UpdateAgent_core.jar");
        if (matchesCore(core)) {
            return core;
        }
        Files.createDirectories(cache);
        Path temporary = Files.createTempFile(cache, "core-", ".jar");
        try (@Nullable InputStream resource = BF656InstanceUpdater.class.getResourceAsStream(CORE_RESOURCE)) {
            if (resource == null) {
                throw new IOException("Bundled BF656 updater resource is missing");
            }
            Files.copy(resource, temporary, StandardCopyOption.REPLACE_EXISTING);
            if (!matchesCore(temporary)) {
                throw new IOException("Bundled BF656 updater SHA-256 does not match");
            }
            replaceCore(temporary, core);
            return core;
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    /// Recognizes only the core packaged with this build of BF656.
    private static boolean matchesCore(Path path) throws IOException {
        return Files.isRegularFile(path) && CORE_HASH.equals(DigestUtils.digestToString("SHA-256", path));
    }

    /// Installs the verified file; another launcher may have installed the same core in the meantime.
    private static void replaceCore(Path source, Path target) throws IOException {
        try {
            try {
                Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            if (!matchesCore(target)) {
                throw e;
            }
        }
    }

    /// Gets the Java executable for BF656 itself, independently of the selected game's Java.
    private static Path launcherJava() throws IOException {
        @Nullable JavaRuntime runtime = JavaRuntime.getDefault();
        if (runtime == null) {
            throw new IOException("The launcher Java executable is unavailable");
        }
        return runtime.getBinary();
    }

    /// Reports a preflight error in the existing launcher dialog style.
    private static void showError(String message) {
        Controllers.dialog(message, i18n("bf656.instance_updater.title"), MessageType.ERROR);
    }
}
