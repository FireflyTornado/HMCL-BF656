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
import org.jetbrains.annotations.Unmodifiable;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Locale;
import java.util.function.BooleanSupplier;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Stages verified cores and keeps one signed remote release per game run directory.
@NotNullByDefault
final class BF656UpdaterCoreCache {
    /// Upper bound for the executable served by the original updater's download route.
    private static final int MAX_CORE_BYTES = 64 * 1024 * 1024;

    /// File name shared by bundled and downloaded core JARs.
    private static final String CORE_FILENAME = "UpdateAgent_core.jar";

    /// Signed v3 envelope stored alongside its JAR in the remote archive.
    private static final String MANIFEST_ENTRY = "manifest.json";

    /// Archive containing the last successfully synchronized remote JAR and its signed envelope.
    private final Path remoteArchive;

    /// The old cache root, used to reuse downloads from launchers that ran directly from hash directories.
    private final Path legacyDirectory;

    /// Directory used by the original updater for resource trust and the standalone process lock.
    private final Path gameDirectory;

    /// Game updater configuration used to resolve the same Ed25519 trust as the standalone process.
    private final AgentConfig config;

    /// An authenticated core identity and the original v3 envelope.
    /// @param hash lowercase SHA-256 of the published JAR
    /// @param size exact size of the published JAR, in bytes
    /// @param envelope original signed v3 manifest
    @NotNullByDefault
    private record Release(String hash, long size, String envelope) {
    }

    /// A verified core and the envelope to save after successful synchronization, when needed.
    /// @param hash digest used to identify the selected core in diagnostics
    /// @param envelopeToSave fresh signed envelope, or null when this cached release needs no write
    @NotNullByDefault
    record Candidate(String hash, @Nullable String envelopeToSave) {
    }

    /// Resolves the launcher-owned archive, legacy downloads and game updater trust configuration.
    BF656UpdaterCoreCache(Path directory, Path legacyDependencies, Path gameDirectory, AgentConfig config) {
        this.legacyDirectory = legacyDependencies.toAbsolutePath().resolve("universal/instance-updater");
        this.remoteArchive = directory.resolve("remote.zip");
        this.gameDirectory = gameDirectory;
        this.config = config;
    }

