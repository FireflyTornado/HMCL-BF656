// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.bf656;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zack88604.autoupdater.config.AgentConfig;
import org.jackhuang.hmcl.util.DigestUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Instant;
import java.util.Base64;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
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
        byte[] stable = core(directory, "stable", true, 0, true);
        byte[] failsToStart = core(directory, "startup-failed", false, 1, true);
        byte[] failsAfterReady = core(directory, "sync-failed", true, 1, true);
        byte[] legacy = core(directory, "legacy", false, 0, false);
        Path dependencies = directory.resolve("dependencies");
        Path config = directory.resolve("mc-update.properties");
        Path game = directory.resolve("game");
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
            assertEquals(BF656InstanceUpdater.Result.ALLOWED, synchronize(config, game, dependencies));
            Path trust = game.resolve(".mc-update/manifest-key-trust.properties");
            assertTrue(Files.readString(trust).contains("key-id=" + keyId));
            Files.writeString(config, serverConfig);
            assertEquals(BF656InstanceUpdater.Result.ALLOWED, synchronize(config, game, dependencies));
            assertEquals(1, agentRequests.get());

            envelope.set(signed(otherPublisher, failsToStart, true));
            assertEquals(BF656InstanceUpdater.Result.ALLOWED, synchronize(config, game, dependencies));
            envelope.set(signed(publisher, failsToStart, false));
            assertEquals(BF656InstanceUpdater.Result.ALLOWED, synchronize(config, game, dependencies));
            envelope.set(signed(publisher, failsToStart, true, "0".repeat(64)));
            assertEquals(BF656InstanceUpdater.Result.ALLOWED, synchronize(config, game, dependencies));
            assertEquals(1, agentRequests.get());
            assertEquals(0, keyRequests.get());

            envelope.set(signed(publisher, failsToStart, true));
            byte[] corrupt = failsToStart.clone();
            corrupt[0] ^= 1;
            jar.set(corrupt);
            assertEquals(BF656InstanceUpdater.Result.ALLOWED, synchronize(config, game, dependencies));
            assertEquals(2, agentRequests.get());
            jar.set(failsToStart);
            assertEquals(BF656InstanceUpdater.Result.ALLOWED, synchronize(config, game, dependencies));
            assertEquals(BF656InstanceUpdater.Result.ALLOWED, synchronize(config, game, dependencies));
            assertEquals(3, agentRequests.get());

            envelope.set(signed(publisher, legacy, true));
            jar.set(legacy);
            assertEquals(BF656InstanceUpdater.Result.ALLOWED, synchronize(config, game, dependencies));
            assertEquals(4, agentRequests.get());

            envelope.set(signed(publisher, failsAfterReady, true));
            jar.set(failsAfterReady);
            assertEquals(BF656InstanceUpdater.Result.FAILED, synchronize(config, game, dependencies));
            assertEquals(5, agentRequests.get());
        } finally {
            server.stop(0);
        }
        assertEquals(BF656InstanceUpdater.Result.FAILED, synchronize(config, game, dependencies));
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

    /// Runs the test core with the Java runtime that is executing this test.
    private static BF656InstanceUpdater.Result synchronize(Path config, Path game, Path dependencies)
            throws IOException, InterruptedException {
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        if (!Files.isRegularFile(java)) {
            java = java.resolveSibling("java.exe");
        }
        return BF656InstanceUpdater.synchronize(config, game, dependencies, java);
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

    /// Packages a tiny subprocess fixture with configurable startup and sync outcomes.
    private static byte[] core(Path directory, String label, boolean ready, int exit, boolean managed)
            throws IOException {
        Path path = directory.resolve(label + ".jar");
        Manifest manifest = new Manifest();
        Attributes attributes = manifest.getMainAttributes();
        attributes.put(Attributes.Name.MANIFEST_VERSION, "1.0");
        attributes.put(Attributes.Name.MAIN_CLASS, TestCore.class.getName());
        if (managed) {
            attributes.putValue("BF656-Updater-Protocol", "1");
        }
        String classEntry = TestCore.class.getName().replace('.', '/') + ".class";
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(path), manifest)) {
            output.putNextEntry(new JarEntry(classEntry));
            try (@Nullable InputStream bytecode = TestCore.class.getResourceAsStream('/' + classEntry)) {
                assertNotNull(bytecode);
                bytecode.transferTo(output);
            }
            output.putNextEntry(new JarEntry("fixture.properties"));
            output.write(("label=" + label + "\nready=" + ready + "\nexit=" + exit + "\n")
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
        public static void main(String[] args) throws IOException {
            Properties properties = new Properties();
            try (@Nullable InputStream input = TestCore.class.getResourceAsStream("/fixture.properties")) {
                if (input == null) {
                    throw new IOException("Missing fixture properties");
                }
                properties.load(input);
            }
            Files.writeString(Path.of("starts.txt"), properties.getProperty("label") + "\n",
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            if (Boolean.parseBoolean(properties.getProperty("ready"))) {
                System.out.println("BF656_UPDATER_READY");
            }
            System.exit(Integer.parseInt(properties.getProperty("exit")));
        }
    }
}
