// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.bf656;

import com.zack88604.autoupdater.application.StandaloneLaunchProtocol;
import com.zack88604.autoupdater.config.AgentConfig;
import org.jackhuang.hmcl.Metadata;
import org.jackhuang.hmcl.game.HMCLGameInstance;
import org.jackhuang.hmcl.java.JavaRuntime;
import org.jackhuang.hmcl.setting.GameSettings;
import org.jackhuang.hmcl.task.Schedulers;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.ui.Controllers;
import org.jackhuang.hmcl.ui.FXUtils;
import org.jackhuang.hmcl.ui.construct.MessageDialogPane;
import org.jackhuang.hmcl.ui.construct.MessageDialogPane.MessageType;
import org.jackhuang.hmcl.util.DigestUtils;
import org.jackhuang.hmcl.util.StringUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Properties;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static org.jackhuang.hmcl.util.i18n.I18n.i18n;
import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Prepares the optional BF656 resource updater as the first stage of a game launch.
@NotNullByDefault
public final class BF656InstanceUpdater {
    /// The file shared with the standalone updater's existing configuration format.
    private static final String CONFIGURATION_FILE = "mc-update.properties";

    /// The bundled standalone core, with source provenance recorded inside the JAR.
    private static final String CORE_RESOURCE = "/assets/bf656/instance-updater/UpdateAgent_core.jar";

    /// The SHA-256 of the bundled core, used to verify it and recognize identical remote releases.
    private static final String CORE_HASH = "a1b71032cefaaa2abdaebf2ce8b27db8b28b7eed97b399e46febc4c770b8dbb7";

    /// Time allowed for unattended initialization before trying another core.
    private static final Duration STARTUP_TIMEOUT = Duration.ofSeconds(90);

    /// How often the startup monitor checks for cancellation while waiting for a process message.
    private static final long STARTUP_POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(100);

    /// Maximum time to retry deleting an executable that Windows still has open after process exit.
    private static final Duration WORKING_JAR_CLEANUP_TIMEOUT = Duration.ofSeconds(1);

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

    /// Cleans the old shared cache off the JavaFX thread at launcher startup.
    public static void scheduleLegacyCacheCleanup() {
        Schedulers.io().execute(() -> BF656LegacyUpdaterCache.cleanSharedCache(Metadata.DEPENDENCIES_DIRECTORY));
    }

    /// Checks a user's request to enable the updater before the instance preference changes.
    public static boolean canEnable(HMCLGameInstance instance) {
        return requireConfiguration(configurationOf(gameDirectoryOf(instance)), MessageType.WARNING);
    }

