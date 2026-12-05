// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.bf656;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zack88604.autoupdater.application.StandaloneLaunchProtocol;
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
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Exercises the signed release and fallback flow using the existing HTTP routes and real Java subprocesses.
@NotNullByDefault
class BF656UpdaterCoreCacheTest {
    /// Covers caching, offline reuse, invalid releases, pre-readiness failure and post-readiness failure.
    @Test
    void selectsCoresUsingSignedMetadataAndReadiness(@TempDir Path directory) throws Exception {
        KeyPair publisher = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        KeyPair otherPublisher = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        String pin = Base64.getEncoder().encodeToString(publisher.getPublic().getEncoded());
        String keyId = keyId(publisher);
        core(directory, "bundled", Startup.READY, 0, StandaloneLaunchProtocol.VERSION);
        Path bundled = directory.resolve("bundled.jar");
        byte @Unmodifiable [] stable = core(directory, "stable", Startup.READY, 0, StandaloneLaunchProtocol.VERSION);
        byte @Unmodifiable [] failsToStart =
                core(directory, "startup-failed", Startup.EXIT, 1, StandaloneLaunchProtocol.VERSION);
        byte @Unmodifiable [] failsAfterReady =
                core(directory, "sync-failed", Startup.READY, 1, StandaloneLaunchProtocol.VERSION);
        byte @Unmodifiable [] legacy = core(directory, "legacy", Startup.EXIT, 0, "1");
        Path dependencies = directory.resolve("dependencies");
        Path cache = BF656UpdaterCoreCache.cacheDirectory(dependencies).resolve("remote-core.zip");
        Path game = Files.createDirectory(directory.resolve("game"));
        Path config = game.resolve("mc-update.properties");
        AtomicReference<byte @Unmodifiable []> envelope = new AtomicReference<>(signed(publisher, stable, true));
        AtomicReference<byte @Unmodifiable []> jar = new AtomicReference<>(stable);
        AtomicInteger agentRequests = new AtomicInteger();
        AtomicInteger keyRequests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v3/manifest", exchange -> respond(exchange, 200, envelope.get()));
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
            assertEquals(BF656InstanceUpdater.Result.ALLOWED, synchronize(game, dependencies, bundled));
            assertTrue(Files.isRegularFile(cache));
            Path trust = game.resolve(".mc-update/manifest-key-trust.properties");
            assertTrue(Files.readString(trust).contains("key-id=" + keyId));
            Files.writeString(config, serverConfig);
            assertEquals(BF656InstanceUpdater.Result.ALLOWED, synchronize(game, dependencies, bundled));
            assertEquals(1, agentRequests.get());

            envelope.set(signed(otherPublisher, failsToStart, true));
            assertEquals(BF656InstanceUpdater.Result.ALLOWED, synchronize(game, dependencies, bundled));
            envelope.set(signed(publisher, failsToStart, false));
            assertEquals(BF656InstanceUpdater.Result.ALLOWED, synchronize(game, dependencies, bundled));
            envelope.set(signed(publisher, failsToStart, true, "0".repeat(64)));
            assertEquals(BF656InstanceUpdater.Result.ALLOWED, synchronize(game, dependencies, bundled));
            assertEquals(1, agentRequests.get());
            assertEquals(0, keyRequests.get());

            envelope.set(signed(publisher, failsToStart, true));
            byte[] corrupt = failsToStart.clone();
            corrupt[0] ^= 1;
            jar.set(corrupt);
            assertEquals(BF656InstanceUpdater.Result.ALLOWED, synchronize(game, dependencies, bundled));
            assertEquals(2, agentRequests.get());
            jar.set(failsToStart);
            assertEquals(BF656InstanceUpdater.Result.ALLOWED, synchronize(game, dependencies, bundled));
            assertEquals(BF656InstanceUpdater.Result.ALLOWED, synchronize(game, dependencies, bundled));
            assertEquals(4, agentRequests.get());

            envelope.set(signed(publisher, legacy, true));
            jar.set(legacy);
            assertEquals(BF656InstanceUpdater.Result.ALLOWED, synchronize(game, dependencies, bundled));
            assertEquals(5, agentRequests.get());

            envelope.set(signed(publisher, failsAfterReady, true));
            jar.set(failsAfterReady);
            assertEquals(BF656InstanceUpdater.Result.FAILED, synchronize(game, dependencies, bundled));
            assertEquals(6, agentRequests.get());
            try (var entries = Files.list(cache.getParent())) {
                assertEquals(List.of(cache), entries.toList());
            }
        } finally {
            server.stop(0);
        }
        assertEquals(BF656InstanceUpdater.Result.FAILED, synchronize(game, dependencies, bundled));
        assertEquals("stable\n".repeat(2) + "bundled\n".repeat(4)
                        + "startup-failed\nbundled\n".repeat(2) + "bundled\nsync-failed\nsync-failed\n",
                Files.readString(game.resolve("starts.txt")));

