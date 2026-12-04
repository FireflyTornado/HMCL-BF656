// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.bf656;

import com.zack88604.autoupdater.application.StandaloneLaunchProtocol;
import com.zack88604.autoupdater.config.AgentConfig;
import com.zack88604.autoupdater.domain.AgentArtifact;
import com.zack88604.autoupdater.infrastructure.http.ServerClient;
import com.zack88604.autoupdater.infrastructure.json.ManifestParser;
import com.zack88604.autoupdater.infrastructure.security.ManifestKeyTrustBootstrap;
import com.zack88604.autoupdater.infrastructure.security.ManifestSignatureVerifier;
import org.jackhuang.hmcl.util.DigestUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.Locale;
import java.util.jar.JarFile;
import java.util.jar.Manifest;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Stages verified updater cores by hash and remembers the last ready release for each instance.
@NotNullByDefault
final class BF656UpdaterCoreCache {
    /// Upper bound for the executable served by the original updater's download route.
    private static final int MAX_CORE_BYTES = 64 * 1024 * 1024;

    /// File name shared by bundled and downloaded core JARs.
    private static final String CORE_FILENAME = "UpdateAgent_core.jar";

    /// Cache directory shared by instances. Each JAR is verified against the instance's signed manifest.
    private final Path directory;

    /// Last ready signed manifest, stored beside the instance's updater configuration.
    private final Path readyManifest;

    /// Directory used by the original updater for resource trust and the standalone process lock.
    private final Path gameDirectory;

    /// Game updater configuration used to resolve the same Ed25519 trust as the standalone process.
    private final AgentConfig config;

    /// An authenticated core identity and the original v3 envelope.
    /// @param hash lowercase SHA-256 of the published JAR
    /// @param size exact size of the published JAR, in bytes
    /// @param envelope original signed v3 manifest
    @NotNullByDefault
    record Release(String hash, long size, String envelope) {
    }

    /// Keeps executable bytes in the common cache and the fallback decision with the instance.
    BF656UpdaterCoreCache(Path dependencies, Path configuration, Path gameDirectory, AgentConfig config) {
        this.directory = cacheDirectory(dependencies);
        this.readyManifest = configuration.toAbsolutePath().resolveSibling(".mc-update")
                .resolve("bf656-last-ready-manifest.json");
        this.gameDirectory = gameDirectory;
        this.config = config;
    }

    /// Uses the bundled updater's trust, manifest and transfer logic to stage the published core.
    @Nullable Release published(List<String> servers, String bundledHash, Runnable checkpoint, BooleanSupplier cancelled)
            throws IOException {
        ServerClient client = new ServerClient(servers, new PreflightListener(checkpoint), config.getDownloadSettings());
        String envelope;
        try {
            envelope = client.getWithFallback("/api/v3/manifest");
        } catch (IOException e) {
            LOG.warning("Could not obtain the BF656 updater manifest", e);
            return null;
        }

        // A refused first-use key or a conflicting configured key must not reopen the prompt in another process.
        checkpoint.run();
        ManifestSignatureVerifier verifier = trustedVerifier(client, cancelled);
        checkpoint.run();
        try {
            @Nullable AgentArtifact artifact = verifiedArtifact(verifier, envelope);
            if (artifact == null) {
                return null;
            }
            Release release = releaseOf(artifact, envelope);
            if (!release.hash().equals(bundledHash)) {
                stage(client, artifact, release);
            }
            return release;
        } catch (IOException e) {
            LOG.warning("Could not obtain a verified BF656 updater release", e);
            return null;
        }
    }

    /// Revalidates the last ready core with the original updater's offline trust and manifest rules.
    @Nullable Release lastReady(String bundledHash) {
        if (!Files.isRegularFile(readyManifest)) {
            return null;
        }
        try {
            String envelope;
            try (InputStream input = Files.newInputStream(readyManifest)) {
                byte[] bytes = input.readNBytes(ServerClient.MAX_MANIFEST_BYTES + 1);
                if (bytes.length > ServerClient.MAX_MANIFEST_BYTES) {
                    throw new IOException("Cached BF656 updater manifest exceeds its allowed size");
                }
                envelope = new String(bytes, StandardCharsets.UTF_8);
            }
            @Nullable AgentArtifact artifact = verifiedArtifact(trustedVerifier(null, () -> false), envelope);
            if (artifact == null) {
                return null;
            }
            Release release = releaseOf(artifact, envelope);
            if (!release.hash().equals(bundledHash)) {
                Path jar = path(release.hash());
                if (!matches(jar, release)) {
                    throw new IOException("Cached BF656 updater core does not match the signed manifest");
                }
                verifyProtocol(jar);
            }
            return release;
        } catch (IOException e) {
            LOG.warning("Could not reuse the last ready BF656 updater", e);
            return null;
        }
    }

    /// Promotes a candidate after its process announces readiness.
    void markReady(Release release) {
        try {
            Path parent = readyManifest.getParent();
            Files.createDirectories(parent);
            Path temporary = Files.createTempFile(parent, "updater-", ".tmp");
            try {
                Files.writeString(temporary, release.envelope());
                replace(temporary, readyManifest);
            } finally {
                Files.deleteIfExists(temporary);
            }
        } catch (IOException e) {
            LOG.warning("Could not save the last ready BF656 updater", e);
        }
    }