    /// Checks the configuration and legacy JVM arguments on JavaFX before handing off the optional update stage.
    public static void beforeLaunch(HMCLGameInstance instance, Consumer<@Nullable LaunchUpdate> continuation) {
        FXUtils.checkFxUserThread();
        Path gameDirectory = gameDirectoryOf(instance);
        @Nullable GameSettings.Instance settings = instance.getSettings();
        if (settings == null || !Boolean.TRUE.equals(settings.useInstanceUpdaterProperty().getValue())) {
            Schedulers.io().execute(() -> BF656LegacyUpdaterCache.cleanGameState(gameDirectory));
            continuation.accept(null);
            return;
        }

        if (!requireConfiguration(configurationOf(gameDirectory), MessageType.ERROR)) {
            return;
        }

        LaunchUpdate update = new LaunchUpdate(instance, gameDirectory);
        promptForLegacyAgent(instance, () -> continuation.accept(update));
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

    /// The updater stage for a single queued game launch.
    @NotNullByDefault
    public static final class LaunchUpdate {
        /// The instance whose run directory is verified again before game preparation.
        private final HMCLGameInstance instance;
        /// The run directory selected during preflight.
        private final Path gameDirectory;
        /// Whether the launcher cancelled before granting synchronization.
        private volatile boolean cancelled;

        /// Captures the instance and its preflight run directory.
        private LaunchUpdate(HMCLGameInstance instance, Path gameDirectory) {
            this.instance = instance;
            this.gameDirectory = gameDirectory;
        }

        /// Cancels release preparation or a process that is still waiting for permission.
        public void cancel() {
            cancelled = true;
        }

        /// Runs the updater on an I/O thread and transfers cancellation to the core before it begins.
        public Task<Void> task(Runnable disableLauncherCancellation) {
            StartupControl control = new StartupControl(STARTUP_TIMEOUT, () -> cancelled,
                    () -> authorizeStart(disableLauncherCancellation));
            return Task.supplyAsync(Schedulers.io(), () -> {
                try {
                    return synchronize(gameDirectory, Metadata.HMCL_LOCAL_HOME, launcherJava(), control);
                } catch (CancellationException cancelled) {
                    throw cancelled;
                } catch (IOException | RuntimeException failure) {
                    throw new LaunchFailure(i18n("bf656.instance_updater.failed"), failure);
                }
            }).thenAcceptAsync(Schedulers.javafx(), result -> {
                switch (result) {
                    case ALLOWED -> {
                        if (!gameDirectory.equals(gameDirectoryOf(instance))) {
                            throw new LaunchFailure(i18n("bf656.instance_updater.directory_changed"), null);
                        }
                    }
                    case UNCONFIGURED -> throw new LaunchFailure(
                            i18n("bf656.instance_updater.missing_configuration", configurationOf(gameDirectory)), null);
                    case CANCELLED -> throw new CancellationException();
                    case FAILED -> throw new LaunchFailure(i18n("bf656.instance_updater.failed"), null);
                }
            });
        }

        /// Serializes the permission to start with the JavaFX launcher's cancel action.
        private void authorizeStart(Runnable disableLauncherCancellation) {
            CompletableFuture<Void> permission = new CompletableFuture<>();
            FXUtils.runInFX(() -> {
                if (cancelled) {
                    permission.cancel(false);
                    return;
                }
                try {
                    disableLauncherCancellation.run();
                    permission.complete(null);
                } catch (RuntimeException | Error failure) {
                    permission.completeExceptionally(failure);
                }
            });
            permission.join();
        }
    }

    /// A localized updater error that the launcher displays after closing its progress dialog.
    @NotNullByDefault
    public static final class LaunchFailure extends IOException {
        /// Creates an updater error with the message for the launch dialog.
        private LaunchFailure(String message, @Nullable Throwable cause) {
            super(message, cause);
        }
    }

    /// Resolves the updater configuration from the directory where the game runs.
    private static Path configurationOf(Path gameDirectory) {
        return gameDirectory.resolve(CONFIGURATION_FILE);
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
        return !configuredServers(configuration).isEmpty();
    }

    /// Reads the instance's comma-separated update servers in their configured order.
    private static @Unmodifiable List<String> configuredServers(Path configuration) {
        if (!Files.isRegularFile(configuration)) {
            return List.of();
        }
        Properties properties = new Properties();
        try (InputStream input = Files.newInputStream(configuration)) {
            properties.load(input);
        } catch (IOException | IllegalArgumentException e) {
            LOG.warning("Unable to read the BF656 instance updater configuration", e);
            return List.of();
        }
        return Arrays.stream(properties.getProperty("server", "").split(","))
                .map(server -> server.trim().replaceFirst("/+$", "")).filter(server -> !server.isEmpty()).toList();
    }

    /// Tries the published core, the last successful remote core, then the bundled core as needed.
    static Result synchronize(Path gameDirectory, Path launcherHome, Path javaExecutable)
            throws IOException, InterruptedException {
        return synchronize(gameDirectory, launcherHome, javaExecutable,
                new StartupControl(STARTUP_TIMEOUT, () -> false, () -> {}));
    }

    /// Keeps the cache transaction exclusive from preparation through process exit and any promotion.
    static Result synchronize(Path gameDirectory, Path launcherHome, Path javaExecutable, StartupControl control)
            throws IOException, InterruptedException {
        control.checkpoint();
        Path configuration = configurationOf(gameDirectory.toAbsolutePath());
        @Unmodifiable List<String> servers = configuredServers(configuration);
        if (servers.isEmpty()) {
            return Result.UNCONFIGURED;
        }

        Path realGameDirectory = gameDirectory.toRealPath();
        BF656LegacyUpdaterCache.cleanGameState(realGameDirectory);
        Path directory = Files.createDirectories(BF656UpdaterCoreCache.directoryFor(launcherHome, realGameDirectory));
        AgentConfig config = AgentConfig.loadStandalone(configuration, realGameDirectory);
        BF656UpdaterCoreCache cache = new BF656UpdaterCoreCache(directory, realGameDirectory, config);
        try (FileChannel channel = FileChannel.open(directory.resolve("cache.lock"),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             FileLock lock = BF656UpdaterCoreCache.acquireLock(channel, realGameDirectory)) {
            Path bundled = prepareCore(directory);
            @Nullable BF656UpdaterCoreCache.Candidate published;
            Path workingJar = Files.createTempFile(directory, "updater-", ".jar");
            try {
                published = cache.stagePublished(servers, CORE_HASH, workingJar, control::checkpoint,
                        control.cancelled());
                control.checkpoint();
                if (published != null) {
                    boolean useBundled = published.hash().equals(CORE_HASH);
                    Path core = useBundled ? bundled : workingJar;
                    @Nullable Result result = runCore(core, configuration, realGameDirectory, javaExecutable,
                            control, true, () -> cache.remember(published, core));
                    if (result != null) {
                        return result;
                    }
                    LOG.warning("BF656 instance updater did not initialize: " + published.hash());
                }
            } finally {
                discardWorkingJar(workingJar);
            }

            control.checkpoint();
            Path fallbackJar = Files.createTempFile(directory, "updater-", ".jar");
            try {
                @Nullable BF656UpdaterCoreCache.Candidate stable =
                        cache.stageFallback(CORE_HASH, published, fallbackJar, control.cancelled());
                if (stable != null) {
                    @Nullable Result result = runCore(fallbackJar, configuration, realGameDirectory, javaExecutable,
                            control, true, () -> cache.remember(stable, fallbackJar));
                    if (result != null) {
                        return result;
                    }
                }
            } finally {
                discardWorkingJar(fallbackJar);
            }
            if (published != null && published.hash().equals(CORE_HASH)) {
                return Result.FAILED;
            }
            return Objects.requireNonNull(runCore(bundled, configuration, realGameDirectory, javaExecutable,
                    control, false, () -> {}));
        }
    }

    /// Retries transient file sharing errors without changing the launch or cancellation result.
    private static void discardWorkingJar(Path jar) {
        long deadline = System.nanoTime() + WORKING_JAR_CLEANUP_TIMEOUT.toNanos();
        while (true) {
            try {
                Files.deleteIfExists(jar);
                return;
            } catch (IOException e) {
                if (deadline - System.nanoTime() <= 0 || Thread.currentThread().isInterrupted()) {
                    jar.toFile().deleteOnExit();
                    LOG.warning("Could not delete the temporary BF656 updater immediately", e);
                    return;
                }
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /// Allows fallback only before sending START and reports success only after exit code zero.
    private static @Nullable Result runCore(Path core, Path configuration, Path gameDirectory, Path javaExecutable,
                                            StartupControl control, boolean allowFallback, Runnable onSuccess)
            throws IOException, InterruptedException {
        control.checkpoint();
        ProcessBuilder command = new ProcessBuilder(javaExecutable.toString(),
                "-D" + StandaloneLaunchProtocol.MANAGED_PROPERTY + "=true", "-jar", core.toString(),
                "--config", configuration.toString(), "--game-dir", gameDirectory.toString())
                .directory(gameDirectory.toFile())
                .redirectErrorStream(true);
        Process process;
        try {
            process = command.start();
        } catch (IOException e) {
            if (!allowFallback) {
                throw e;
            }
            LOG.warning("Could not start the BF656 instance updater", e);
            return null;
        }

        boolean startAttempted = false;
        try {
            BlockingQueue<StartupSignal> signals = new LinkedBlockingQueue<>(16);
            readCoreOutput(process, signals);
            process.onExit().thenRun(() -> signals.offer(StartupSignal.ENDED));
            if (!awaitReady(signals, control)) {
                control.checkpoint();
                if (!process.isAlive() && resultForExitCode(process.exitValue()) == Result.CANCELLED) {
                    return Result.CANCELLED;
                }
                return allowFallback ? null : Result.FAILED;
            }
            control.checkpoint();
            control.authorize().run();
            control.checkpoint();

            // Once the command can reach the core, only the updater may stop synchronization.
            startAttempted = true;
            try (OutputStream commands = process.getOutputStream()) {
                commands.write((StandaloneLaunchProtocol.START + "\n").getBytes(StandardCharsets.UTF_8));
                commands.flush();
            } catch (IOException error) {
                if (resultForExitCode(process.waitFor()) == Result.CANCELLED) {
                    return Result.CANCELLED;
                }
                throw error;
            }
            int exitCode = process.waitFor();
            if (exitCode == 0) {
                onSuccess.run();
            }
            Result result = resultForExitCode(exitCode);
            if (result == Result.FAILED) {
                LOG.warning("BF656 instance updater exited with code " + exitCode);
            }
            return result;
        } finally {
            if (!startAttempted) {
                stopUnstartedCore(process);
            } else if (process.isAlive()) {
                // The child still owns synchronization and may be using the working JAR.
                process.onExit().join();
            }
        }
    }

    /// Reads the protocol and logs without letting a silent child block the startup deadline.
    private static void readCoreOutput(Process process, BlockingQueue<StartupSignal> signals) {
        Thread reader = new Thread(() -> {
            try (BufferedReader output = process.inputReader(StandardCharsets.UTF_8)) {
                for (@Nullable String line; (line = output.readLine()) != null; ) {
                    @Nullable StartupSignal signal = switch (line) {
                        case StandaloneLaunchProtocol.READY -> StartupSignal.READY;
                        case StandaloneLaunchProtocol.WAITING_FOR_PLAYER -> StartupSignal.WAITING_FOR_PLAYER;
                        case StandaloneLaunchProtocol.PLAYER_RESPONDED -> StartupSignal.PLAYER_RESPONDED;
                        default -> null;
                    };
                    if (signal == null) {
                        LOG.info("[BF656 instance updater] " + line);
                    } else {
                        signals.offer(signal);
                    }
                }
            } catch (IOException e) {
                if (process.isAlive()) {
                    LOG.warning("Could not read BF656 instance updater output", e);
                }
            } finally {
                signals.offer(StartupSignal.ENDED);
            }
        }, "bf656-updater-output");
        reader.setDaemon(true);
        reader.start();
    }

    /// Waits for readiness with a finite deadline, except during the core's own preset prompts.
    private static boolean awaitReady(BlockingQueue<StartupSignal> signals, StartupControl control)
            throws InterruptedException {
        long budget = control.timeout().toNanos();
        long deadline = System.nanoTime() + budget;
        boolean waitingForPlayer = false;
        while (true) {
            control.checkpoint();
            long remaining = waitingForPlayer ? STARTUP_POLL_NANOS : deadline - System.nanoTime();
            if (remaining <= 0) {
                LOG.warning("Timed out waiting for the BF656 instance updater to initialize");
                return false;
            }
            @Nullable StartupSignal signal = signals.poll(Math.min(STARTUP_POLL_NANOS, remaining), TimeUnit.NANOSECONDS);
            if (signal == StartupSignal.READY) {
                return true;
            }
            if (signal == StartupSignal.ENDED) {
                return false;
            }
            if (signal == StartupSignal.WAITING_FOR_PLAYER) {
                waitingForPlayer = true;
            } else if (signal == StartupSignal.PLAYER_RESPONDED && waitingForPlayer) {
                waitingForPlayer = false;
                deadline = System.nanoTime() + budget;
            }
        }
    }

    /// Stops an unauthorised core and its helpers before allowing another core to try the directory.
    private static void stopUnstartedCore(Process process) throws IOException, InterruptedException {
        @Unmodifiable List<ProcessHandle> helpers = process.descendants().toList();
        process.destroyForcibly();
        helpers.forEach(ProcessHandle::destroyForcibly);
        CompletableFuture<?> @Unmodifiable [] exits = helpers.stream().filter(ProcessHandle::isAlive)
                .map(ProcessHandle::onExit).toArray(CompletableFuture<?>[]::new);
        try {
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                throw new IOException("Could not stop the BF656 instance updater during startup");
            }
            CompletableFuture.allOf(exits).get(5, TimeUnit.SECONDS);
        } catch (ExecutionException | TimeoutException e) {
            throw new IOException("Could not stop the BF656 instance updater helpers during startup", e);
        }
    }

    /// Startup signals sent by a standalone core or detected through its output/exit.
    private enum StartupSignal {
        READY, WAITING_FOR_PLAYER, PLAYER_RESPONDED, ENDED
    }

    /// The startup budget and the launcher-authorised boundary for one update attempt.
    @NotNullByDefault
    record StartupControl(Duration timeout, BooleanSupplier cancelled, Runnable authorize) {
        /// Rejects launcher cancellation before an updater may synchronize.
        void checkpoint() {
            if (cancelled.getAsBoolean()) {
                throw new CancellationException();
            }
        }
    }

    /// Maps the standalone process contract to the launch gate, including unexpected exits.
    static Result resultForExitCode(int exitCode) {
        return switch (exitCode) {
            case 0, 2 -> Result.ALLOWED;
            case 3 -> Result.CANCELLED;
            default -> Result.FAILED;
        };
    }

    /// Reuses or replaces the bundled JAR in this run directory's launcher cache, under the cache lock.
    static Path prepareCore(Path directory) throws IOException {
        Path target = directory.resolve("bundled/UpdateAgent_core.jar");
        Path cache = target.getParent();
        if (matchesCore(target)) {
            return target;
        }
        Files.createDirectories(cache);
        Path temporary = Files.createTempFile(cache, "updater-", ".jar");
        try (@Nullable InputStream resource = BF656InstanceUpdater.class.getResourceAsStream(CORE_RESOURCE)) {
            if (resource == null) {
                throw new IOException("Missing bundled BF656 updater core");
            }
            Files.copy(resource, temporary, StandardCopyOption.REPLACE_EXISTING);
            if (!matchesCore(temporary)) {
                throw new IOException("SHA-256 mismatch for bundled BF656 updater core");
            }
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
            return target;
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    /// Verifies the shipped core before passing it to a child process.
    private static boolean matchesCore(Path path) throws IOException {
        return Files.isRegularFile(path) && CORE_HASH.equals(DigestUtils.digestToString("SHA-256", path));
    }

    /// Gets the Java executable for BF656 itself, independently of the selected game's Java.
    private static Path launcherJava() throws IOException {
        @Nullable JavaRuntime runtime = JavaRuntime.getDefault();
        if (runtime == null) {
            throw new IOException("The launcher Java executable is unavailable");
        }
        return runtime.getBinary();
    }
}