        Path otherGame = Files.createDirectory(directory.resolve("other-instance"));
        Files.writeString(otherGame.resolve("mc-update.properties"), serverConfig);
        assertEquals(BF656InstanceUpdater.Result.ALLOWED, synchronize(otherGame, dependencies, bundled));
        assertEquals("bundled\n", Files.readString(otherGame.resolve("starts.txt")));

        // The other instance can still reuse its old signed core, even when it cannot read the shared archive.
        Files.writeString(otherGame.resolve("mc-update.properties"), serverConfig
                + "manifest-public-key=" + Base64.getEncoder().encodeToString(otherPublisher.getPublic().getEncoded())
                + "\nmanifest-key-id=" + keyId(otherPublisher) + "\n");
        Path legacyJar = cache.getParent().resolve(DigestUtils.digestToString("SHA-256", stable))
                .resolve("UpdateAgent_core.jar");
        Files.createDirectories(legacyJar.getParent());
        Files.write(legacyJar, stable);
        Path legacyManifest = Files.createDirectories(otherGame.resolve(".mc-update"))
                .resolve("bf656-last-ready-manifest.json");
        Files.write(legacyManifest, signed(otherPublisher, stable, true));
        assertEquals(BF656InstanceUpdater.Result.ALLOWED, synchronize(otherGame, dependencies, bundled));

