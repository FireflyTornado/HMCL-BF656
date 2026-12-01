// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.bf656;

import org.jackhuang.hmcl.Metadata;
import org.jetbrains.annotations.NotNullByDefault;

/// Formats launcher identity consistently for crash reports, exported logs, and the crash window.
@NotNullByDefault
public final class BF656Diagnostics {
    /// Reserved archive entry containing the current launcher's identity in UTF-8.
    public static final String FILE_NAME = "launcher-info.txt";

    /// Prevents construction of this formatting utility.
    private BF656Diagnostics() {
    }

    /// Describes the custom project for reports that already contain an upstream version field.
    public static String projectInfo() {
        return "Launcher: " + BF656Metadata.FULL_NAME + "\n"
                + "BF656 Version: " + BF656Metadata.VERSION + "\n";
    }

    /// Describes both the custom release and its underlying HMCL version using locale-independent field names.
    public static String describe() {
        return projectInfo() + "HMCL Version: " + Metadata.VERSION + "\n";
    }

    /// Separates launcher identity from the original body of a plain-text log export.
    public static String logHeader() {
        return "---- Launcher Information ----\n" + describe() + "\n";
    }

    /// Places each version on its own line so the crash window need not reserve one long horizontal field.
    public static String versionSummary() {
        return "BF656 " + BF656Metadata.VERSION + "\nHMCL " + Metadata.VERSION;
    }
}
