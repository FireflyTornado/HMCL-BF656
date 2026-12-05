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

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.CopyOption;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Locale;
import java.util.function.BooleanSupplier;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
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

    /// Previous complete archive retained while a non-atomic replacement is in progress.
    private final Path recoveryArchive;

    /// Performs the provider's move operation and allows filesystem failures to be exercised in tests.
    private final ArchiveMove archiveMove;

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

    /// Moves a complete staging file to the active archive using the requested filesystem options.
    @FunctionalInterface
    @NotNullByDefault
    interface ArchiveMove {
        /// Replaces the destination through the selected filesystem provider.
        void move(Path source, Path target, CopyOption... options) throws IOException;
    }

    /// Resolves the launcher-owned archive and game updater trust configuration.
    BF656UpdaterCoreCache(Path directory, Path gameDirectory, AgentConfig config) {
        this(directory, gameDirectory, config, Files::move);
    }

    /// Allows tests to simulate providers that cannot atomically replace an archive.
    BF656UpdaterCoreCache(Path directory, Path gameDirectory, AgentConfig config, ArchiveMove archiveMove) {
        this.remoteArchive = directory.resolve("remote.zip");
        this.recoveryArchive = directory.resolve("remote.previous.zip");
        this.archiveMove = archiveMove;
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
            @Nullable Candidate cached = stageCached(remoteArchive, release, workingJar);
            if (cached != null && cached.envelopeToSave() == null) {
                discardRecoveryArchive();
            } else if (cached == null) {
                cached = stageCached(recoveryArchive, release, workingJar);
            }
            if (cached != null) {
                return cached;
            }
            if (!release.hash().equals(bundledHash)) {
                client.downloadWithFallback(artifact.getPath(), workingJar.toFile(), release.size(), release.hash());
                verifyProtocol(workingJar);
            }
            return new Candidate(release.hash(), release.envelope());
        } catch (IOException e) {
            LOG.warning("Could not obtain a verified BF656 updater release", e);
            return null;
        }
    }

    /// Revalidates the previous remote release from this run directory's launcher cache.
    @Nullable Candidate stageFallback(String bundledHash, @Nullable Candidate attempted, Path workingJar,
                                      BooleanSupplier cancelled) {
        @Nullable Candidate cached = stageFallback(remoteArchive, bundledHash, attempted, workingJar, cancelled);
        if (cached != null) {
            discardRecoveryArchive();
            return cached;
        }
        return stageFallback(recoveryArchive, bundledHash, attempted, workingJar, cancelled);
    }

    /// Stages one verified archive and schedules restoration when the working core comes from the backup.
    private @Nullable Candidate stageFallback(Path source, String bundledHash, @Nullable Candidate attempted,
                                              Path workingJar, BooleanSupplier cancelled) {
        if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        try (ZipFile archive = new ZipFile(source.toFile())) {
            @Nullable Release release = readRelease(archive, trustedVerifier(null, cancelled));
            if (release != null && canRetry(release, bundledHash, attempted)
                    && stageArchiveJar(archive, release, workingJar)) {
                return new Candidate(release.hash(), source.equals(recoveryArchive) ? release.envelope() : null);
            }
        } catch (IOException e) {
            LOG.warning("Could not reuse the cached BF656 updater", e);
        }
        return null;
    }

    /// Skips cores already tried during this launch or supplied by the bundled fallback.
    private static boolean canRetry(Release release, String bundledHash, @Nullable Candidate attempted) {
        return !release.hash().equals(bundledHash) && (attempted == null || !release.hash().equals(attempted.hash()));
    }

    /// Reads a cached release and verifies its envelope against the current game updater trust.
    private static @Nullable Release readRelease(ZipFile archive, ManifestSignatureVerifier verifier) throws IOException {
        @Nullable ZipEntry manifest = archive.getEntry(MANIFEST_ENTRY);
        if (manifest == null || manifest.getSize() > ServerClient.MAX_MANIFEST_BYTES) {
            return null;
        }
        String envelope;
        try (InputStream input = archive.getInputStream(manifest)) {
            envelope = readEnvelope(input);
        }
        try {
            @Nullable AgentArtifact artifact = verifiedArtifact(verifier, envelope);
            return artifact == null ? null : releaseOf(artifact, envelope);
        } catch (IOException e) {
            LOG.warning("Could not verify a cached BF656 updater manifest", e);
            return null;
        }
    }

    /// Reads a cached envelope without allowing oversized metadata.
    private static String readEnvelope(InputStream input) throws IOException {
        byte @Unmodifiable [] bytes = input.readNBytes(ServerClient.MAX_MANIFEST_BYTES + 1);
        if (bytes.length > ServerClient.MAX_MANIFEST_BYTES) {
            throw new IOException("Cached BF656 updater manifest exceeds its allowed size");
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }

    /// Publishes the successful core and its signed envelope as a recoverable pair.
    void remember(Candidate candidate, Path workingJar) {
        @Nullable String envelope = candidate.envelopeToSave();
        if (envelope == null) {
            return;
        }
        try {
            if (!candidate.hash().equals(DigestUtils.digestToString("SHA-256", workingJar))) {
                throw new IOException("The BF656 updater JAR changed after verification");
            }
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
                publish(temporary);
            } finally {
                Files.deleteIfExists(temporary);
            }
        } catch (IOException e) {
            LOG.warning("Could not replace the cached BF656 updater; a later launch can retry", e);
        }
    }

    /// Prefers atomic replacement and retains a previous archive when ordinary replacement is required.
    private void publish(Path temporary) throws IOException {
        try {
            archiveMove.move(temporary, remoteArchive, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException | FileAlreadyExistsException e) {
            preservePreviousArchive();
            String expected = DigestUtils.digestToString("SHA-256", temporary);
            archiveMove.move(temporary, remoteArchive, StandardCopyOption.REPLACE_EXISTING);
            if (!expected.equals(DigestUtils.digestToString("SHA-256", remoteArchive))) {
                throw new IOException("Incomplete replacement of the BF656 updater archive");
            }
        }
        discardRecoveryArchive();
    }

    /// Completes a backup before changing the active archive, keeping an existing usable backup if needed.
    private void preservePreviousArchive() throws IOException {
        if (Files.notExists(remoteArchive, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        if (!Files.isRegularFile(remoteArchive, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("The active BF656 updater archive is not a regular file");
        }
        if (!Files.notExists(recoveryArchive, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isRegularFile(recoveryArchive, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("The BF656 updater recovery archive is not a regular file");
            }
            ManifestSignatureVerifier verifier = trustedVerifier(null, () -> false);
            Path scratch = Files.createTempFile(remoteArchive.getParent(), "remote-", ".tmp");
            try {
                if (!isUsableArchive(remoteArchive, verifier, scratch)
                        && isUsableArchive(recoveryArchive, verifier, scratch)) {
                    return;
                }
            } finally {
                Files.deleteIfExists(scratch);
            }
        }
        // The active archive remains readable during the copy, even if the copy is interrupted.
        Files.copy(remoteArchive, recoveryArchive, StandardCopyOption.REPLACE_EXISTING);
        if (Files.mismatch(remoteArchive, recoveryArchive) != -1) {
            throw new IOException("Incomplete backup of the BF656 updater archive");
        }
    }

    /// Removes a backup once a complete active archive has been published or verified.
    private void discardRecoveryArchive() {
        if (Files.isRegularFile(recoveryArchive, LinkOption.NOFOLLOW_LINKS)) {
            try {
                Files.deleteIfExists(recoveryArchive);
            } catch (IOException e) {
                LOG.warning("Could not remove the previous BF656 updater archive", e);
            }
        }
    }

    /// A broken archive cannot replace a backup with a trusted manifest and a verified executable.
    private static boolean isUsableArchive(Path source, ManifestSignatureVerifier verifier, Path scratch)
            throws IOException {
        try (ZipFile archive = new ZipFile(source.toFile())) {
            @Nullable Release release = readRelease(archive, verifier);
            return release != null && stageArchiveJar(archive, release, scratch);
        } catch (EOFException | ZipException e) {
            return false;
        }
    }

    /// Reuses the cached bytes when they match the current server's verified release.
    private @Nullable Candidate stageCached(Path source, Release release, Path workingJar) {
        if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        try (ZipFile archive = new ZipFile(source.toFile())) {
            if (!stageArchiveJar(archive, release, workingJar)) {
                return null;
            }
            @Nullable ZipEntry manifest = archive.getEntry(MANIFEST_ENTRY);
            if (source.equals(remoteArchive) && manifest != null && manifest.getSize() <= ServerClient.MAX_MANIFEST_BYTES) {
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
        return Files.size(path) == release.size()
                && release.hash().equals(DigestUtils.digestToString("SHA-256", path))
                && supportsProtocol(path);
    }

    /// Prevents older standalone cores from being run as candidates and then retried after doing work.
    private static void verifyProtocol(Path path) throws IOException {
        if (!supportsProtocol(path)) {
            throw new IOException("BF656 updater core does not support the managed startup protocol");
        }
    }

    /// Checks the launch protocol for a downloaded or recovered core before it can be executed.
    private static boolean supportsProtocol(Path path) throws IOException {
        try (JarFile jar = new JarFile(path.toFile(), false)) {
            @Nullable Manifest manifest = jar.getManifest();
            return manifest != null && StandaloneLaunchProtocol.VERSION.equals(
                    manifest.getMainAttributes().getValue(StandaloneLaunchProtocol.MANIFEST_ATTRIBUTE));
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
