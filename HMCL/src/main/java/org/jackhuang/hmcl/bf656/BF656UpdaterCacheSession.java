// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.bf656;

import org.jackhuang.hmcl.task.Schedulers;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Owns the launcher cache lock and temporary files through the updater's exit, even after an interrupted launch.
@NotNullByDefault
final class BF656UpdaterCacheSession implements AutoCloseable {
    /// Maximum time to retry deleting a working JAR after Windows reports that it is still open.
    private static final Duration CLEANUP_TIMEOUT = Duration.ofSeconds(1);

    /// The core cache for the selected run directory.
    private final Path directory;

    /// Keeps the cache lock open for the lifetime of this session.
    private final FileChannel channel;

    /// Excludes another launch using this cache, including while the child finishes in the background.
    private final FileLock lock;

    /// The outstanding child, when synchronous supervision ended before the child exited.
    private @Nullable Completion completion;

    /// @param process the child whose exit ends the session
    /// @param core the executable to retain until the child exits
    /// @param onSuccess publishes the cache on exit code zero, or null if synchronization was not authorized
    @NotNullByDefault
    private record Completion(Process process, Path core, @Nullable Runnable onSuccess) {
    }

    /// Takes ownership of the open channel and its lock.
    private BF656UpdaterCacheSession(Path directory, FileChannel channel, FileLock lock) {
        this.directory = directory;
        this.channel = channel;
        this.lock = lock;
    }

