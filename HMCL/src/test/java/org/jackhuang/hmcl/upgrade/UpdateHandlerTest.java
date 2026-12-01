// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.upgrade;

import org.jackhuang.hmcl.bf656.BF656Metadata;
import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/// Ensures update installation uses BF656 filenames while retaining fixed names and legacy compatibility.
@NotNullByDefault
public final class UpdateHandlerTest {
    /// Display-name artifacts retain their path and extension while advancing to the target version.
    @Test
    public void renamesVersionedDisplayNameLauncher() {
        for (String extension : List.of("exe", "jar", "sh")) {
            Path current = Path.of("launcher folder", BF656Metadata.FULL_NAME + " 0.3.12." + extension);
            assertEquals(Optional.of(current.resolveSibling(BF656Metadata.FULL_NAME + " 0.3.13." + extension)),
                    UpdateHandler.tryRename(current, "0.3.13"));
        }
        assertTrue(UpdateHandler.tryRename(Path.of(BF656Metadata.FULL_NAME + " 0.3.12.exe"), "0.3.12").isEmpty());
        assertTrue(UpdateHandler.tryRename(Path.of(BF656Metadata.FULL_NAME + ".exe"), "0.3.12").isEmpty());
    }

    /// A versioned BF656 EXE is renamed to the BF656 target release.
    @Test
    public void renamesVersionedBf656Launcher() {
        Path current = Path.of(BF656Metadata.NAME + "-0.3.11.exe");
        assertEquals(Optional.of(Path.of(BF656Metadata.NAME + "-0.3.12.exe")),
                UpdateHandler.tryRename(current, "0.3.12"));
    }

    /// Fixed launcher names and already-current names remain stable.
    @Test
    public void preservesFixedAndAlreadyCurrentFilenames() {
        assertTrue(UpdateHandler.tryRename(Path.of(BF656Metadata.NAME + ".exe"), "0.3.12").isEmpty());
        assertTrue(UpdateHandler.tryRename(Path.of("我的启动器.exe"), "0.3.12").isEmpty());
        assertTrue(UpdateHandler.tryRename(Path.of(BF656Metadata.NAME + "-0.3.12.jar"), "0.3.12").isEmpty());
    }

    /// Existing HMCL versioned filenames continue to work when carrying a BF656 distribution.
    @Test
    public void retainsLegacyHmclFilenameSupport() {
        assertEquals(Optional.of(Path.of("hmcl-0.3.12.jar")),
                UpdateHandler.tryRename(Path.of("hmcl-0.3.11.jar"), "0.3.12"));
    }
}
