// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.game;

import org.jackhuang.hmcl.setting.GameSettings;
import org.jackhuang.hmcl.util.versioning.VersionNumber;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

/// Limits the instance preference to optional modded Java version advice after validation has run.
@NotNullByDefault
public final class JavaCompatibilityWarnings {
    /// Utility class.
    private JavaCompatibilityWarnings() {
    }

    /// Only version recommendations may be hidden; mandatory and known-broken combinations remain visible.
    public static boolean canIgnore(JavaVersionConstraint constraint, @Nullable String forgeVersion) {
        boolean brokenForgeJava16 = constraint == JavaVersionConstraint.MODDED_JAVA_16
                && forgeVersion != null && VersionNumber.compare(forgeVersion, "37.0.60") < 0;
        return !constraint.isMandatory() && !brokenForgeJava16 && switch (constraint) {
            case MODDED_JAVA_7, MODDED_JAVA_8, MODDED_JAVA_16, MODDED_JAVA_17, MODDED_JAVA_21 -> true;
            default -> false;
        };
    }

    /// Returns whether an evaluated advice item is hidden for this instance only.
    public static boolean shouldIgnore(GameSettings.@Nullable Instance instance, JavaVersionConstraint constraint,
                                       @Nullable String forgeVersion) {
        return instance != null && Boolean.TRUE.equals(instance.ignoreJavaCompatibilityWarningsProperty().getValue())
                && canIgnore(constraint, forgeVersion);
    }

    /// Records an affirmative remembered continuation without enabling the JVM-check bypass.
    public static void remember(GameSettings.@Nullable Instance instance, boolean requested) {
        if (requested && instance != null && instance.isSavable()) {
            instance.ignoreJavaCompatibilityWarningsProperty().setValue(true);
        }
    }
}
