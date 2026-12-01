// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.bf656;

import javafx.stage.Stage;
import org.jackhuang.hmcl.ui.FXUtils;
import org.jackhuang.hmcl.util.platform.OperatingSystem;
import org.jackhuang.hmcl.util.platform.SystemInfo;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Unmodifiable;

import java.util.List;

/// Centralizes custom launcher icons while preserving the original HMCL image resources.
@NotNullByDefault
public final class BF656Icons {
    /// Small application icon also used by the custom about-page entry.
    public static final String ICON = "/assets/img/bf656-icon.png";

    /// Title-bar image; JavaFX resolves the adjacent `@2x` resource on high-DPI displays.
    public static final String TITLE_ICON = "/assets/img/bf656-icon-title.png";

    /// Compile-time resource path usable by the AWT taskbar before JavaFX is initialized.
    public static final String MAC_ICON = "/assets/img/bf656-icon-mac.png";

    /// Prevents construction of this icon utility.
    private BF656Icons() {
    }

    /// Returns immutable window icon paths appropriate for the requested platform.
    public static @Unmodifiable List<String> windowResources(OperatingSystem platform) {
        if (platform == OperatingSystem.MACOS) {
            return List.of(MAC_ICON);
        }
        return List.of(ICON, "/assets/img/bf656-icon@2x.png",
                "/assets/img/bf656-icon@4x.png", "/assets/img/bf656-icon@8x.png");
    }

    /// Adds custom application icons at multiple resolutions to a launcher window.
    public static void setWindowIcons(Stage stage) {
        for (String resource : windowResources(SystemInfo.CURRENT_OS)) {
            stage.getIcons().add(FXUtils.newBuiltinImage(resource));
        }
    }
}