        Files.writeString(cache, "corrupt shared archive");
        assertEquals(BF656InstanceUpdater.Result.ALLOWED, synchronize(otherGame, dependencies, bundled));
        assertEquals("bundled\nstable\nstable\n", Files.readString(otherGame.resolve("starts.txt")));
        assertEquals("corrupt shared archive", Files.readString(cache));
    }

    /// Uses the new core even when saving its cache fails, then replaces the cache on the next launch.
    @Test
    void retriesCacheReplacementWithoutBlockingTheNewCore(@TempDir Path directory) throws Exception {
        KeyPair publisher = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        core(directory, "bundled", Startup.READY, 0, StandaloneLaunchProtocol.VERSION);
        Path bundled = directory.resolve("bundled.jar");
        byte @Unmodifiable [] oldCore = core(directory, "old", Startup.READY, 0, StandaloneLaunchProtocol.VERSION);
        byte @Unmodifiable [] newCore = core(directory, "new", Startup.READY, 0, StandaloneLaunchProtocol.VERSION);
        Path game = Files.createDirectory(directory.resolve("game"));
        Path dependencies = directory.resolve("dependencies");
        Path cache = BF656UpdaterCoreCache.cacheDirectory(dependencies).resolve("remote-core.zip");
        AtomicReference<byte @Unmodifiable []> envelope = new AtomicReference<>(signed(publisher, oldCore, true));
        AtomicReference<byte @Unmodifiable []> artifact = new AtomicReference<>(oldCore);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v3/manifest", exchange -> respond(exchange, 200, envelope.get()));
        server.createContext("/api/agent", exchange -> respond(exchange, 200, artifact.get()));
        writeConfig(game, server, publisher);
        server.start();
        try {
            assertEquals(BF656InstanceUpdater.Result.ALLOWED, synchronize(game, dependencies, bundled));
            Path previous = Files.move(cache, directory.resolve("previous.zip"));
            Path blocker = Files.writeString(Files.createDirectory(cache).resolve("blocker"), "occupied");
            envelope.set(signed(publisher, newCore, true));
            artifact.set(newCore);

            assertEquals(BF656InstanceUpdater.Result.ALLOWED, synchronize(game, dependencies, bundled));
            assertTrue(Files.isRegularFile(blocker));
            assertEquals("old\nnew\n", Files.readString(game.resolve("syncs.txt")));

            Files.delete(blocker);
            Files.delete(cache);
            Files.move(previous, cache);
            assertEquals(BF656InstanceUpdater.Result.ALLOWED, synchronize(game, dependencies, bundled));
            try (var entries = Files.list(cache.getParent())) {
                assertEquals(List.of(cache), entries.toList());
            }
        } finally {
            server.stop(0);
        }
        assertEquals(BF656InstanceUpdater.Result.ALLOWED, synchronize(game, dependencies, bundled));
        assertEquals("old\nnew\nnew\nnew\n", Files.readString(game.resolve("syncs.txt")));
    }

    /// Replacing the shared remote cache leaves the previous child's private JAR available until it exits.
    @Test
    void replacesTheCacheWhileAnotherCoreIsRunning(@TempDir Path directory) throws Exception {
        KeyPair publisher = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        core(directory, "bundled", Startup.READY, 0, StandaloneLaunchProtocol.VERSION);
        Path bundled = directory.resolve("bundled.jar");
        byte @Unmodifiable [] oldCore = core(directory, "old", Startup.HOLD, 0, StandaloneLaunchProtocol.VERSION);
        byte @Unmodifiable [] newCore = core(directory, "new", Startup.READY, 0, StandaloneLaunchProtocol.VERSION);
        Path firstGame = Files.createDirectory(directory.resolve("first"));
        Path secondGame = Files.createDirectory(directory.resolve("second"));
        Path dependencies = directory.resolve("dependencies");
        Path cache = BF656UpdaterCoreCache.cacheDirectory(dependencies).resolve("remote-core.zip");
        Path running = firstGame.resolve("running.txt");
        Path release = firstGame.resolve("finish");
        AtomicReference<byte @Unmodifiable []> envelope = new AtomicReference<>(signed(publisher, oldCore, true));
        AtomicReference<byte @Unmodifiable []> artifact = new AtomicReference<>(oldCore);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v3/manifest", exchange -> respond(exchange, 200, envelope.get()));
        server.createContext("/api/agent", exchange -> respond(exchange, 200, artifact.get()));
        writeConfig(firstGame, server, publisher);
        writeConfig(secondGame, server, publisher);
        server.start();
        var executor = Executors.newSingleThreadExecutor();
        try {
            var first = executor.submit(() -> synchronize(firstGame, dependencies, bundled));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while ((!Files.exists(running) || !Files.isRegularFile(cache)) && !first.isDone()
                    && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertTrue(Files.exists(running));
            assertTrue(Files.isRegularFile(cache));
            envelope.set(signed(publisher, newCore, true));
            artifact.set(newCore);
            assertEquals(BF656InstanceUpdater.Result.ALLOWED, synchronize(secondGame, dependencies, bundled));
            assertEquals("new\n", Files.readString(secondGame.resolve("syncs.txt")));
            assertFalse(first.isDone());
            Files.writeString(release, "");
            assertEquals(BF656InstanceUpdater.Result.ALLOWED, first.get(20, TimeUnit.SECONDS));
            assertEquals("old\n", Files.readString(firstGame.resolve("syncs.txt")));
        } finally {
            if (!Files.exists(release)) {
                Files.writeString(release, "");
            }
            executor.shutdown();
            server.stop(0);
            if (!executor.awaitTermination(20, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        }
        assertEquals(BF656InstanceUpdater.Result.ALLOWED, synchronize(secondGame, dependencies, bundled));
        assertEquals("new\nnew\n", Files.readString(secondGame.resolve("syncs.txt")));
    }

    /// A chunked response must obey a byte limit even when the mirror omits Content-Length.
    @Test
    void rejectsOversizedMetadataAndTriesTheNextMirror() throws IOException {
        AtomicInteger oversized = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String root = "http://127.0.0.1:" + server.getAddress().getPort();
        String manifest = "/api/v3/manifest";
        String key = "/api/v3/manifest-public-key";
        byte @Unmodifiable [] ok = "{\n\"ok\":true\n}".getBytes(StandardCharsets.UTF_8);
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
        core(directory, "bundled", Startup.READY, 0, StandaloneLaunchProtocol.VERSION);
        Path bundled = directory.resolve("bundled.jar");
        byte @Unmodifiable [] stable = core(directory, "stable", Startup.READY, 0, StandaloneLaunchProtocol.VERSION);
        byte @Unmodifiable [] stalled = core(directory, "stalled", Startup.STALL, 1, StandaloneLaunchProtocol.VERSION);
        byte @Unmodifiable [] waiting = core(directory, "waiting", Startup.PROMPT, 0, StandaloneLaunchProtocol.VERSION);
        Path game = Files.createDirectory(directory.resolve("game"));
        Path dependencies = directory.resolve("dependencies");
        Path pidFile = game.resolve("stalled.pid");
        AtomicReference<byte @Unmodifiable []> envelope = new AtomicReference<>(signed(publisher, stable, true));
        AtomicReference<byte @Unmodifiable []> artifact = new AtomicReference<>(stable);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v3/manifest", exchange -> respond(exchange, 200, envelope.get()));
        server.createContext("/api/agent", exchange -> respond(exchange, 200, artifact.get()));
        Files.writeString(game.resolve("mc-update.properties"),
                "server=http://127.0.0.1:" + server.getAddress().getPort() + "\n"
                        + "manifest-public-key=" + Base64.getEncoder().encodeToString(publisher.getPublic().getEncoded()) + "\n"
                        + "manifest-key-id=" + keyId(publisher) + "\n");
        server.start();
        try {
            assertEquals(BF656InstanceUpdater.Result.ALLOWED, synchronize(game, dependencies, bundled));
            envelope.set(signed(publisher, stalled, true));
            artifact.set(stalled);
            var deadline = Duration.ofSeconds(3);
            var normal = new BF656InstanceUpdater.StartupControl(deadline, () -> false, () -> {});
            assertEquals(BF656InstanceUpdater.Result.ALLOWED,
                    synchronize(game, dependencies, bundled, normal));
            assertFalse(coreIsAlive(pidFile));
            assertEquals("stable\nstalled\nbundled\n", Files.readString(game.resolve("starts.txt")));

            Files.delete(pidFile);
            var cancelled = new BF656InstanceUpdater.StartupControl(deadline, () -> Files.exists(pidFile), () -> {});
            assertThrows(CancellationException.class,
                    () -> synchronize(game, dependencies, bundled, cancelled));
            assertFalse(coreIsAlive(pidFile));
            assertEquals("stable\nstalled\nbundled\nstalled\n", Files.readString(game.resolve("starts.txt")));

            envelope.set(signed(publisher, waiting, true));
            artifact.set(waiting);
            assertEquals(BF656InstanceUpdater.Result.ALLOWED,
                    synchronize(game, dependencies, bundled, normal));
            assertEquals("stable\nbundled\nwaiting\n", Files.readString(game.resolve("syncs.txt")));
        } finally {
            server.stop(0);
        }
    }

    /// Gives the client a body larger than its limit using repeated small chunks.
    private static void oversizedBody(HttpExchange exchange, int size, byte @Unmodifiable [] chunk) throws IOException {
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

    /// Runs the test launch with the default startup deadline and the test bundle.
    private static BF656InstanceUpdater.Result synchronize(Path game, Path dependencies, Path bundled)
            throws IOException, InterruptedException {
        return synchronize(game, dependencies, bundled,
                new BF656InstanceUpdater.StartupControl(Duration.ofSeconds(30), () -> false, () -> {}));
    }

    /// Runs the test core with the Java runtime that is executing this test.
    private static BF656InstanceUpdater.Result synchronize(Path game, Path dependencies, Path bundled,
                                                           BF656InstanceUpdater.StartupControl control)
            throws IOException, InterruptedException {
        return BF656InstanceUpdater.synchronize(game, dependencies, testJava(), control,
                DigestUtils.digestToString("SHA-256", bundled),
                target -> Files.copy(bundled, target, StandardCopyOption.REPLACE_EXISTING));
    }

    /// Resolves this test JVM's launcher for the same Java version on every platform.
    private static Path testJava() {
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        return Files.isRegularFile(java) ? java : java.resolveSibling("java.exe");
    }

    /// Configures a loopback update server and pins the fixture publisher for an instance.
    private static void writeConfig(Path game, HttpServer server, KeyPair publisher) throws IOException {
        Files.writeString(game.resolve("mc-update.properties"),
                "server=http://127.0.0.1:" + server.getAddress().getPort() + "\n"
                        + "manifest-public-key=" + Base64.getEncoder().encodeToString(publisher.getPublic().getEncoded()) + "\n"
                        + "manifest-key-id=" + keyId(publisher) + "\n");
    }

    /// Wraps the current fixture in the same envelope format as the publishing server.
    private static byte @Unmodifiable [] signed(KeyPair pair, byte @Unmodifiable [] jar, boolean fresh) throws Exception {
        return signed(pair, jar, fresh, null);
    }

    /// Can sign an inconsistent inner hash to verify that the original verifier checks it.
    private static byte @Unmodifiable [] signed(KeyPair pair, byte @Unmodifiable [] jar, boolean fresh,
                                                @Nullable String forcedHash) throws Exception {
        long issued = Instant.now().getEpochSecond() - (fresh ? 10 : 500);
        String manifest = "{\"agent\":{\"hash\":\"" + DigestUtils.digestToString("SHA-256", jar)
                + "\",\"path\":\"UpdateAgent.jar\",\"size\":" + jar.length + "}}";
        String manifestHash = forcedHash == null
                ? DigestUtils.digestToString("SHA-256", manifest.getBytes(StandardCharsets.UTF_8)) : forcedHash;
        byte @Unmodifiable [] payload = ("{\"format\":\"mc-update-manifest-v1\",\"issued_at\":" + issued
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

    /// Behavior of a test core during startup or synchronization.
    private enum Startup {
        READY, EXIT, STALL, PROMPT,
        /// Waits after START so another launch can replace the shared cache first.
        HOLD
    }

    /// Packages a tiny subprocess fixture with configurable startup and sync outcomes.
    private static byte @Unmodifiable [] core(Path directory, String label, Startup startup, int exit, String protocol)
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
    private static void respond(HttpExchange exchange, int status, byte @Unmodifiable [] bytes) throws IOException {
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
            if ("READY".equals(startup) || "PROMPT".equals(startup) || "HOLD".equals(startup)) {
                System.out.println(StandaloneLaunchProtocol.READY);
                BufferedReader commands = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
                if (!StandaloneLaunchProtocol.START.equals(commands.readLine())) {
                    System.exit(3);
                }
                if ("HOLD".equals(startup)) {
                    Files.writeString(Path.of("running.txt"), "");
                    Path finish = Path.of("finish");
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25);
                    while (!Files.exists(finish) && System.nanoTime() < deadline) {
                        Thread.sleep(10);
                    }
                    Path runningJar = Path.of(TestCore.class.getProtectionDomain().getCodeSource().getLocation().toURI());
                    try (JarFile jar = new JarFile(runningJar.toFile())) {
                        if (jar.getJarEntry("fixture.properties") == null || !Files.exists(finish)) {
                            System.exit(1);
                        }
                    }
                }
                Files.writeString(Path.of("syncs.txt"), properties.getProperty("label") + "\n",
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            }
            System.exit(Integer.parseInt(properties.getProperty("exit")));
        }
    }
}