    /// Acquires the launcher cache lock before inspecting or writing its contents.
    static BF656UpdaterCacheSession open(Path directory, Path gameDirectory) throws IOException {
        FileChannel channel = FileChannel.open(directory.resolve("cache.lock"),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        try {
            return new BF656UpdaterCacheSession(directory, channel,
                    BF656UpdaterCoreCache.acquireLock(channel, gameDirectory));
        } catch (IOException | RuntimeException e) {
            try {
                channel.close();
            } catch (IOException closeFailure) {
                e.addSuppressed(closeFailure);
            }
            throw e;
        }
    }

    /// Removes interrupted writes and working copies while holding both the cache and standalone locks.
    void cleanInterruptedFiles(Path gameDirectory) throws IOException {
        Path state = Files.createDirectories(gameDirectory.resolve(".mc-update"));
        try (FileChannel gameChannel = FileChannel.open(state.resolve("standalone.lock"),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             FileLock gameLock = BF656UpdaterCoreCache.acquireLock(gameChannel, gameDirectory)) {
            try (DirectoryStream<Path> files = Files.newDirectoryStream(directory,
                    "{updater-*.jar,updater-*.jar.process,remote-*.tmp}")) {
                for (Path file : files) {
                    String name = file.getFileName().toString();
                    if (name.matches("remote-[0-9]+\\.tmp")) {
                        deleteTemporaryFile(file);
                    } else if (name.matches("updater-[0-9]+\\.jar") && !hasLiveProcess(file)) {
                        discardWorkingJar(file);
                    } else if (name.matches("updater-[0-9]+\\.jar\\.process")) {
                        Path jar = file.resolveSibling(name.substring(0, name.lastIndexOf('.')));
                        if (Files.notExists(jar, LinkOption.NOFOLLOW_LINKS)) {
                            deleteTemporaryFile(file);
                        }
                    }
                }
            } catch (IOException | DirectoryIteratorException e) {
                LOG.warning("Could not inspect interrupted BF656 updater files", e);
            }
            Path bundled = directory.resolve("bundled");
            if (Files.isDirectory(bundled, LinkOption.NOFOLLOW_LINKS)) {
                try (DirectoryStream<Path> files = Files.newDirectoryStream(bundled, "updater-*.jar")) {
                    for (Path file : files) {
                        if (file.getFileName().toString().matches("updater-[0-9]+\\.jar")) {
                            deleteTemporaryFile(file);
                        }
                    }
                } catch (IOException | DirectoryIteratorException e) {
                    LOG.warning("Could not inspect interrupted BF656 bundled core extraction", e);
                }
            }
        }
    }

    /// Marks the fork window so a crash before the PID is written cannot expose a working JAR to cleanup.
    void beforeSpawn(Path core) throws IOException {
        if (isWorkingJar(core)) {
            Files.writeString(processRecord(core), "pending", StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW);
        }
    }

    /// Records a child's identity before it can receive START.
    void recordProcess(Path core, ProcessHandle process) throws IOException {
        if (isWorkingJar(core)) {
            String started = process.info().startInstant().map(Instant::toString).orElse("");
            Files.writeString(processRecord(core), process.pid() + "\n" + started);
        }
    }

    /// Retains the child, cache lock and working JAR until an exit callback can finish the session.
    void finishOnExit(Process process, Path core, @Nullable Runnable onSuccess) {
        completion = new Completion(process, core, onSuccess);
    }

    /// Clears the working copy after an ordinary exit or leaves it to the exit callback.
    void discardIfFinished(Path workingJar) {
        if (completion == null || !completion.core().equals(workingJar)) {
            discardWorkingJar(workingJar);
        }
    }

    /// Releases an ordinary launch immediately and registers asynchronous cleanup for a detached child.
    @Override
    public void close() throws IOException {
        @Nullable Completion deferred = completion;
        if (deferred == null) {
            releaseLock();
            return;
        }
        deferred.process().onExit().thenRunAsync(() -> completeDeferred(deferred), Schedulers.io());
    }

    /// Commits a successful detached run, cleans its JAR, and releases its lock without resuming the game launch.
    private void completeDeferred(Completion deferred) {
        try {
            @Nullable Runnable onSuccess = deferred.onSuccess();
            if (onSuccess != null && deferred.process().exitValue() == 0) {
                onSuccess.run();
            }
        } finally {
            try {
                if (isWorkingJar(deferred.core())) {
                    discardWorkingJar(deferred.core());
                }
            } finally {
                try {
                    releaseLock();
                } catch (IOException e) {
                    LOG.warning("Could not release the BF656 updater cache lock", e);
                }
            }
        }
    }

    /// Releases the lock and closes the channel if either close operation fails.
    private void releaseLock() throws IOException {
        try (channel; lock) {
        }
    }

    /// Identifies the temporary copies alongside the cache lock, including the remote fallback.
    private boolean isWorkingJar(Path core) {
        return directory.equals(core.getParent());
    }

    /// Locates the process identity associated with one working JAR.
    private static Path processRecord(Path jar) {
        return jar.resolveSibling(jar.getFileName() + ".process");
    }

    /// Preserves a working copy if its recorded child is alive or the identity cannot be determined safely.
    private static boolean hasLiveProcess(Path jar) {
        Path record = processRecord(jar);
        if (Files.notExists(record, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        if (!Files.isRegularFile(record, LinkOption.NOFOLLOW_LINKS)) {
            return true;
        }
        try {
            if (Files.size(record) > 256) {
                return true;
            }
            @Unmodifiable List<String> lines = Files.readAllLines(record);
            long pid = Long.parseLong(lines.get(0));
            @Nullable Instant started = lines.size() > 1 ? Instant.parse(lines.get(1)) : null;
            return ProcessHandle.of(pid).filter(ProcessHandle::isAlive)
                    .filter(process -> started == null || process.info().startInstant().map(started::equals).orElse(true))
                    .isPresent();
        } catch (IOException | IllegalArgumentException | IndexOutOfBoundsException | DateTimeException e) {
            return true;
        }
    }

    /// Deletes the working copy and its process record, retrying short-lived Windows sharing errors.
    private static void discardWorkingJar(Path jar) {
        long deadline = System.nanoTime() + CLEANUP_TIMEOUT.toNanos();
        while (true) {
            try {
                if (Files.isRegularFile(jar, LinkOption.NOFOLLOW_LINKS)) {
                    Files.deleteIfExists(jar);
                }
                deleteTemporaryFile(processRecord(jar));
                return;
            } catch (IOException e) {
                if (deadline - System.nanoTime() <= 0 || Thread.currentThread().isInterrupted()) {
                    LOG.warning("Could not delete the temporary BF656 updater immediately", e);
                    return;
                }
            }
            try {
                TimeUnit.MILLISECONDS.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /// Removes a generated regular file without following links or aborting the remaining cleanup.
    private static void deleteTemporaryFile(Path file) {
        if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            try {
                Files.deleteIfExists(file);
            } catch (IOException e) {
                LOG.warning("Could not remove an interrupted BF656 updater file " + file, e);
            }
        }
    }
}
