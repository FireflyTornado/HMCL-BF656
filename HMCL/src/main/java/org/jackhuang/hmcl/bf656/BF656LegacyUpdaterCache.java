// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.bf656;

import org.jetbrains.annotations.NotNullByDefault;

import java.io.IOException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Removes the files left by the BF656 0.4.2 updater core cache.
@NotNullByDefault
final class BF656LegacyUpdaterCache {
    /// Static operations on the legacy cache.
    private BF656LegacyUpdaterCache() {
    }

    /// Deletes old shared core JARs and their staging files at launcher startup.
    static void cleanSharedCache(Path dependencies) {
        if (!Files.isDirectory(dependencies.resolve("universal/instance-updater"), LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try {
            Path root = dependencies.toRealPath().resolve("universal/instance-updater");
            if (!root.equals(root.toRealPath())) {
                return;
            }
            try (DirectoryStream<Path> entries = Files.newDirectoryStream(root)) {
                for (Path entry : entries) {
                    if (entry.getFileName().toString().matches("[0-9a-f]{64}")) {
                        cleanHashDirectory(entry);
                    }
                }
            }
            deleteEmptyDirectory(root);
        } catch (IOException | DirectoryIteratorException e) {
            LOG.warning("Could not clean the legacy BF656 updater cache", e);
        }
    }

    /// Removes the old readiness record and its temporary files from a launch's game directory.
    static void cleanGameState(Path gameDirectory) {
        if (!Files.isDirectory(gameDirectory.resolve(".mc-update"), LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try {
            Path state = gameDirectory.toRealPath().resolve(".mc-update");
            if (!state.equals(state.toRealPath())) {
                return;
            }
            try (DirectoryStream<Path> temporaryManifests = Files.newDirectoryStream(state, path ->
                    path.getFileName().toString().matches("updater-[0-9]+\\.tmp"))) {
                deleteCacheFile(state.resolve("bf656-last-ready-manifest.json"));
                for (Path temporary : temporaryManifests) {
                    deleteCacheFile(temporary);
                }
            }
        } catch (IOException | DirectoryIteratorException e) {
            LOG.warning("Could not remove the legacy BF656 updater manifests", e);
        }
    }

    /// Removes generated core files while preserving other contents in a hash directory.
    private static void cleanHashDirectory(Path directory) {
        try {
            if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS) || !directory.equals(directory.toRealPath())) {
                return;
            }
            try (DirectoryStream<Path> files = Files.newDirectoryStream(directory)) {
                for (Path file : files) {
                    String name = file.getFileName().toString();
                    if (name.equals("UpdateAgent_core.jar") || name.matches("(core|updater)-[0-9]+\\.jar")) {
                        deleteCacheFile(file);
                    }
                }
            }
            deleteEmptyDirectory(directory);
        } catch (IOException | DirectoryIteratorException e) {
            LOG.warning("Could not clean a legacy BF656 updater cache entry", e);
        }
    }

    /// Removes an empty cache directory while retaining any files outside the old cache layout.
    private static void deleteEmptyDirectory(Path directory) throws IOException {
        try {
            Files.deleteIfExists(directory);
        } catch (DirectoryNotEmptyException ignored) {
            // Leave anything outside the recognized legacy file names in place.
        }
    }

    /// Deletes a generated regular file, leaving a locked file for the next cleanup.
    private static void deleteCacheFile(Path file) {
        if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            try {
                Files.deleteIfExists(file);
            } catch (IOException e) {
                LOG.warning("Could not remove legacy BF656 updater cache file " + file, e);
            }
        }
    }
}
