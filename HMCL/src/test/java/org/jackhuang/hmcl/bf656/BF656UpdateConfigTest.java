// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.bf656;

import org.jackhuang.hmcl.upgrade.UpdateChannel;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Unmodifiable;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/// Validates disabled defaults and the supported public and local update endpoints.
@NotNullByDefault
public final class BF656UpdateConfigTest {
    /// An intentionally empty source stays disabled even if optional pages are configured.
    @Test
    public void missingSourceDoesNotFallBackToOfficialHmcl() {
        var config = new BF656UpdateConfig("  ", "https://example.com/download", "", UpdateChannel.STABLE);
        assertFalse(config.isEnabled());
        assertEquals("", config.updateUrl());
        assertEquals("", config.changelogUrl());
        assertEquals(UpdateChannel.STABLE, config.channel());
    }

    /// Public HTTPS and explicit local HTTP addresses remain usable for release and test environments.
    @Test
    public void acceptsHttpsAndLoopbackHttp() {
        assertTrue(new BF656UpdateConfig(" https://example.com/update.json?release=bf656 ", "", "",
                UpdateChannel.STABLE).isEnabled());
        @Unmodifiable List<String> sources = List.of("http://localhost:8123/update.json",
                "http://127.0.0.1:8123/update.json", "http://[::1]:8123/update.json");
        for (String source : sources) {
            var config = new BF656UpdateConfig(source, "", "", UpdateChannel.DEVELOPMENT);
            assertEquals(source, config.updateUrl());
        }
    }

    /// Invalid or insecure remote URLs must not turn into network requests or browser links.
    @Test
    public void rejectsInvalidUrlsForEveryConfiguredPage() {
        @Unmodifiable List<String> urls = List.of("http://example.com/update.json", "/update.json",
                "file:///tmp/update.json", "https://user:password@example.com/update.json",
                "https://example.com/update.json#fragment");
        for (String url : urls) {
            assertThrows(IllegalArgumentException.class,
                    () -> new BF656UpdateConfig(url, "", "", UpdateChannel.STABLE), url);
            assertThrows(IllegalArgumentException.class,
                    () -> new BF656UpdateConfig("", url, "", UpdateChannel.STABLE), url);
            assertThrows(IllegalArgumentException.class,
                    () -> new BF656UpdateConfig("", "", url, UpdateChannel.STABLE), url);
        }
    }
}
