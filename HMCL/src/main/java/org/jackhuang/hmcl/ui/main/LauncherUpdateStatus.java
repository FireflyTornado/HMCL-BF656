// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui.main;

import org.jackhuang.hmcl.upgrade.RemoteVersion;
import org.jackhuang.hmcl.upgrade.SelfVerificationException;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

/// Immutable player-facing view data, independent of JavaFX controls and raw exception text.
///
/// @param state phase shown to the player
/// @param targetVersion release version, present only when an update is available
@NotNullByDefault
record LauncherUpdateStatus(State state, @Nullable String targetVersion) {
    /// Resolves asynchronous state; an active check or failure takes precedence over a stale response.
    static LauncherUpdateStatus resolve(boolean enabled, boolean checking, @Nullable RemoteVersion latest,
                                        @Nullable Throwable failure, boolean outdated) {
        if (!enabled)
            return new LauncherUpdateStatus(State.DISABLED, null);
        if (checking)
            return new LauncherUpdateStatus(State.CHECKING, null);
        if (failure != null)
            return new LauncherUpdateStatus(failure instanceof SelfVerificationException ? State.UNVERIFIED : State.FAILED, null);
        if (latest == null)
            return new LauncherUpdateStatus(State.UNCHECKED, null);
        return outdated ? new LauncherUpdateStatus(State.AVAILABLE, latest.version()) : new LauncherUpdateStatus(State.CURRENT, null);
    }

    /// Player-visible phases of a launcher update check.
    @NotNullByDefault
    enum State {
        /// No update service is configured for this distribution.
        DISABLED,
        /// No successful response has been received yet.
        UNCHECKED,
        /// A new request is running.
        CHECKING,
        /// The configured release is already installed.
        CURRENT,
        /// An eligible release is available.
        AVAILABLE,
        /// A request failed and may be retried.
        FAILED,
        /// This installation cannot safely apply an online update.
        UNVERIFIED
    }
}