    /// Returns the cache path for an already validated hash.
    Path path(String hash) {
        return directory.resolve(hash).resolve(CORE_FILENAME);
    }

    /// Locates the same layout when the launcher only needs its bundled core.
    static Path corePath(Path dependencies, String hash) {
        return cacheDirectory(dependencies).resolve(hash).resolve(CORE_FILENAME);
    }

    /// Locates the cache relative to HMCL's dependencies directory.
    private static Path cacheDirectory(Path dependencies) {
        return dependencies.toAbsolutePath().resolve("universal/instance-updater");
    }

    /// Serializes trust changes with the standalone updater that can write the same trust record.
    private ManifestSignatureVerifier trustedVerifier(@Nullable ServerClient client, BooleanSupplier cancelled)
            throws IOException {
        Path stateDirectory = Files.createDirectories(gameDirectory.resolve(".mc-update"));
        try (FileChannel channel = FileChannel.open(stateDirectory.resolve("standalone.lock"),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             @Nullable FileLock lock = channel.tryLock()) {
            if (lock == null) {
                throw new IOException("An update is already running for " + gameDirectory);
            }
            if (client == null) {
                return ManifestKeyTrustBootstrap.resolveOffline(gameDirectory.toFile(),
                        config.getManifestPublicKey(), config.getManifestKeyId(), false);
            }
            return ManifestKeyTrustBootstrap.resolve(gameDirectory.toFile(), client,
                    config.getManifestPublicKey(), config.getManifestKeyId(), false, cancelled);
        }
    }

    /// Accepts core metadata only after the shared verifier authenticated the signed manifest.
    private static @Nullable AgentArtifact verifiedArtifact(ManifestSignatureVerifier verifier, String envelope)
            throws IOException {
        return ManifestParser.parse(verifier.verifyEnvelope(envelope)).getAgentArtifact();
    }

    /// Restricts the authenticated identity to a valid cache directory name and allowable JAR size.
    private static Release releaseOf(AgentArtifact artifact, String envelope) throws IOException {
        String hash = artifact.getSha256().toLowerCase(Locale.ROOT);
        long size = artifact.getSize();
        if (!hash.matches("[0-9a-f]{64}") || size <= 0 || size > MAX_CORE_BYTES) {
            throw new IOException("Invalid BF656 updater core identity");
        }
        return new Release(hash, size, envelope);
    }

    /// Reuses the hash-addressed JAR or stages it with the same size and digest checks as the old updater.
    private void stage(ServerClient client, AgentArtifact artifact, Release release) throws IOException {
        Path target = path(release.hash());
        if (!matches(target, release)) {
            Path parent = target.getParent();
            Files.createDirectories(parent);
            Path temporary = Files.createTempFile(parent, "core-", ".jar");
            try {
                client.downloadWithFallback(artifact.getPath(), temporary.toFile(), release.size(), release.hash());
                try {
                    replace(temporary, target);
                } catch (IOException e) {
                    // Another instance may already have installed and opened this verified JAR.
                    if (!matches(target, release)) {
                        throw e;
                    }
                }
            } finally {
                Files.deleteIfExists(temporary);
            }
        }
        verifyProtocol(target);
    }

    /// Recognizes a cached copy using both the signed size and the signed digest.
    private static boolean matches(Path path, Release release) throws IOException {
        return Files.isRegularFile(path) && Files.size(path) == release.size()
                && release.hash().equals(DigestUtils.digestToString("SHA-256", path));
    }

    /// Prevents older standalone cores from being run as candidates and then retried after doing work.
    private static void verifyProtocol(Path path) throws IOException {
        try (JarFile jar = new JarFile(path.toFile(), false)) {
            @Nullable Manifest manifest = jar.getManifest();
            if (manifest == null || !StandaloneLaunchProtocol.VERSION.equals(
                    manifest.getMainAttributes().getValue(StandaloneLaunchProtocol.MANIFEST_ATTRIBUTE))) {
                throw new IOException("BF656 updater core does not support the managed startup protocol");
            }
        }
    }

    /// Publishes a complete file in the same directory as its temporary copy.
    private static void replace(Path temporary, Path target) throws IOException {
        try {
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /// Routes the original transfer diagnostics to the launcher's log during preflight.
    @NotNullByDefault
    private static final class PreflightListener implements ServerClient.Listener {
        /// Stops release preparation when its launch is cancelled.
        private final Runnable checkCancellation;

        /// Uses this launch's cancellation check for network reads and downloads.
        private PreflightListener(Runnable checkCancellation) {
            this.checkCancellation = checkCancellation;
        }

        /// Observes cancellation at a transfer checkpoint.
        @Override
        public void checkpoint() {
            checkCancellation.run();
        }

        /// Logs connection, mirror and transfer events.
        @Override
        public void onLog(String message) {
            LOG.info("[BF656 updater preflight] " + message);
        }

        /// The transfer logger reports the active mirror.
        @Override
        public void onServerChanged(List<String> serverUrls, String currentServer) {
        }

        /// The preflight runs before the standalone progress window opens.
        @Override
        public void onDownloadProgress(long totalBytes, long downloadedBytes) {
        }
    }
}
