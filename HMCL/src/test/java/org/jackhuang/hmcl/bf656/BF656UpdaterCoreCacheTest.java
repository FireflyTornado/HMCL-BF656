// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.bf656;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zack88604.autoupdater.application.StandaloneLaunchProtocol;
import com.zack88604.autoupdater.config.AgentConfig;
import com.zack88604.autoupdater.config.DownloadSettings;
import com.zack88604.autoupdater.infrastructure.http.ServerClient;
import org.jackhuang.hmcl.util.DigestUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Exercises the signed release and fallback flow using the existing HTTP routes and real Java subprocesses.
@NotNullByDefault
class BF656UpdaterCoreCacheTest {
    /// Keeps the last successful release through failed startups, sync failures and verified skips.
    @Test
    void selectsCoresUsingSignedMetadataAndReadiness(@TempDir Path directory) throws Exception {
        KeyPair publisher = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        KeyPair otherPublisher = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        String pin = Base64.getEncoder().encodeToString(publisher.getPublic().getEncoded());
        String keyId = keyId(publisher);
        byte @Unmodifiable [] stable = core(directory, "stable", Startup.READY, 0, StandaloneLaunchProtocol.VERSION);
        byte @Unmodifiable [] failsToStart = core(directory, "startup-failed", Startup.EXIT, 1, StandaloneLaunchProtocol.VERSION);
        byte @Unmodifiable [] failsAfterReady = core(directory, "sync-failed", Startup.READY, 1, StandaloneLaunchProtocol.VERSION);
        byte @Unmodifiable [] legacy = core(directory, "legacy", Startup.EXIT, 0, "1");
        byte @Unmodifiable [] skipped = core(directory, "skipped", Startup.READY, 2, StandaloneLaunchProtocol.VERSION);
        byte @Unmodifiable [] replacement = core(directory, "replacement", Startup.READY, 0, StandaloneLaunchProtocol.VERSION);
        Path instanceRoot = directory.resolve("instance");
        Path game = Files.createDirectory(directory.resolve("game"));
        Path cacheDirectory = instanceRoot.resolve(".hmcl/cache/instance-updater");
        Path remote = cacheDirectory.resolve("remote.zip");
        Path config = game.resolve("mc-update.properties");
        AtomicReference<byte[]> envelope = new AtomicReference<>(signed(publisher, stable, true));
        AtomicReference<byte[]> jar = new AtomicReference<>(stable);
        AtomicBoolean manifestAvailable = new AtomicBoolean(true);
        AtomicInteger agentRequests = new AtomicInteger();
        AtomicInteger keyRequests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v3/manifest", exchange -> {
            if (manifestAvailable.get()) {
                respond(exchange, 200, envelope.get());
            } else {
                respond(exchange, 404, new byte[0]);
            }
        });
        server.createContext("/api/v3/manifest-public-key", exchange -> {
            keyRequests.incrementAndGet();
            respond(exchange, 404, new byte[0]);
        });
        server.createContext("/api/agent", exchange -> {
            agentRequests.incrementAndGet();
            respond(exchange, 200, jar.get());
        });
        String serverConfig = "server=http://127.0.0.1:" + server.getAddress().getPort() + "/\n"
                + "max-no-progress-failures=1\n";
        Files.writeString(config, serverConfig + "manifest-public-key=" + pin + "\nmanifest-key-id=" + keyId + "\n");
        server.start();
        try {
            assertEquals(BF656InstanceUpdater.Result.ALLOWED, synchronize(game, instanceRoot));
            Path trust = game.resolve(".mc-update/manifest-key-trust.properties");
            assertTrue(Files.readString(trust).contains("key-id=" + keyId));
            Files.writeString(config, serverConfig);
            assertEquals(BF656InstanceUpdater.Result.ALLOWED, synchronize(game.resolve("."), instanceRoot));
            assertEquals(1, agentRequests.get());

            envelope.set(signed(otherPublisher, failsToStart, true));
            assertEquals(BF656InstanceUpdater.Result.ALLOWED, synchronize(game, instanceRoot));
            envelope.set(signed(publisher, failsToStart, false));
            assertEquals(BF656InstanceUpdater.Result.ALLOWED, synchronize(game, instanceRoot));
            envelope.set(signed(publisher, failsToStart, true, "0".repeat(64)));
            assertEquals(BF656InstanceUpdater.Result.ALLOWED, synchronize(game, instanceRoot));
            assertEquals(1, agentRequests.get());
            assertEquals(0, keyRequests.get());

            envelope.set(signed(publisher, failsToStart, true));
            byte[] corrupt = failsToStart.clone();
            corrupt[0] ^= 1;
            jar.set(corrupt);
            assertEquals(BF656InstanceUpdater.Result.ALLOWED, synchronize(game, instanceRoot));
            assertEquals(2, agentRequests.get());
            jar.set(failsToStart);
            assertEquals(BF656InstanceUpdater.Result.ALLOWED, synchronize(game, instanceRoot));
            assertEquals(BF656InstanceUpdater.Result.ALLOWED, synchronize(game, instanceRoot));
            assertEquals(4, agentRequests.get());

            envelope.set(signed(publisher, legacy, true));
            jar.set(legacy);
            assertEquals(BF656InstanceUpdater.Result.ALLOWED, synchronize(game, instanceRoot));
            assertEquals(5, agentRequests.get());

            envelope.set(signed(publisher, failsAfterReady, true));
            jar.set(failsAfterReady);
            assertEquals(BF656InstanceUpdater.Result.FAILED, synchronize(game, instanceRoot));
            assertEquals(6, agentRequests.get());
            assertCachedJar(remote, stable);
            manifestAvailable.set(false);
            assertEquals(BF656InstanceUpdater.Result.ALLOWED, synchronize(game, instanceRoot));
            manifestAvailable.set(true);

            envelope.set(signed(publisher, skipped, true));
            jar.set(skipped);
            assertEquals(BF656InstanceUpdater.Result.ALLOWED, synchronize(game, instanceRoot));
            assertCachedJar(remote, stable);

            envelope.set(signed(publisher, replacement, true));
            jar.set(replacement);
            assertEquals(BF656InstanceUpdater.Result.ALLOWED, synchronize(game, instanceRoot));
            assertCachedJar(remote, replacement);

            Path otherInstanceRoot = directory.resolve("other-instance");
            envelope.set(signed(publisher, stable, true));
            jar.set(stable);
            assertEquals(BF656InstanceUpdater.Result.ALLOWED, synchronize(game, otherInstanceRoot));
            assertCachedJar(otherInstanceRoot.resolve(".hmcl/cache/instance-updater/remote.zip"), stable);
            assertCachedJar(remote, replacement);
        } finally {
            server.stop(0);
        }
        assertEquals(BF656InstanceUpdater.Result.ALLOWED, synchronize(game, instanceRoot));
        assertEquals("stable\n".repeat(6) + "startup-failed\nstable\nstartup-failed\nstable\n"
                        + "stable\nsync-failed\nstable\nskipped\nreplacement\nstable\nreplacement\n",
                Files.readString(game.resolve("starts.txt")));
        try (var files = Files.list(cacheDirectory)) {
            assertEquals(Set.of("bundled", "remote.zip", "cache.lock"),
                    Set.copyOf(files.map(path -> path.getFileName().toString()).toList()));
        }
        assertFalse(Files.exists(game.resolve(".hmcl")));
        assertFalse(Files.exists(game.resolve(".mc-update/instance-updater")));
    }

    /// Releases the bundled core offline and rejects both an old cache and an expired current archive.
    @Test
    void fallsBackToTheBundledCoreWithoutReusingLegacyFiles(@TempDir Path directory) throws Exception {
        KeyPair publisher = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        byte @Unmodifiable [] jar = core(directory, "legacy-cached", Startup.READY, 0, StandaloneLaunchProtocol.VERSION);
        Path instanceRoot = directory.resolve("instance");
        Path game = Files.createDirectory(directory.resolve("game"));
        Path sharedJar = directory.resolve(".hmcl/dependencies/universal/instance-updater")
                .resolve(DigestUtils.digestToString("SHA-256", jar)).resolve("UpdateAgent_core.jar");
        Files.createDirectories(sharedJar.getParent());
        Files.write(sharedJar, jar);
        Path state = Files.createDirectory(game.resolve(".mc-update"));
        Path oldManifest = state.resolve("bf656-last-ready-manifest.json");
        Files.write(oldManifest, signed(publisher, jar, true));
        Path oldTemporary = Files.writeString(state.resolve("updater-1234.tmp"), "incomplete readiness record");
        Path resourceManifest = Files.writeString(state.resolve("signed-manifest-cache.properties"), "game resources");

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v3/manifest", exchange -> respond(exchange, 404, new byte[0]));
        String config = "server=http://127.0.0.1:" + server.getAddress().getPort() + "\n"
                + "max-no-progress-failures=1\nmanifest-public-key="
                + Base64.getEncoder().encodeToString(publisher.getPublic().getEncoded())
                + "\nmanifest-key-id=" + keyId(publisher) + "\n";
        Path configFile = Files.writeString(game.resolve("mc-update.properties"), config);
        server.start();
        try {
            Path cache = instanceRoot.resolve(".hmcl/cache/instance-updater");
            BF656UpdaterCoreCache coreCache = new BF656UpdaterCoreCache(cache, game.toRealPath(),
                    AgentConfig.loadStandalone(configFile, game.toRealPath()));
            Path workingJar = directory.resolve("working.jar");
            assertNull(coreCache.stageFallback("", null, workingJar, () -> false));

            // A missing Java executable lets us exercise the offline fallback without opening the real updater GUI.
            Path missingJava = directory.resolve("missing-java");
            assertThrows(IOException.class, () -> BF656InstanceUpdater.synchronize(game, instanceRoot, missingJava));
            assertTrue(Files.isRegularFile(cache.resolve("bundled/UpdateAgent_core.jar")));
            assertFalse(Files.exists(cache.resolve("remote.zip")));
            assertFalse(Files.exists(oldManifest));
            assertFalse(Files.exists(oldTemporary));
            assertEquals("game resources", Files.readString(resourceManifest));

            try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(cache.resolve("remote.zip")))) {
                zip.putNextEntry(new ZipEntry("manifest.json"));
                zip.write(signed(publisher, jar, false));
                zip.putNextEntry(new ZipEntry("UpdateAgent_core.jar"));
                zip.write(jar);
            }
            assertNull(coreCache.stageFallback("", null, workingJar, () -> false));
        } finally {
            server.stop(0);
        }
    }

    /// Immediately removes generated files from the shared legacy layout and preserves other data.
    @Test
    void deletesSharedLegacyFilesOnTheFirstCleanup(@TempDir Path directory) throws IOException {
        Path dependencies = directory.resolve("dependencies");
        Path cache = dependencies.resolve("universal/instance-updater");
        Path oldHash = Files.createDirectories(cache.resolve("a".repeat(64)));
        Files.writeString(oldHash.resolve("UpdateAgent_core.jar"), "legacy core");
        Files.writeString(oldHash.resolve("core-1234.jar"), "incomplete legacy remote core");
        Files.writeString(oldHash.resolve("updater-1234.jar"), "incomplete legacy bundled core");
        Path otherHash = Files.createDirectories(cache.resolve("b".repeat(64)));
        Path recentCore = Files.writeString(otherHash.resolve("UpdateAgent_core.jar"), "recent legacy core");
        Path otherFile = Files.writeString(otherHash.resolve("keep.txt"), "user file");
        Path unrelatedCache = Files.createDirectories(cache.resolve("other"));
        Path unrelatedFile = Files.writeString(unrelatedCache.resolve("UpdateAgent_core.jar"), "unrelated file");
        Path currentCache = Files.createDirectories(directory.resolve("cache/instance-updater"));
        Path currentArchive = Files.writeString(currentCache.resolve("remote.zip"), "current archive");

        BF656LegacyUpdaterCache.cleanSharedCache(dependencies);
        BF656LegacyUpdaterCache.cleanSharedCache(dependencies);
        assertFalse(Files.exists(oldHash));
        assertFalse(Files.exists(recentCore));
        assertTrue(Files.exists(otherFile));
        assertTrue(Files.exists(unrelatedFile));
        assertTrue(Files.exists(currentArchive));
    }

    /// Reads the permanent remote archive rather than a temporary executable.
    private static void assertCachedJar(Path archive, byte @Unmodifiable [] expected) throws IOException {
        try (ZipFile zip = new ZipFile(archive.toFile())) {
            @Nullable ZipEntry entry = zip.getEntry("UpdateAgent_core.jar");
            assertNotNull(entry);
            try (InputStream input = zip.getInputStream(entry)) {
                assertArrayEquals(expected, input.readAllBytes());
            }
        }
    }

    /// Exercises non-atomic publication, interrupted replacement, verification failure, and backup recovery.
    @Test
    void keepsThePreviousRemoteArchiveUntilNonAtomicReplacementIsVerified(@TempDir Path directory) throws Exception {
        KeyPair publisher = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        byte @Unmodifiable [] previous = core(directory, "previous", Startup.READY, 0, StandaloneLaunchProtocol.VERSION);
        byte @Unmodifiable [] next = core(directory, "next", Startup.READY, 0, StandaloneLaunchProtocol.VERSION);
        Path previousCore = directory.resolve("previous.jar");
        Path nextCore = directory.resolve("next.jar");
        Path game = Files.createDirectory(directory.resolve("game"));
        Path config = Files.writeString(game.resolve("mc-update.properties"),
                "server=http://127.0.0.1:1\n"
                        + "manifest-public-key=" + Base64.getEncoder().encodeToString(publisher.getPublic().getEncoded())
                        + "\nmanifest-key-id=" + keyId(publisher) + "\n");
        Path cacheDirectory = Files.createDirectory(directory.resolve("cache"));
        Path active = cacheDirectory.resolve("remote.zip");
        Path backup = cacheDirectory.resolve("remote.previous.zip");
        AtomicInteger replacementFailure = new AtomicInteger();
        AtomicInteger ordinaryMoves = new AtomicInteger();
        BF656UpdaterCoreCache cache = new BF656UpdaterCoreCache(cacheDirectory, game.toRealPath(),
                AgentConfig.loadStandalone(config, game.toRealPath()), (source, target, options) -> {
                    if (Arrays.asList(options).contains(StandardCopyOption.ATOMIC_MOVE)) {
                        if (Files.exists(target)) {
                            throw new FileAlreadyExistsException(target.toString());
                        }
                        throw new AtomicMoveNotSupportedException(source.toString(), target.toString(), "test provider");
                    }
                    ordinaryMoves.incrementAndGet();
                    if (replacementFailure.get() != 0) {
                        Files.writeString(target, "incomplete archive");
                        if (replacementFailure.get() == 1) {
                            throw new IOException("interrupted replacement");
                        }
                        return;
                    }
                    Files.move(source, target, options);
                });
        var oldCandidate = new BF656UpdaterCoreCache.Candidate(DigestUtils.digestToString("SHA-256", previous),
                new String(signed(publisher, previous, true), StandardCharsets.UTF_8));
        var nextCandidate = new BF656UpdaterCoreCache.Candidate(DigestUtils.digestToString("SHA-256", next),
                new String(signed(publisher, next, true), StandardCharsets.UTF_8));

        cache.remember(oldCandidate, previousCore);
        assertCachedJar(active, previous);
        assertFalse(Files.exists(backup));

        replacementFailure.set(1);
        cache.remember(nextCandidate, nextCore);
        assertEquals("incomplete archive", Files.readString(active));
        assertCachedJar(backup, previous);

        replacementFailure.set(2);
        cache.remember(nextCandidate, nextCore);
        assertEquals("incomplete archive", Files.readString(active));
        assertCachedJar(backup, previous);
        assertEquals(3, ordinaryMoves.get());

        Path workingJar = directory.resolve("recovered.jar");
        @Nullable BF656UpdaterCoreCache.Candidate recovered = cache.stageFallback("", null, workingJar, () -> false);
        assertNotNull(recovered);
        assertEquals(oldCandidate, recovered);
        assertArrayEquals(previous, Files.readAllBytes(workingJar));
        Files.delete(active);
        assertEquals(oldCandidate, cache.stageFallback("", null, workingJar, () -> false));

        replacementFailure.set(0);
        cache.remember(recovered, workingJar);
        assertCachedJar(active, previous);
        assertFalse(Files.exists(backup));
        cache.remember(nextCandidate, nextCore);
        assertCachedJar(active, next);
        assertFalse(Files.exists(backup));

        Files.copy(active, backup);
        assertNotNull(cache.stageFallback("", null, workingJar, () -> false));
        assertFalse(Files.exists(backup));
    }

    /// A chunked response must obey a byte limit even when the mirror omits Content-Length.
    @Test
    void rejectsOversizedMetadataAndTriesTheNextMirror() throws IOException {
        AtomicInteger oversized = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String root = "http://127.0.0.1:" + server.getAddress().getPort();
        String manifest = "/api/v3/manifest";
        String key = "/api/v3/manifest-public-key";
        byte[] ok = "{\n\"ok\":true\n}".getBytes(StandardCharsets.UTF_8);
        server.createContext("/bad" + manifest, exchange -> {
            oversized.incrementAndGet();
            oversizedBody(exchange, ServerClient.MAX_MANIFEST_BYTES + 1, new byte[8192]);
        });
        server.createContext("/bad" + key, exchange -> {
            oversized.incrementAndGet();
            oversizedBody(exchange, 64 * 1024 + 2, "\u00e9".repeat(4096).getBytes(StandardCharsets.UTF_8));
        });
        server.createContext("/ok" + manifest, exchange -> respond(exchange, 200, ok));
        server.createContext("/ok" + key, exchange -> respond(exchange, 200, ok));
        server.start();
        try {
            for (String endpoint : List.of(manifest, key)) {
                ServerClient client = new ServerClient(List.of(root + "/bad", root + "/ok"),
                        new SilentListener(), DownloadSettings.defaults());
                assertEquals(new String(ok, StandardCharsets.UTF_8), client.getWithFallback(endpoint));
                assertEquals(root + "/ok", client.getCurrentServer());
            }
            assertEquals(2, oversized.get());
        } finally {
            server.stop(0);
        }
    }

    /// Startup timeouts stop stalled processes, while cancellation and player prompts remain distinct.
    @Test
    void stopsAnUnreadyCoreBeforeFallingBackAndHonorsCancellation(@TempDir Path directory) throws Exception {
        KeyPair publisher = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        byte @Unmodifiable [] stable = core(directory, "stable", Startup.READY, 0, StandaloneLaunchProtocol.VERSION);
        byte @Unmodifiable [] stalled = core(directory, "stalled", Startup.STALL, 1, StandaloneLaunchProtocol.VERSION);
        byte @Unmodifiable [] waiting = core(directory, "waiting", Startup.PROMPT, 0, StandaloneLaunchProtocol.VERSION);
        Path game = Files.createDirectory(directory.resolve("game"));
        Path instanceRoot = directory.resolve("instance");
        Path pidFile = game.resolve("stalled.pid");
        AtomicReference<byte[]> envelope = new AtomicReference<>(signed(publisher, stable, true));
        AtomicReference<byte[]> artifact = new AtomicReference<>(stable);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v3/manifest", exchange -> respond(exchange, 200, envelope.get()));
        server.createContext("/api/agent", exchange -> respond(exchange, 200, artifact.get()));
        Files.writeString(game.resolve("mc-update.properties"),
                "server=http://127.0.0.1:" + server.getAddress().getPort() + "\n"
                        + "manifest-public-key=" + Base64.getEncoder().encodeToString(publisher.getPublic().getEncoded()) + "\n"
                        + "manifest-key-id=" + keyId(publisher) + "\n");
        server.start();
        try {
            assertEquals(BF656InstanceUpdater.Result.ALLOWED, synchronize(game, instanceRoot));
            envelope.set(signed(publisher, stalled, true));
            artifact.set(stalled);
            var deadline = Duration.ofSeconds(3);
            var normal = new BF656InstanceUpdater.StartupControl(deadline, () -> false, () -> {});
            assertEquals(BF656InstanceUpdater.Result.ALLOWED,
                    BF656InstanceUpdater.synchronize(game, instanceRoot, testJava(), normal));
            assertFalse(coreIsAlive(pidFile));
            assertEquals("stable\nstalled\nstable\n", Files.readString(game.resolve("starts.txt")));

            Files.delete(pidFile);
            var cancelled = new BF656InstanceUpdater.StartupControl(deadline, () -> Files.exists(pidFile), () -> {});
            assertThrows(CancellationException.class,
                    () -> BF656InstanceUpdater.synchronize(game, instanceRoot, testJava(), cancelled));
            assertFalse(coreIsAlive(pidFile));
            assertEquals("stable\nstalled\nstable\nstalled\n", Files.readString(game.resolve("starts.txt")));
            assertCachedJar(instanceRoot.resolve(".hmcl/cache/instance-updater").resolve("remote.zip"),
                    stable);

            envelope.set(signed(publisher, waiting, true));
            artifact.set(waiting);
            var concurrent = new BF656InstanceUpdater.StartupControl(deadline, () -> false, () -> {
                IOException busy = assertThrows(IOException.class, () -> synchronize(game.resolve("."), instanceRoot));
                assertTrue(busy.getMessage().startsWith("An update is already running"));
            });
            assertEquals(BF656InstanceUpdater.Result.ALLOWED,
                    BF656InstanceUpdater.synchronize(game, instanceRoot, testJava(), concurrent));
            assertEquals("stable\nstable\nwaiting\n", Files.readString(game.resolve("syncs.txt")));
        } finally {
            server.stop(0);
        }
    }

    /// Interrupts the launcher after START while the child is running and commits only on its later success.
    @Test
    void interruptedLaunchHandsOffTheCacheUntilTheCoreExits(@TempDir Path directory) throws Exception {
        KeyPair publisher = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        byte @Unmodifiable [] jar = core(directory, "working", Startup.HOLD_AFTER_START, 0,
                StandaloneLaunchProtocol.VERSION);
        byte @Unmodifiable [] envelope = signed(publisher, jar, true);
        Path game = Files.createDirectory(directory.resolve("game"));
        Path instanceRoot = directory.resolve("instance");
        Path cache = instanceRoot.resolve(".hmcl/cache/instance-updater");
        Path pidFile = game.resolve("working.pid");
        Path finish = game.resolve("finish-sync");
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v3/manifest", exchange -> respond(exchange, 200, envelope));
        server.createContext("/api/agent", exchange -> respond(exchange, 200, jar));
        Files.writeString(game.resolve("mc-update.properties"),
                "server=http://127.0.0.1:" + server.getAddress().getPort() + "\n"
                        + "manifest-public-key=" + Base64.getEncoder().encodeToString(publisher.getPublic().getEncoded())
                        + "\nmanifest-key-id=" + keyId(publisher) + "\n");
        FutureTask<BF656InstanceUpdater.Result> launch = new FutureTask<>(() -> synchronize(game, instanceRoot));
        Thread worker = new Thread(launch, "interrupted-updater-test");
        server.start();
        worker.start();
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
                while (!Files.isRegularFile(pidFile)) {
                    Thread.sleep(20);
                }
            });
            worker.interrupt();
            ExecutionException failure = assertThrows(ExecutionException.class, () -> launch.get(3, TimeUnit.SECONDS));
            assertInstanceOf(InterruptedException.class, failure.getCause());
            assertTrue(coreIsAlive(pidFile));
            Path workingJar;
            try (var files = Files.newDirectoryStream(cache, "updater-*.jar")) {
                workingJar = files.iterator().next();
            }
            Path record = workingJar.resolveSibling(workingJar.getFileName() + ".process");
            assertTrue(Files.exists(record));
            assertFalse(Files.exists(cache.resolve("remote.zip")));
            IOException busy = assertThrows(IOException.class, () -> synchronize(game, instanceRoot));
            assertTrue(busy.getMessage().startsWith("An update is already running"));

            Files.createFile(finish);
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
                while (true) {
                    try (BF656UpdaterCacheSession session = BF656UpdaterCacheSession.open(cache, game.toRealPath())) {
                        assertFalse(Files.exists(workingJar));
                        assertFalse(Files.exists(record));
                        break;
                    } catch (IOException busyDuringCleanup) {
                        assertTrue(busyDuringCleanup.getMessage().startsWith("An update is already running"));
                        Thread.sleep(20);
                    }
                }
            });
            assertFalse(coreIsAlive(pidFile));
            assertCachedJar(cache.resolve("remote.zip"), jar);
        } finally {
            if (Files.notExists(finish)) {
                Files.createFile(finish);
            }
            worker.join(5_000);
            server.stop(0);
        }
    }

    /// Removes interrupted writes and expired process records while retaining live or uncertain working copies.
    @Test
    void cleansInterruptedFilesWithoutRemovingAnActiveCore(@TempDir Path directory) throws IOException {
        Path game = Files.createDirectory(directory.resolve("game"));
        Path cache = Files.createDirectory(directory.resolve("cache"));
        Path active = Files.createFile(cache.resolve("updater-1.jar"));
        Path reusedPid = Files.createFile(cache.resolve("updater-2.jar"));
        Path stale = Files.createFile(cache.resolve("updater-3.jar"));
        Path pending = Files.createFile(cache.resolve("updater-4.jar"));
        Path orphanRecord = Files.createFile(cache.resolve("updater-5.jar.process"));
        Path stagedArchive = Files.createFile(cache.resolve("remote-6.tmp"));
        Path archive = Files.createFile(cache.resolve("remote.zip"));
        Path bundled = Files.createDirectory(cache.resolve("bundled"));
        Path stagedBundled = Files.createFile(bundled.resolve("updater-7.jar"));
        Path pinned = Files.createFile(bundled.resolve("UpdateAgent_core.jar"));
        ProcessHandle current = ProcessHandle.current();
        Path reusedRecord = Files.writeString(cache.resolve("updater-2.jar.process"), current.pid() + "\n" + Instant.EPOCH);
        try (BF656UpdaterCacheSession session = BF656UpdaterCacheSession.open(cache, game)) {
            session.beforeSpawn(active);
            session.recordProcess(active, current);
            session.beforeSpawn(pending);
            session.cleanInterruptedFiles(game);
            assertTrue(Files.exists(active));
            assertTrue(Files.exists(pending));
            assertTrue(Files.exists(archive));
            assertTrue(Files.exists(pinned));
            assertFalse(Files.exists(reusedPid));
            assertFalse(Files.exists(reusedRecord));
            assertFalse(Files.exists(stale));
            assertFalse(Files.exists(orphanRecord));
            assertFalse(Files.exists(stagedArchive));
            assertFalse(Files.exists(stagedBundled));
        }
    }

    /// Gives the client a body larger than its limit using repeated small chunks.
    private static void oversizedBody(HttpExchange exchange, int size, byte[] chunk) throws IOException {
        try (exchange) {
            exchange.sendResponseHeaders(200, 0);
            OutputStream output = exchange.getResponseBody();
            try {
                for (int remaining = size; remaining > 0; remaining -= chunk.length) {
                    output.write(chunk, 0, Math.min(chunk.length, remaining));
                }
            } catch (IOException ignored) {
                // A bounded reader can close the connection before the server's final flush.
            }
        }
    }

    /// Checks that fallback or cancellation waited for the previous process to exit.
    private static boolean coreIsAlive(Path pidFile) throws IOException {
        long pid = Long.parseLong(Files.readString(pidFile));
        return ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
    }

    /// Keeps transfer logs and progress out of the metadata boundary assertions.
    @NotNullByDefault
    private static final class SilentListener implements ServerClient.Listener {
        /// Ignores diagnostic logs from test mirrors.
        @Override
        public void onLog(String message) {}

        /// The test inspects the selected mirror directly.
        @Override
        public void onServerChanged(List<String> urls, String current) {}

        /// The test only fetches metadata.
        @Override
        public void onDownloadProgress(long total, long received) {}
    }

    /// Runs the test core with the Java runtime that is executing this test.
    private static BF656InstanceUpdater.Result synchronize(Path game, Path instanceRoot)
            throws IOException, InterruptedException {
        return BF656InstanceUpdater.synchronize(game, instanceRoot, testJava());
    }

    /// Resolves this test JVM's launcher for the same Java version on every platform.
    private static Path testJava() {
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        return Files.isRegularFile(java) ? java : java.resolveSibling("java.exe");
    }

    /// Wraps the current fixture in the same envelope format as the publishing server.
    private static byte[] signed(KeyPair pair, byte[] jar, boolean fresh) throws Exception {
        return signed(pair, jar, fresh, null);
    }

    /// Can sign an inconsistent inner hash to verify that the original verifier checks it.
    private static byte[] signed(KeyPair pair, byte[] jar, boolean fresh, @Nullable String forcedHash) throws Exception {
        long issued = Instant.now().getEpochSecond() - (fresh ? 10 : 500);
        String manifest = "{\"agent\":{\"hash\":\"" + DigestUtils.digestToString("SHA-256", jar)
                + "\",\"path\":\"UpdateAgent.jar\",\"size\":" + jar.length + "}}";
        String manifestHash = forcedHash == null
                ? DigestUtils.digestToString("SHA-256", manifest.getBytes(StandardCharsets.UTF_8)) : forcedHash;
        byte[] payload = ("{\"format\":\"mc-update-manifest-v1\",\"issued_at\":" + issued
                + ",\"expires_at\":" + (issued + 300) + ",\"manifest_sha256\":\""
                + manifestHash
                + "\",\"manifest\":" + manifest + "}").getBytes(StandardCharsets.UTF_8);
        Signature signer = Signature.getInstance("Ed25519");
        signer.initSign(pair.getPrivate());
        signer.update(payload);
        Base64.Encoder base64 = Base64.getEncoder();
        return ("{\"format\":\"mc-update-signed-manifest-v1\",\"algorithm\":\"Ed25519\",\"key_id\":\""
                + keyId(pair)
                + "\",\"payload\":\"" + base64.encodeToString(payload)
                + "\",\"signature\":\"" + base64.encodeToString(signer.sign()) + "\"}")
                .getBytes(StandardCharsets.UTF_8);
    }

    /// Derives the server's key identifier from the encoded public key.
    private static String keyId(KeyPair pair) {
        return "ed25519-" + DigestUtils.digestToString("SHA-256", pair.getPublic().getEncoded()).substring(0, 16);
    }

    /// Behavior of a test core during initialization and synchronization.
    private enum Startup {
        READY, EXIT, STALL, PROMPT,
        /// Keeps the child alive after START until the test releases it.
        HOLD_AFTER_START
    }

    /// Packages a tiny subprocess fixture with configurable startup and sync outcomes.
    private static byte[] core(Path directory, String label, Startup startup, int exit, String protocol)
            throws IOException {
        Path path = directory.resolve(label + ".jar");
        Manifest manifest = new Manifest();
        Attributes attributes = manifest.getMainAttributes();
        attributes.put(Attributes.Name.MANIFEST_VERSION, "1.0");
        attributes.put(Attributes.Name.MAIN_CLASS, TestCore.class.getName());
        attributes.putValue(StandaloneLaunchProtocol.MANIFEST_ATTRIBUTE, protocol);
        String classEntry = TestCore.class.getName().replace('.', '/') + ".class";
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(path), manifest)) {
            output.putNextEntry(new JarEntry(classEntry));
            try (@Nullable InputStream bytecode = TestCore.class.getResourceAsStream('/' + classEntry)) {
                assertNotNull(bytecode);
                bytecode.transferTo(output);
            }
            output.putNextEntry(new JarEntry("fixture.properties"));
            output.write(("label=" + label + "\nstartup=" + startup + "\nexit=" + exit + "\n")
                    .getBytes(StandardCharsets.UTF_8));
        }
        return Files.readAllBytes(path);
    }

    /// Serves one fixture body on the loopback server.
    private static void respond(HttpExchange exchange, int status, byte[] bytes) throws IOException {
        try (exchange) {
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }

    /// A standalone JAR entry point that records when the launcher picked it.
    @NotNullByDefault
    public static class TestCore {
        /// Records the attempt, optionally announces readiness, and exits with the configured result.
        public static void main(String[] args) throws Exception {
            Properties properties = new Properties();
            try (@Nullable InputStream input = TestCore.class.getResourceAsStream("/fixture.properties")) {
                if (input == null) {
                    throw new IOException("Missing fixture properties");
                }
                properties.load(input);
            }
            Files.writeString(Path.of("starts.txt"), properties.getProperty("label") + "\n",
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            String startup = properties.getProperty("startup");
            if ("STALL".equals(startup)) {
                Files.writeString(Path.of("stalled.pid"), Long.toString(ProcessHandle.current().pid()));
                Thread.sleep(60_000);
            }
            if ("PROMPT".equals(startup)) {
                System.out.println(StandaloneLaunchProtocol.WAITING_FOR_PLAYER);
                Thread.sleep(3_500);
                System.out.println(StandaloneLaunchProtocol.PLAYER_RESPONDED);
            }
            if ("READY".equals(startup) || "PROMPT".equals(startup) || "HOLD_AFTER_START".equals(startup)) {
                System.out.println(StandaloneLaunchProtocol.READY);
                BufferedReader commands = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
                if (!StandaloneLaunchProtocol.START.equals(commands.readLine())) {
                    System.exit(3);
                }
                Files.writeString(Path.of("syncs.txt"), properties.getProperty("label") + "\n",
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                if ("HOLD_AFTER_START".equals(startup)) {
                    Files.writeString(Path.of("working.pid"), Long.toString(ProcessHandle.current().pid()));
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
                    while (!Files.exists(Path.of("finish-sync")) && System.nanoTime() < deadline) {
                        Thread.sleep(20);
                    }
                }
            }
            System.exit(Integer.parseInt(properties.getProperty("exit")));
        }
    }
}