    /// Stages the core advertised in the current signed manifest.
    @Nullable Candidate stagePublished(List<String> servers, String bundledHash, Path workingJar, Runnable checkpoint,
                                    BooleanSupplier cancelled) throws IOException {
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
            @Nullable Candidate cached = stageCached(release, workingJar);
            if (cached != null) {
                return cached;
            }
            if (!release.hash().equals(bundledHash) && !stageLegacy(release, workingJar)) {
                client.downloadWithFallback(artifact.getPath(), workingJar.toFile(), release.size(), release.hash());
                verifyProtocol(workingJar);
            }
            return new Candidate(release.hash(), release.envelope());
        } catch (IOException e) {
            LOG.warning("Could not obtain a verified BF656 updater release", e);
            return null;
        }
    }

    /// Revalidates the previous remote release, or an old installation's cache before its first migration.
    @Nullable Candidate stageFallback(String bundledHash, @Nullable Candidate attempted, Path workingJar,
                                      BooleanSupplier cancelled) {
        if (Files.isRegularFile(remoteArchive)) {
            try (ZipFile archive = new ZipFile(remoteArchive.toFile())) {
                @Nullable ZipEntry manifest = archive.getEntry(MANIFEST_ENTRY);
                if (manifest != null) {
                    try (InputStream input = archive.getInputStream(manifest)) {
                        @Nullable Release release = readRelease(input, cancelled);
                        if (release != null && canRetry(release, bundledHash, attempted)
                                && stageArchiveJar(archive, release, workingJar)) {
                            return new Candidate(release.hash(), null);
                        }
                    }
                }
            } catch (IOException e) {
                LOG.warning("Could not reuse the cached BF656 updater", e);
            }
            return null;
        }

        Path legacyManifest = gameDirectory.resolve(".mc-update/bf656-last-ready-manifest.json");
        if (!Files.isRegularFile(legacyManifest)) {
            return null;
        }
        try (InputStream input = Files.newInputStream(legacyManifest)) {
            @Nullable Release release = readRelease(input, cancelled);
            if (release != null && canRetry(release, bundledHash, attempted) && stageLegacy(release, workingJar)) {
                return new Candidate(release.hash(), release.envelope());
            }
        } catch (IOException e) {
            LOG.warning("Could not reuse the legacy BF656 updater", e);
        }
        return null;
    }

    /// Skips cores already tried during this launch or supplied by the bundled fallback.
    private static boolean canRetry(Release release, String bundledHash, @Nullable Candidate attempted) {
        return !release.hash().equals(bundledHash) && (attempted == null || !release.hash().equals(attempted.hash()));
    }

    /// Reads an offline manifest within the same bound as manifests received over HTTP.
    private @Nullable Release readRelease(InputStream input, BooleanSupplier cancelled) throws IOException {
        String envelope = readEnvelope(input);
        @Nullable AgentArtifact artifact = verifiedArtifact(trustedVerifier(null, cancelled), envelope);
        return artifact == null ? null : releaseOf(artifact, envelope);
    }

    /// Reads a cached envelope without allowing oversized metadata.
    private static String readEnvelope(InputStream input) throws IOException {
        byte @Unmodifiable [] bytes = input.readNBytes(ServerClient.MAX_MANIFEST_BYTES + 1);
        if (bytes.length > ServerClient.MAX_MANIFEST_BYTES) {
            throw new IOException("Cached BF656 updater manifest exceeds its allowed size");
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }

    /// Atomically publishes the successful core and its signed envelope together.
    void remember(Candidate candidate, Path workingJar) {
        @Nullable String envelope = candidate.envelopeToSave();
        if (envelope == null) {
            return;
        }
        try {
            Path temporary = Files.createTempFile(remoteArchive.getParent(), "remote-", ".tmp");
            try {
                try (ZipOutputStream archive = new ZipOutputStream(Files.newOutputStream(temporary))) {
                    // JAR entries are already compressed.
                    archive.setLevel(0);
                    archive.putNextEntry(new ZipEntry(MANIFEST_ENTRY));
                    archive.write(envelope.getBytes(StandardCharsets.UTF_8));
                    archive.closeEntry();
                    archive.putNextEntry(new ZipEntry(CORE_FILENAME));
                    Files.copy(workingJar, archive);
                }
                // An unavailable atomic replacement leaves the existing cache intact.
                Files.move(temporary, remoteArchive, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temporary);
            }
        } catch (IOException e) {
            LOG.warning("Could not replace the cached BF656 updater; a later launch can retry", e);
        }
    }

    /// Reuses the cached bytes when they match the current server's verified release.
    private @Nullable Candidate stageCached(Release release, Path workingJar) {
        if (!Files.isRegularFile(remoteArchive)) {
            return null;
        }
        try (ZipFile archive = new ZipFile(remoteArchive.toFile())) {
            if (!stageArchiveJar(archive, release, workingJar)) {
                return null;
            }
            @Nullable ZipEntry manifest = archive.getEntry(MANIFEST_ENTRY);
            if (manifest != null && manifest.getSize() <= ServerClient.MAX_MANIFEST_BYTES) {
                try (InputStream input = archive.getInputStream(manifest)) {
                    if (release.envelope().equals(readEnvelope(input))) {
                        return new Candidate(release.hash(), null);
                    }
                }
            }
            return new Candidate(release.hash(), release.envelope());
        } catch (IOException e) {
            LOG.warning("Could not read the cached BF656 updater", e);
            return null;
        }
    }

    /// Takes a bounded private copy before authenticating the cached executable bytes.
    private static boolean stageArchiveJar(ZipFile archive, Release release, Path workingJar) throws IOException {
        @Nullable ZipEntry jar = archive.getEntry(CORE_FILENAME);
        if (jar == null || jar.getSize() != release.size()) {
            return false;
        }
        try (InputStream input = archive.getInputStream(jar); OutputStream output = Files.newOutputStream(workingJar)) {
            byte[] buffer = new byte[8192];
            long remaining = release.size();
            while (remaining > 0) {
                int read = input.readNBytes(buffer, 0, (int) Math.min(buffer.length, remaining));
                if (read == 0) {
                    return false;
                }
                output.write(buffer, 0, read);
                remaining -= read;
            }
            if (input.read() != -1) {
                return false;
            }
        }
        return verifyStaged(workingJar, release);
    }

    /// Reuses an older download without changing files still usable by an earlier launcher.
    private boolean stageLegacy(Release release, Path workingJar) {
        Path jar = legacyDirectory.resolve(release.hash()).resolve(CORE_FILENAME);
        try {
            if (Files.isRegularFile(jar) && Files.size(jar) == release.size()) {
                Files.copy(jar, workingJar, StandardCopyOption.REPLACE_EXISTING);
                return verifyStaged(workingJar, release);
            }
        } catch (IOException e) {
            LOG.warning("Could not reuse a legacy BF656 updater download", e);
        }
        return false;
    }

    /// Groups launcher-owned files by the canonical game run directory, including paths shared by several instances.
    static Path directoryFor(Path launcherHome, Path realGameDirectory) {
        String key = DigestUtils.digestToString("SHA-256", realGameDirectory.toString().getBytes(StandardCharsets.UTF_8));
        return launcherHome.toAbsolutePath().resolve("cache/instance-updater").resolve(key);
    }

    /// Acquires an updater lock or reports an update already running in this JVM or another process.
    static FileLock acquireLock(FileChannel channel, Path gameDirectory) throws IOException {
        try {
            @Nullable FileLock lock = channel.tryLock();
            if (lock != null) {
                return lock;
            }
        } catch (OverlappingFileLockException e) {
            throw new IOException("An update is already running for " + gameDirectory, e);
        }
        throw new IOException("An update is already running for " + gameDirectory);
    }

    /// Serializes trust changes with the standalone updater that can write the same trust record.
    private ManifestSignatureVerifier trustedVerifier(@Nullable ServerClient client, BooleanSupplier cancelled)
            throws IOException {
        Path stateDirectory = Files.createDirectories(gameDirectory.resolve(".mc-update"));
        try (FileChannel channel = FileChannel.open(stateDirectory.resolve("standalone.lock"),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             FileLock lock = acquireLock(channel, gameDirectory)) {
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

    /// Recognizes a private copy using the signed size, digest and required startup protocol.
    private static boolean verifyStaged(Path path, Release release) throws IOException {
        if (Files.size(path) != release.size()
                || !release.hash().equals(DigestUtils.digestToString("SHA-256", path))) {
            return false;
        }
        verifyProtocol(path);
        return true;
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
