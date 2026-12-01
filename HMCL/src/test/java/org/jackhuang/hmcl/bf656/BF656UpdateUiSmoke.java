// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.bf656;

import org.jackhuang.hmcl.ui.main.LauncherUpdateUiSmoke;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Unmodifiable;

/// Retains the existing smoke command while verifying the current player-facing update interface.
@NotNullByDefault
public final class BF656UpdateUiSmoke {
    /// Prevents construction of this compatibility entry point.
    private BF656UpdateUiSmoke() {
    }

    /// Runs the isolated JavaFX state, preference, and confirmation verification.
    public static void main(String @Unmodifiable [] args) {
        LauncherUpdateUiSmoke.main(args);
    }
}
