// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.remote;

import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/// Publishing uses the real Markdown parser to discover image/document dependencies and generate exact file hashes.
@NotNullByDefault
final class ContentPublisherTest {
    /// Isolated authoring and public output directories.
    @TempDir
    Path root;

    /// Reference-style images are indexed automatically and only referenced public payloads are exported.
    @Test
    void publishesMarkdownDependencies() throws Exception {
        Path source = root.resolve("author/.launcher/server");
        Files.createDirectories(source.resolve("announcements/assets"));
        Files.writeString(source.resolve(ContentFixtures.BODY), "# News\n![banner][pic]\n\n[pic]: assets/banner.png");
        Files.writeString(source.resolve(ContentFixtures.IMAGE), "image-bytes");
        Files.writeString(source.resolve("private-unused.txt"), "must not be published");
        var json = ContentFixtures.markdown("main", "unused", new byte[0]);
        json.getAsJsonObject("agreement").addProperty("introduction", "请先阅读下方协议。\n阅读完成后勾选确认。");
        json.remove("files");
        Files.writeString(source.resolve("content.json"), json.toString());
        Path output = root.resolve("public/instances/main");
        ContentPublisher.publish(source, output);
        var manifest = RemoteContent.parse(Files.readString(output.resolve("manifest.json")), "main");
        assertEquals(2, manifest.files().size());
        assertEquals("请先阅读下方协议。\n阅读完成后勾选确认。", manifest.agreement().introduction());
        assertTrue(manifest.announcements().get(0).resources().contains(ContentFixtures.IMAGE));
        assertEquals(RemoteContent.hash("image-bytes"), manifest.files().get(ContentFixtures.IMAGE).sha256());
        assertTrue(Files.isRegularFile(output.resolve(ContentFixtures.IMAGE)));
        assertFalse(Files.exists(output.resolve("content.json")));
        assertFalse(Files.exists(output.resolve("private-unused.txt")));
    }

    /// Missing local files stop publishing before an incomplete new manifest becomes visible.
    @Test
    void rejectsMissingImagesBeforeReplacingManifest() throws Exception {
        Path source = root.resolve("author/.launcher/server");
        Files.createDirectories(source.resolve("announcements"));
        Files.writeString(source.resolve(ContentFixtures.BODY), "![missing](assets/not-there.png)");
        var json = ContentFixtures.markdown("main", "unused", new byte[0]);
        json.remove("files");
        Files.writeString(source.resolve("content.json"), json.toString());
        Path output = root.resolve("public");
        Files.createDirectories(output);
        Files.writeString(output.resolve("manifest.json"), "old-valid-marker");
        assertThrows(IOException.class, () -> ContentPublisher.publish(source, output));
        assertEquals("old-valid-marker", Files.readString(output.resolve("manifest.json")));
    }
}
