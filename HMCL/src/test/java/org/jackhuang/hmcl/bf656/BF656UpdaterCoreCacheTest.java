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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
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
        byte[] stable = core(directory, "stable", Startup.READY, 0, StandaloneLaunchProtocol.VERSION);
        byte[] failsToStart = core(directory, "startup-failed", Startup.EXIT, 1, StandaloneLaunchProtocol.VERSION);
        byte[] failsAfterReady = core(directory, "sync-failed", Startup.READY, 1, StandaloneLaunchProtocol.VERSION);
        byte[] legacy = core(directory, "legacy", Startup.EXIT, 0, "1");
        Path dependencies = directory.resolve("dependencies");
        Path game = Files.createDirectory(directory.resolve("game"));
        Path config = game.resolve("mc-update.properties");
        AtomicReference<byte[]> envelope = new AtomicReference<>(signed(publisher, stable, true));
        AtomicReference<byte[]> jar = new AtomicReference<>(stable);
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
            assertEquals(BF656InstanceUpdater.Result.ALLOWED, synchronize(game, dependencies));
            Path trust = game.resolve(".mc-update/manifest-key-trust.properties");
            assertTrue(Files.readString(trust).contains("key-id=" + keyId));
            Files.writeString(config, serverConfig);
            assertEquals(BF656InstanceUpdater.Result.ALLOWED, synchronize(game, dependencies));
            assertEquals(1, agentRequests.get());

            envelope.set(signed(otherPublisher, failsToStart, true));
            assertEquals(BF656InstanceUpdater.Result.ALLOWED, synchronize(game, dependencies));
            envelope.set(signed(publisher, failsToStart, false));
            assertEquals(BF656InstanceUpdater.Result.ALLOWED, synchronize(game, dependencies));
            envelope.set(signed(publisher, failsToStart, true, "0".repeat(64)));
            assertEquals(BF656InstanceUpdater.Result.ALLOWED, synchronize(game, dependencies));
            assertEquals(1, agentRequests.get());
            assertEquals(0, keyRequests.get());

            envelope.set(signed(publisher, failsToStart, true));
            byte[] corrupt = failsToStart.clone();
            corrupt[0] ^= 1;
            jar.set(corrupt);
            assertEquals(BF656InstanceUpdater.Result.ALLOWED, synchronize(game, dependencies));
            assertEquals(2, agentRequests.get());
            jar.set(failsToStart);
            assertEquals(BF656InstanceUpdater.Result.ALLOWED, synchronize(game, dependencies));
            assertEquals(BF656InstanceUpdater.Result.ALLOWED, synchronize(game, dependencies));
            assertEquals(3, agentRequests.get());

            envelope.set(signed(publisher, legacy, true));
            jar.set(legacy);
            assertEquals(BF656InstanceUpdater.Result.ALLOWED, synchronize(game, dependencies));
            assertEquals(4, agentRequests.get());

            envelope.set(signed(publisher, failsAfterReady, true));
            jar.set(failsAfterReady);
            assertEquals(BF656InstanceUpdater.Result.FAILED, synchronize(game, dependencies));
            assertEquals(5, agentRequests.get());
        } finally {
            server.stop(0);
        }
        assertEquals(BF656InstanceUpdater.Result.FAILED, synchronize(game, dependencies));
        assertEquals("stable\n".repeat(6) + "startup-failed\nstable\nstartup-failed\nstable\n"
                        + "stable\nsync-failed\nsync-failed\n",
                Files.readString(game.resolve("starts.txt")));

        Path otherConfig = Files.createDirectory(directory.resolve("other-instance")).resolve("mc-update.properties");
        Files.writeString(otherConfig, serverConfig);
        BF656UpdaterCoreCache otherInstance = new BF656UpdaterCoreCache(dependencies, otherConfig, game,
                AgentConfig.loadStandalone(otherConfig, game));
        assertNull(otherInstance.lastReady(""));
        Files.write(config.resolveSibling(".mc-update/bf656-last-ready-manifest.json"),
                signed(publisher, failsAfterReady, false));
        BF656UpdaterCoreCache instance = new BF656UpdaterCoreCache(dependencies, config, game,
                AgentConfig.loadStandalone(config, game));
        assertNull(instance.lastReady(""));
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
        byte[] stable = core(directory, "stable", Startup.READY, 0, StandaloneLaunchProtocol.VERSION);
        byte[] stalled = core(directory, "stalled", Startup.STALL, 1, StandaloneLaunchProtocol.VERSION);
        byte[] waiting = core(directory, "waiting", Startup.PROMPT, 0, StandaloneLaunchProtocol.VERSION);
        Path game = Files.createDirectory(directory.resolve("game"));
        Path dependencies = directory.resolve("dependencies");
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
            assertEquals(BF656InstanceUpdater.Result.ALLOWED, synchronize(game, dependencies));
            envelope.set(signed(publisher, stalled, true));
            artifact.set(stalled);
            var deadline = Duration.ofSeconds(3);
            var normal = new BF656InstanceUpdater.StartupControl(deadline, () -> false, () -> {});
            assertEquals(BF656InstanceUpdater.Result.ALLOWED,
                    BF656InstanceUpdater.synchronize(game, dependencies, testJava(), normal));
            assertFalse(coreIsAlive(pidFile));
            assertEquals("stable\nstalled\nstable\n", Files.readString(game.resolve("starts.txt")));

            Files.delete(pidFile);
            var cancelled = new BF656InstanceUpdater.StartupControl(deadline, () -> Files.exists(pidFile), () -> {});
            assertThrows(CancellationException.class,
                    () -> BF656InstanceUpdater.synchronize(game, dependencies, testJava(), cancelled));
            assertFalse(coreIsAlive(pidFile));
            assertEquals("stable\nstalled\nstable\nstalled\n", Files.readString(game.resolve("starts.txt")));

            envelope.set(signed(publisher, waiting, true));
            artifact.set(waiting);
            assertEquals(BF656InstanceUpdater.Result.ALLOWED,
                    BF656InstanceUpdater.synchronize(game, dependencies, testJava(), normal));
            assertEquals("stable\nstable\nwaiting\n", Files.readString(game.resolve("syncs.txt")));
        } finally {
            server.stop(0);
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
    private static BF656InstanceUpdater.Result synchronize(Path game, Path dependencies)
            throws IOException, InterruptedException {
        return BF656InstanceUpdater.synchronize(game, dependencies, testJava());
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

    /// Behavior of a test core before it is allowed to synchronize.
    private enum Startup {
        READY, EXIT, STALL, PROMPT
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
            if ("READY".equals(startup) || "PROMPT".equals(startup)) {
                System.out.println(StandaloneLaunchProtocol.READY);
                BufferedReader commands = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
                if (!StandaloneLaunchProtocol.START.equals(commands.readLine())) {
                    System.exit(3);
                }
                Files.writeString(Path.of("syncs.txt"), properties.getProperty("label") + "\n",
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            }
            System.exit(Integer.parseInt(properties.getProperty("exit")));
        }
    }
}
