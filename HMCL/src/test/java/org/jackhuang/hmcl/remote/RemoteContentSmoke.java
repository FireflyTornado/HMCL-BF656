// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.remote;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpServer;
import javafx.application.Platform;
import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.scene.control.ButtonBase;
import javafx.scene.control.CheckBox;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.image.ImageView;
import javafx.scene.image.WritableImage;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import javafx.scene.shape.Rectangle;
import javafx.scene.text.Text;
import javafx.event.ActionEvent;
import org.jackhuang.hmcl.Launcher;
import org.jackhuang.hmcl.game.GameInstanceID;
import org.jackhuang.hmcl.game.HMCLGameInstance;
import org.jackhuang.hmcl.game.HMCLGameRepository;
import org.jackhuang.hmcl.setting.GameDirectoryManager;
import org.jackhuang.hmcl.setting.LauncherSettings;
import org.jackhuang.hmcl.setting.SettingsManager;
import org.jackhuang.hmcl.setting.StyleSheets;
import org.jackhuang.hmcl.ui.Controllers;
import org.jackhuang.hmcl.ui.DialogUtils;
import org.jackhuang.hmcl.ui.construct.AdvancedListItem;
import org.jackhuang.hmcl.ui.decorator.Decorator;
import org.jackhuang.hmcl.util.i18n.I18n;
import org.jackhuang.hmcl.util.i18n.SupportedLocale;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

/// Isolated offscreen desktop verification using real instance selection and a real loopback content server.
@NotNullByDefault
public final class RemoteContentSmoke {
    /// Editable remote introduction displayed before the protocol body in the scene fixtures.
    private static final String INTRODUCTION = "游玩本服务器前，请仔细阅读下方的用户协议。";
    /// Raw ISO offset timestamp shown by the first announcement.
    private static final String ANNOUNCEMENT_DATE = "2026-12-02T00:00:00+08:00";
    /// Prevents construction of this standalone verifier.
    private RemoteContentSmoke() { }

    /// Exits deterministically even if a JavaFX assertion fails after toolkit startup.
    public static void main(String @Unmodifiable [] args) {
        try {
            run(Path.of(args[0]).toAbsolutePath());
            System.exit(0);
        } catch (Throwable e) {
            e.printStackTrace();
            System.exit(1);
        }
    }

    /// Exercises selection notices, Markdown images, per-instance consent, cancellation and expiry cleanup.
    private static void run(Path output) throws Exception {
        Path state = output.resolve("run-" + System.nanoTime());
        Files.createDirectories(state);
        System.setProperty("hmcl.home", state.resolve("user").toString());
        System.setProperty("hmcl.dir", state.resolve("local").toString());
        SettingsManager.init();
        var locale = SupportedLocale.getLocaleByName("zh-Hans");
        SettingsManager.settings().languageProperty().set(locale);
        I18n.setLocale(locale);
        SettingsManager.settings().animationDisabledProperty().set(true);
        Platform.startup(() -> Platform.setImplicitExit(false));
        var runtime = Launcher.class.getDeclaredMethod("initializeSettingsRuntime");
        runtime.setAccessible(true);
        onFx(() -> { runtime.invoke(null); return true; });
        byte[] image = image();
        String markdown = "# Markdown 图文公告\n\n欢迎 **正式服玩家**，支持 *斜体* 与 ~~删除线~~。\n\n"
                + "![下载并缓存的示例图片](assets/banner.png)\n\n"
                + "## 活动安排\n\n| 时间 | 活动 |\n| --- | --- |\n| 20:00 | 开始活动 |\n\n"
                + "> 通知与公告在选中实例时加载。\n\n1. 更新客户端\n2. 进入服务器\n\n```text\n这是代码块\n```";
        JsonObject a = catalog("a", markdown, image);
        JsonObject b = catalog("b", markdown.replace("正式服玩家", "测试服玩家"), image);
        AtomicInteger aChecks = new AtomicInteger();
        AtomicInteger bChecks = new AtomicInteger();
        var manifestGate = new CompletableFuture<Boolean>();
        var imageGate = new CompletableFuture<Boolean>();
        HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        http.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            byte[] bytes;
            if (path.endsWith("manifest.json")) {
                boolean first = path.contains("/a/");
                if (first)
                    manifestGate.join();
                (first ? aChecks : bChecks).incrementAndGet();
                bytes = (first ? a : b).toString().getBytes(StandardCharsets.UTF_8);
            } else if (path.endsWith("news.md")) {
                bytes = (path.contains("/a/") ? markdown : markdown.replace("正式服玩家", "测试服玩家")).getBytes(StandardCharsets.UTF_8);
            } else {
                if (path.contains("/a/"))
                    imageGate.join();
                bytes = image;
            }
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        http.start();
        String base = "http://127.0.0.1:" + http.getAddress().getPort() + "/";
        HMCLGameRepository repo = onFx(GameDirectoryManager::getSelectedRepository);
        String suffix = Long.toString(System.nanoTime());
        GameInstanceID aId = new GameInstanceID("Content-A-" + suffix);
        GameInstanceID bId = new GameInstanceID("Content-B-" + suffix);
        createInstance(repo, aId, base, "a");
        createInstance(repo, bId, base, "b");
        repo.refresh();
        HMCLGameInstance gameA = onFx(() -> repo.getInstance(aId));
        HMCLGameInstance gameB = onFx(() -> repo.getInstance(bId));
        var initial = RemoteContent.parse(a.toString(), "a");
        new ContentStore(RemoteContentController.root(gameA), base + "instances/a/")
                .remember("announcements", initial.key(initial.announcements().get(0)));
        Decorator decorator = onFx(() -> new Decorator(Controllers.getRootPage(), stage -> { }));
        var field = Controllers.class.getDeclaredField("decorator");
        field.setAccessible(true);
        field.set(null, decorator);
        Scene scene = onFx(() -> {
            Scene value = new Scene(decorator.getRoot(), 1000, 650);
            StyleSheets.init(value);
            repo.setSelectedInstance(null);
            RemoteContentController.initialize();
            require(value.getRoot().lookup("#bf656-announcement-loading") == null,
                    "The homepage must stay clear until a content-enabled instance is selected");
            repo.setSelectedInstance(gameA);
            value.getRoot().applyCss();
            value.getRoot().layout();
            return value;
        });
        onFx(() -> {
            verifyLoadingCard(scene, output);
            return true;
        });
        manifestGate.complete(true);
        await(() -> currentRevision() == 1);
        onFx(() -> {
            require(decorator.getRoot().lookup("#bf656-announcement-loading") != null,
                    "The placeholder must remain while announcement files are missing");
            return true;
        });
        imageGate.complete(true);
        await(() -> hasButton(decorator.getRoot(), "我已知晓"));
        await(() -> decorator.getRoot().lookup("#bf656-announcement-feed") != null);
        onFx(() -> { snapshot(scene, output.resolve("instance-debug.png")); return true; });
        await(() -> imageReady(decorator.getRoot()));
        onFx(() -> {
            require(decorator.getRoot().lookup("#bf656-instance-agreement") == null, "Selecting must not present a protocol");
            snapshot(scene, output.resolve("instance-notice.png"));
            findButton(decorator.getRoot(), "我已知晓").fire();
            require(decorator.getRoot().lookup("#bf656-announcement-loading") == null,
                    "A ready announcement feed must replace the placeholder");
            verifyAnnouncements(scene, output);
            verifyAnnouncementStates(scene, catalog("a", "# Replacement awaiting a download", image));
            return true;
        });
        AtomicInteger launchedA = new AtomicInteger();
        AtomicInteger launchedB = new AtomicInteger();
        double imageProtocolHeight = onFx(() -> {
            RemoteContentController.beforeLaunch(gameA, launchedA::incrementAndGet);
            require(launchedA.get() == 0, "First launch must await consent");
            require(findButton(decorator.getRoot(), "同意").isDisabled(), "Agreement must start unchecked");
            findButton(decorator.getRoot(), "同意").fire();
            require(launchedA.get() == 0, "Unchecked consent must not authorize launch");
            snapshot(scene, output.resolve("instance-agreement.png"));
            SettingsManager.settings().getThemeAppearanceOverrides().add(LauncherSettings.THEME_APPEARANCE_BRIGHTNESS_MODE);
            SettingsManager.settings().themeBrightnessModeProperty().set("dark");
            snapshot(scene, output.resolve("instance-agreement-dark.png"));
            SettingsManager.settings().themeBrightnessModeProperty().set("light");
            verifyAgreementSizes(scene, output, a);
            return showImageProtocol(scene, gameA, base, a);
        });
        await(() -> imageReady(agreementPane(scene), "协议动态尺寸图片"));
        onFx(() -> {
            snapshot(scene, output.resolve("agreement-image-loaded.png"));
            require(agreementPane(scene).getHeight() > imageProtocolHeight + 20,
                    "Decoded protocol images must increase natural dialog height");
            verifyAgreementBounds(scene);
            updateAgreement(scene, a);
            findButton(decorator.getRoot(), "不同意").fire();
            require(launchedA.get() == 0, "Refusal must cancel without launching");
            RemoteContentController.beforeLaunch(gameA, launchedA::incrementAndGet);
            consent(decorator.getRoot()).setSelected(true);
            JsonObject updatedIntroduction = a.deepCopy();
            updatedIntroduction.getAsJsonObject("agreement").addProperty("introduction", "请阅读协议全文，再确认是否同意。");
            updateAgreement(scene, updatedIntroduction);
            require(consent(decorator.getRoot()).isSelected(), "Introduction-only edits must preserve the current acknowledgement");
            // Re-render the same revision while checked, as file-download progress does in production.
            refreshAgreement();
            require(consent(decorator.getRoot()).isSelected(), "Progress must preserve acknowledgement of the same protocol");
            findButton(decorator.getRoot(), "同意").fire();
            return true;
        });
        await(() -> launchedA.get() == 1);
        onFx(() -> {
            RemoteContentController.beforeLaunch(gameA, launchedA::incrementAndGet);
            require(launchedA.get() == 2, "Accepted protocol must continue immediately");
            snapshot(scene, output.resolve("instance-markdown.png"));
            a.getAsJsonObject("agreement").addProperty("revision", 2);
            RemoteContentController.showInformation(gameA);
            findButton(decorator.getRoot(), "刷新当前实例").fire();
            DialogUtils.close(java.util.Objects.requireNonNull(decorator.getRoot().lookup("#bf656-instance-information")));
            return true;
        });
        await(() -> currentRevision() == 2);
        onFx(() -> {
            require(decorator.getRoot().lookup("#bf656-instance-agreement") == null, "A protocol update must wait for the next game launch");
            RemoteContentController.beforeLaunch(gameA, launchedA::incrementAndGet);
            require(hasButton(decorator.getRoot(), "同意"), "Updated protocol must require fresh consent");
            require(!consent(decorator.getRoot()).isSelected(), "Updated protocol must reset acknowledgement");
            snapshot(scene, output.resolve("instance-updated-agreement.png"));
            for (var entry : b.getAsJsonArray("announcements"))
                entry.getAsJsonObject().addProperty("expiresAt", Instant.now().plusSeconds(4).toString());
            RemoteContentController.beforeLaunch(gameB, launchedB::incrementAndGet);
            return true;
        });
        await(() -> hasButton(decorator.getRoot(), "同意") && bChecks.get() == 1);
        onFx(() -> {
            require(launchedB.get() == 0, "A's consent must not authorize B");
            repo.setSelectedInstance(gameA);
            require(launchedB.get() == 0, "Switching must cancel B's pending launch");
            require(decorator.getRoot().lookup("#bf656-instance-agreement") == null, "Old confirmation must be removed");
            repo.setSelectedInstance(gameB);
            RemoteContentController.beforeLaunch(gameB, launchedB::incrementAndGet);
            require(!consent(decorator.getRoot()).isSelected(), "Another instance must start with unchecked acknowledgement");
            consent(decorator.getRoot()).setSelected(true);
            findButton(decorator.getRoot(), "同意").fire();
            return true;
        });
        await(() -> launchedB.get() == 1);
        onFx(() -> {
            repo.setSelectedInstance(gameA);
            firstAnnouncementToggle(scene).fire();
            repo.setSelectedInstance(gameB);
            repo.setSelectedInstance(gameA);
            ButtonBase restoredToggle = firstAnnouncementToggle(scene);
            require(restoredToggle.getAccessibleText().startsWith("展开公告"),
                    "Returning to the same instance and revision must restore the saved collapse");
            restoredToggle.fire();
            repo.setSelectedInstance(gameB);
            require(aChecks.get() == 2 && bChecks.get() == 1, "Successful selections must not recheck manifests after the explicit refresh");
            snapshot(scene, output.resolve("instance-B.png"));
            return true;
        });
        var bManifest = RemoteContent.parse(b.toString(), "b");
        var bStore = new ContentStore(RemoteContentController.root(gameB), base + "instances/b/");
        await(() -> !Files.exists(bStore.file(bManifest.files().get(ContentFixtures.BODY)))
                && java.util.Objects.requireNonNull(bStore.cache("b")).body().contains("\"announcements\":[]"));
        onFx(() -> {
            require(aChecks.get() == 2 && bChecks.get() == 1, "Local expiry must not make HTTP requests");
            snapshot(scene, output.resolve("instance-expired.png"));
            if (hasButton(scene.getRoot(), "我已知晓"))
                findButton(scene.getRoot(), "我已知晓").fire();
            return true;
        });
        verifyManagementContext(scene, output, repo, gameA, gameB, b, aChecks, bChecks, base);
        onFx(() -> { RemoteContentController.shutdown(); return true; });
        http.stop(0);
        Platform.exit();
        SettingsManager.shutdown();
        System.out.println("INSTANCE_CONTENT_SMOKE_OK: selection notices, Markdown tables/images, cancel-only rejection, durable per-instance consent, updated protocol timing, stale-launch cancellation, local expiry cleanup, light/dark themes, no duplicate manifest requests");
    }

    /// Creates a public fixture catalog with one notice and one local-document protocol.
    private static JsonObject catalog(String key, String markdown, byte[] image) {
        JsonObject root = ContentFixtures.markdown(key, markdown, image);
        JsonArray announcements = root.getAsJsonArray("announcements");
        JsonObject first = announcements.get(0).getAsJsonObject();
        JsonObject second = first.deepCopy();
        first.addProperty("publishedAt", ANNOUNCEMENT_DATE);
        second.addProperty("id", "second-news");
        second.addProperty("title", "第二条独立公告");
        announcements.add(second);
        root.getAsJsonObject("agreement").addProperty("content", "请阅读<a href='client/documents/用户协议.html'>本实例协议</a>。不同意只取消本次启动。");
        root.getAsJsonObject("agreement").addProperty("introduction", INTRODUCTION);
        JsonObject notice = new JsonObject();
        notice.addProperty("id", "notice-" + key);
        notice.addProperty("revision", 1);
        notice.addProperty("title", "实例 " + key + " 的通知");
        notice.addProperty("content", "选中实例即可查看通知，无需先同意游戏协议。");
        root.getAsJsonArray("notices").add(notice);
        return root;
    }

    /// Creates valid repository metadata and the explicit instance-key mapping beneath its own version root.
    private static void createInstance(HMCLGameRepository repo, GameInstanceID id, String base, String key) throws Exception {
        Path folder = repo.getLayout().getInstanceRoot(id);
        Files.createDirectories(folder.resolve(".launcher/client/documents"));
        Files.writeString(repo.getLayout().getInstanceJson(id), "{\"id\":\"" + id + "\",\"mainClass\":\"net.minecraft.client.main.Main\",\"type\":\"release\",\"libraries\":[]}");
        Files.writeString(folder.resolve(".launcher/client/config.json"), "{\"enabled\":true,\"serverBaseUrl\":\"" + base + "\",\"instanceKey\":\"" + key + "\"}");
        Files.writeString(folder.resolve(".launcher/client/documents/用户协议.html"), "<html><meta charset='utf-8'>Instance " + key + " terms</html>");
    }

    /// Creates an image decoding fixture rather than relying on network-hosted media.
    private static byte[] image() throws Exception {
        BufferedImage bitmap = new BufferedImage(420, 110, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < bitmap.getHeight(); y++) {
            for (int x = 0; x < bitmap.getWidth(); x++)
                bitmap.setRGB(x, y, ((45 + x / 4) << 16) | ((80 + y / 2) << 8) | 180);
        }
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        ImageIO.write(bitmap, "png", output);
        return output.toByteArray();
    }

    /// Waits outside the FX thread while asynchronous synchronization and image decoding complete.
    private static void await(BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (System.nanoTime() < deadline) {
            if (onFx(() -> {
                // No stage is shown, so explicitly request pulses for time-based production transitions.
                Platform.requestNextPulse();
                return condition.getAsBoolean();
            }))
                return;
            Thread.sleep(25);
        }
        throw new AssertionError("Desktop condition timed out");
    }

    /// Observes completed model state without adding production-only test hooks.
    private static int currentRevision() {
        try {
            var manager = RemoteContentController.class.getDeclaredField("instance");
            manager.setAccessible(true);
            var current = RemoteContentController.class.getDeclaredField("current");
            current.setAccessible(true);
            Object session = current.get(manager.get(null));
            var result = session.getClass().getDeclaredField("result");
            result.setAccessible(true);
            @Nullable ContentSync.Result snapshot = (ContentSync.Result) result.get(session);
            return snapshot == null || snapshot.manifest() == null ? 0 : snapshot.manifest().agreement().revision();
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    /// Verifies the first render of the noninteractive placeholder with the manifest request held open.
    private static void verifyLoadingCard(Scene scene, Path output) throws Exception {
        @Nullable Node card = scene.getRoot().lookup("#bf656-announcement-loading");
        require(card != null && card.isVisible(), "The announcement placeholder must be visible");
        Node loading = java.util.Objects.requireNonNull(card);
        StackPane slot = (StackPane) java.util.Objects.requireNonNull(loading.getParent());
        require(slot.isMouseTransparent(), "The announcement placeholder must allow pointer input through its entire slot");
        Node spinner = java.util.Objects.requireNonNull(loading.lookup(".jfx-spinner"));
        Label label = (Label) java.util.Objects.requireNonNull(loading.lookup(".label"));
        require(!spinner.isFocusTraversable() && "加载中...".equals(label.getText()),
                "The loading card must use the localized text and a nonfocusable spinner");
        snapshot(scene, output.resolve("announcement-loading.png"));
        var home = Controllers.getRootPage().getMainPage();
        var insets = home.getInsets();
        var margin = java.util.Objects.requireNonNull(StackPane.getMargin(slot.getParent()));
        require(Math.abs(slot.getWidth() - (home.getWidth() - insets.getLeft() - insets.getRight())) <= 1
                        && Math.abs(slot.getHeight() - (home.getHeight() - insets.getTop() - insets.getBottom()
                        - margin.getBottom())) <= 1,
                "The placeholder slot must fill the content area above the launch controls");
        var bounds = loading.getLayoutBounds();
        require(Math.abs(loading.getLayoutX() + bounds.getWidth() / 2 - slot.getWidth() / 2) <= 1
                        && Math.abs(loading.getLayoutY() + bounds.getHeight() / 2 - slot.getHeight() / 2) <= 1,
                "The loading card must be centered horizontally and vertically in the announcement slot");
    }

    /// Replays replacement, empty and exhausted results for the selected instance with its real cached files.
    private static void verifyAnnouncementStates(Scene scene, JsonObject replacement) throws Exception {
        var manager = RemoteContentController.class.getDeclaredField("instance");
        manager.setAccessible(true);
        Object controller = manager.get(null);
        var current = RemoteContentController.class.getDeclaredField("current");
        current.setAccessible(true);
        Object session = current.get(controller);
        var result = session.getClass().getDeclaredField("result");
        result.setAccessible(true);
        ContentSync.Result ready = (ContentSync.Result) result.get(session);
        RemoteContent.Manifest missing = RemoteContent.parse(replacement.toString(), "a");
        replacement.add("announcements", new JsonArray());
        RemoteContent.Manifest empty = RemoteContent.parse(replacement.toString(), "a");
        var receive = RemoteContentController.class.getDeclaredMethod("receive", session.getClass(), ContentSync.Result.class);
        receive.setAccessible(true);
        Parent root = scene.getRoot();
        try {
            receive.invoke(controller, session, new ContentSync.Result(missing, ready.manifest(), false, true, false, null, null, false));
            require(root.lookup("#bf656-announcement-feed") != null && root.lookup("#bf656-announcement-loading") == null,
                    "Ready cached files must remain visible while their replacement downloads");
            receive.invoke(controller, session, new ContentSync.Result(missing, null, false, false, false, null, null, false));
            require(root.lookup("#bf656-announcement-loading") != null, "A scheduled retry must keep the loading card");
            receive.invoke(controller, session, new ContentSync.Result(missing, null, false, false, false, null, null, true));
            require(root.lookup("#bf656-announcement-loading") == null, "Exhausting retries must remove the loading card");
            receive.invoke(controller, session, new ContentSync.Result(empty, ready.manifest(), false, true, false, null, null, false));
            require(root.lookup("#bf656-announcement-feed") == null && root.lookup("#bf656-announcement-loading") == null,
                    "A fresh empty manifest must remove withdrawn announcements and hide the loading card");
        } finally {
            receive.invoke(controller, session, ready);
        }
    }

    /// Replays a normal sync callback without a network request or a new launch request.
    private static void refreshAgreement() throws Exception {
        var field = RemoteContentController.class.getDeclaredField("instance");
        field.setAccessible(true);
        Object controller = field.get(null);
        var current = RemoteContentController.class.getDeclaredField("current");
        current.setAccessible(true);
        Object session = current.get(controller);
        var result = session.getClass().getDeclaredField("result");
        result.setAccessible(true);
        var receive = RemoteContentController.class.getDeclaredMethod("receive", session.getClass(), ContentSync.Result.class);
        receive.setAccessible(true);
        receive.invoke(controller, session, result.get(session));
    }

    /// Finds the actual acknowledgement control and checks the requested wording.
    private static CheckBox consent(Node root) {
        @Nullable CheckBox box = (CheckBox) root.lookup("#bf656-agreement-consent");
        require(box != null && "我已阅读并同意遵守上述协议与规定".equals(box.getText()), "Missing acknowledgement checkbox");
        return java.util.Objects.requireNonNull(box);
    }

    /// Tests short, medium and long text, compact failure states, proportional resizing and the absolute ceiling.
    private static void verifyAgreementSizes(Scene scene, Path output, JsonObject catalog) throws Exception {
        Region pane = agreementPane(scene);
        snapshot(scene, output.resolve("agreement-short.png"));
        double shortHeight = pane.getHeight();
        require(hasLabel(pane, INTRODUCTION), "Remote introduction must appear before the protocol");
        ScrollPane viewport = (ScrollPane) java.util.Objects.requireNonNull(pane.lookup("#bf656-agreement-body"));
        VBox document = (VBox) ((VBox) viewport.getContent()).getChildren().get(0);
        require("bf656-agreement-introduction".equals(document.getChildren().get(0).getId()),
                "Introduction must precede the Markdown document");
        require(shortHeight < 300, "Short protocol must not retain the old fixed-height blank space");
        require(!hasLabel(pane, "不同意将取消本次游戏启动。"), "Removed footer text must not remain");
        verifyAgreementBounds(scene);
        JsonObject noIntroduction = catalog.deepCopy();
        noIntroduction.getAsJsonObject("agreement").remove("introduction");
        updateAgreement(scene, noIntroduction);
        snapshot(scene, output.resolve("agreement-introduction-empty.png"));
        require(pane.lookup("#bf656-agreement-introduction") == null && pane.getHeight() < shortHeight,
                "Missing introduction must not leave an empty row or extra spacing");
        JsonObject longIntroduction = catalog.deepCopy();
        longIntroduction.getAsJsonObject("agreement").addProperty("introduction", "请仔细阅读下方协议。\n".repeat(80));
        updateAgreement(scene, longIntroduction);
        snapshot(scene, output.resolve("agreement-introduction-long.png"));
        verifyAgreementBounds(scene);
        JsonObject medium = catalog.deepCopy();
        medium.getAsJsonObject("agreement").addProperty("content", "协议说明\n" + "请遵守服务器规则并尊重其他玩家。\n".repeat(10));
        updateAgreement(scene, medium);
        snapshot(scene, output.resolve("agreement-medium.png"));
        require(pane.getHeight() > shortHeight + 60, "Medium protocol must grow with the text");
        verifyAgreementBounds(scene);
        JsonObject longText = catalog.deepCopy();
        longText.getAsJsonObject("agreement").addProperty("content", "完整服务器协议\n" + "请遵守服务器规则并尊重其他玩家。\n".repeat(100));
        updateAgreement(scene, longText);
        snapshot(scene, output.resolve("agreement-long.png"));
        verifyAgreementBounds(scene);
        ScrollPane body = (ScrollPane) java.util.Objects.requireNonNull(pane.lookup("#bf656-agreement-body"));
        require(body.getContent().getLayoutBounds().getHeight() > body.getViewportBounds().getHeight() + 100,
                "Long protocols must scroll only within their body");
        double beforeResize = pane.getHeight();
        scene.getRoot().resize(820, 490);
        scene.getRoot().layout();
        verifyAgreementBounds(scene);
        require(pane.getHeight() < beforeResize - 80, "Dialog maximum height must follow a smaller window");
        scene.getRoot().resize(1300, 1100);
        scene.getRoot().layout();
        verifyAgreementBounds(scene);
        require(Math.abs(pane.getHeight() - 720) < 2, "Large windows must retain the 720-unit ceiling");
        scene.getRoot().resize(1000, 650);
        scene.getRoot().layout();
        var update = pane.getClass().getDeclaredMethod("update", RemoteContent.Manifest.class, String.class);
        update.setAccessible(true);
        update.invoke(pane, null, "暂时无法获取协议，请稍后重试。");
        snapshot(scene, output.resolve("agreement-unavailable.png"));
        require(pane.getHeight() < 300, "Loading and error states must also use compact natural height");
        updateAgreement(scene, catalog);
    }

    /// Uses an actual cached Markdown body to verify asynchronous image-dependent layout.
    private static double showImageProtocol(Scene scene, HMCLGameInstance game, String base, JsonObject catalog) throws Exception {
        JsonObject illustrated = catalog.deepCopy();
        String markdown = "# 图文协议\n\n![协议动态尺寸图片](" + ContentFixtures.IMAGE + ")";
        ContentFixtures.file(illustrated, "protocol-layout.md", markdown.getBytes(StandardCharsets.UTF_8));
        JsonObject protocol = illustrated.getAsJsonObject("agreement");
        protocol.remove("content");
        protocol.addProperty("contentFile", "protocol-layout.md");
        protocol.add("resources", catalog.getAsJsonArray("announcements").get(0).getAsJsonObject().getAsJsonArray("resources").deepCopy());
        var manifest = RemoteContent.parse(illustrated.toString(), catalog.get("instanceKey").getAsString());
        var store = new ContentStore(RemoteContentController.root(game), base + "instances/a/");
        store.install(manifest.files().get("protocol-layout.md"), markdown.getBytes(StandardCharsets.UTF_8));
        updateAgreement(scene, illustrated);
        scene.getRoot().applyCss();
        scene.getRoot().layout();
        return agreementPane(scene).getHeight();
    }

    /// Presents another protocol payload through the normal dialog update path without changing launch ownership.
    private static void updateAgreement(Scene scene, JsonObject catalog) throws Exception {
        Region pane = agreementPane(scene);
        var update = pane.getClass().getDeclaredMethod("update", RemoteContent.Manifest.class, String.class);
        update.setAccessible(true);
        update.invoke(pane, RemoteContent.parse(catalog.toString(), catalog.get("instanceKey").getAsString()), null);
        scene.getRoot().applyCss();
        scene.getRoot().layout();
    }

    /// Returns the currently displayed protocol dialog from the real skinned scene.
    private static Region agreementPane(Scene scene) {
        return (Region) java.util.Objects.requireNonNull(scene.getRoot().lookup("#bf656-instance-agreement"));
    }

    /// Requires the entire dialog and all fixed controls to remain inside the proportional height limit.
    private static void verifyAgreementBounds(Scene scene) {
        Region pane = agreementPane(scene);
        double limit = Math.min(720, Controllers.getDecorator().getDialogContainer().getHeight() * 0.8);
        require(pane.getHeight() <= limit + 1, "Whole dialog must obey the window-dependent height limit");
        for (Node control : java.util.List.of(consent(pane), findButton(pane, "同意"), findButton(pane, "不同意"))) {
            var bounds = pane.sceneToLocal(control.localToScene(control.getLayoutBounds()));
            require(bounds.getMinY() >= 0 && bounds.getMaxY() <= pane.getHeight() + 1,
                    "Acknowledgement and actions must stay visible outside the scrolling body");
        }
    }

    /// Finds unwanted footer labels without matching words inside a Markdown text flow.
    private static boolean hasLabel(Node root, String text) {
        return root instanceof javafx.scene.control.Label label && text.equals(label.getText())
                || root instanceof Parent parent && parent.getChildrenUnmodifiable().stream().anyMatch(child -> hasLabel(child, text));
    }

    /// Exercises the actual management entry, disabled/broken configurations, and refreshes while another instance stays selected.
    private static void verifyManagementContext(Scene scene, Path output, HMCLGameRepository repo,
                                               HMCLGameInstance gameA, HMCLGameInstance gameB, JsonObject catalog,
                                               AtomicInteger aChecks, AtomicInteger bChecks, String base) throws Exception {
        Path config = RemoteContentController.root(gameB).resolve("client/config.json");
        String originalConfig = Files.readString(config);
        var accepted = RemoteContent.parse(catalog.toString(), "b");
        var store = new ContentStore(RemoteContentController.root(gameB), base + "instances/b/");
        Node homepage = onFx(() -> {
            repo.setSelectedInstance(gameA);
            require(!hasNavigationItem(Controllers.getRootPage(), "服务器信息"), "Global sidebar must not contain instance information");
            var page = Controllers.getGameInstancePage();
            page.setInstance(gameB.getId(), repo);
            Controllers.navigate(page);
            snapshot(scene, output.resolve("server-information-entry.png"));
            require(informationEntry(scene).isVisible(), "Configured instances must expose their management entry");
            Files.delete(config);
            page.setInstance(gameB.getId(), repo);
            require(!informationEntry(scene).isVisible() && !informationEntry(scene).isManaged(), "Ordinary instances must hide the entry without taking space");
            var disabled = com.google.gson.JsonParser.parseString(originalConfig).getAsJsonObject();
            disabled.addProperty("enabled", false);
            Files.writeString(config, disabled.toString());
            page.setInstance(gameB.getId(), repo);
            require(!informationEntry(scene).isVisible(), "Disabled remote content must hide the entry");
            Files.writeString(config, "{broken-json");
            page.setInstance(gameB.getId(), repo);
            require(informationEntry(scene).isVisible(), "Invalid configurations must keep the repair entry");
            informationEntry(scene).fireEvent(new ActionEvent());
            snapshot(scene, output.resolve("server-information-invalid.png"));
            require(!hasButton(informationPane(scene), "查看用户协议"), "Broken B must never expose A's cached protocol");
            return java.util.Objects.requireNonNull(Controllers.getRootPage().getMainPage().lookup("#bf656-announcement-feed"));
        });
        require(aChecks.get() == 2 && bChecks.get() == 1, "Reading configuration errors must not refresh another instance");
        onFx(() -> {
            Files.writeString(config, originalConfig);
            catalog.getAsJsonObject("agreement").addProperty("title", "实例 B 的独立协议");
            catalog.getAsJsonObject("agreement").addProperty("introduction", "这是 B 的协议说明。");
            catalog.getAsJsonArray("notices").get(0).getAsJsonObject().addProperty("revision", 2);
            for (var item : catalog.getAsJsonArray("announcements"))
                item.getAsJsonObject().remove("expiresAt");
            findButton(informationPane(scene), "刷新当前实例").fire();
            return true;
        });
        await(() -> bChecks.get() == 2 && hasLabel(informationPane(scene), "同步成功"));
        onFx(() -> {
            require(aChecks.get() == 2 && GameDirectoryManager.getSelectedInstance().getId().equals(gameA.getId()), "Repairing B must leave A selected and untouched");
            require(Controllers.getRootPage().getMainPage().lookup("#bf656-announcement-feed") == homepage, "B results must not replace A's homepage cards");
            require(!hasButton(scene.getRoot(), "我已知晓"), "Management downloads must not show notices");
            require(!hasButton(informationPane(scene), "服务器公告") && !hasButton(informationPane(scene), "第二条独立公告"), "Announcement links must be removed");
            snapshot(scene, output.resolve("server-information-B.png"));
            findButton(informationPane(scene), "查看用户协议").fire();
            snapshot(scene, output.resolve("server-information-B-protocol.png"));
            Node document = java.util.Objects.requireNonNull(scene.getRoot().lookup("#bf656-document"));
            require(hasLabel(document, "实例 B 的独立协议") && hasLabel(document, "这是 B 的协议说明。"), "Read-only protocol must belong to B while A stays selected");
            require(!hasButton(document, "同意"), "Read-only viewing must not grant consent");
            DialogUtils.close(document);
            findButton(informationPane(scene), "刷新当前实例").fire();
            return true;
        });
        await(() -> bChecks.get() == 3 && hasLabel(informationPane(scene), "同步成功"));
        require(store.accepted(accepted) && !store.accepted(RemoteContent.parse(catalog.toString(), "b")), "Viewing must preserve old receipts without accepting a changed protocol");
        onFx(() -> {
            require(aChecks.get() == 2 && !hasButton(scene.getRoot(), "我已知晓"), "Explicit refresh must stay quiet and target B");
            DialogUtils.close(informationPane(scene));
            repo.setSelectedInstance(gameB);
            return true;
        });
        await(() -> hasButton(scene.getRoot(), "我已知晓"));
        onFx(() -> {
            require(bChecks.get() == 3, "Selecting successfully inspected B must reuse synchronized data");
            findButton(scene.getRoot(), "我已知晓").fire();
            catalog.getAsJsonArray("notices").get(0).getAsJsonObject().addProperty("revision", 3);
            RemoteContentController.showInformation(gameB);
            findButton(informationPane(scene), "刷新当前实例").fire();
            return true;
        });
        await(() -> bChecks.get() == 4 && hasLabel(informationPane(scene), "同步成功"));
        onFx(() -> {
            require(!hasButton(scene.getRoot(), "我已知晓"), "Management refresh must also suppress notices for the selected target");
            DialogUtils.close(informationPane(scene));
            repo.setSelectedInstance(gameA);
            repo.setSelectedInstance(gameB);
            return true;
        });
        await(() -> hasButton(scene.getRoot(), "我已知晓"));
        onFx(() -> {
            findButton(scene.getRoot(), "我已知晓").fire();
            require(aChecks.get() == 2 && bChecks.get() == 4, "Management must not introduce automatic duplicate requests");
            return true;
        });
    }

    /// Finds the sole information entry inside the instance management page.
    private static AdvancedListItem informationEntry(Scene scene) {
        return (AdvancedListItem) java.util.Objects.requireNonNull(scene.getRoot().lookup("#bf656-instance-information-entry"));
    }

    /// Applies skins to asynchronously replaced status content in the offscreen scene before querying it.
    private static Region informationPane(Scene scene) {
        Region pane = (Region) java.util.Objects.requireNonNull(scene.getRoot().lookup("#bf656-instance-information"));
        pane.applyCss();
        pane.layout();
        return pane;
    }

    /// Checks actual sidebar controls rather than plain text appearing inside dialogs.
    private static boolean hasNavigationItem(Node root, String title) {
        return root instanceof AdvancedListItem item && title.equals(item.getTitle())
                || root instanceof Parent parent && parent.getChildrenUnmodifiable().stream().anyMatch(child -> hasNavigationItem(child, title));
    }

    /// Checks full-width cards, independent collapse, legacy receipts and resize behavior in a real scene.
    private static void verifyAnnouncements(Scene scene, Path output) throws Exception {
        snapshot(scene, output.resolve("announcement-expanded.png"));
        ScrollPane feed = (ScrollPane) java.util.Objects.requireNonNull(scene.getRoot().lookup("#bf656-announcement-feed"));
        VBox entries = (VBox) feed.getContent();
        require(entries.getChildren().size() == 2, "All active announcements must be shown");
        VBox first = (VBox) entries.getChildren().get(0);
        VBox second = (VBox) entries.getChildren().get(1);
        Region firstHeader = (Region) first.getChildren().get(0);
        Region firstBody = (Region) first.getChildren().get(1);
        Region secondBody = (Region) second.getChildren().get(1);
        Label publishedAt = (Label) java.util.Objects.requireNonNull(firstHeader.lookup(".announcement-published-at"));
        ButtonBase toggle = (ButtonBase) java.util.Objects.requireNonNull(firstHeader.lookup(".toggle-icon"));
        require(ANNOUNCEMENT_DATE.equals(publishedAt.getText())
                        && publishedAt.getBoundsInParent().getMaxX() < toggle.getBoundsInParent().getMinX(),
                "The raw publication date must be in the header immediately before the arrow");
        require(second.lookup(".announcement-published-at") == null
                        && firstBody.lookupAll(".label").stream()
                        .noneMatch(node -> node instanceof Label label && ANNOUNCEMENT_DATE.equals(label.getText())),
                "Undated cards must omit the date and dated cards must only display it in the header");
        require(firstBody.isManaged() && secondBody.isManaged(), "Every card must start expanded");
        require(first.lookupAll(".scroll-pane").isEmpty(), "Cards must not contain nested scrollbars");
        require(first.getWidth() >= feed.getViewportBounds().getWidth() - 20, "Cards must fill the viewport width");
        require(!hasButton(first, "关闭") && !hasButton(first, "阅读全文"), "Cards must have no dismissal or full-text actions");
        verifyStickyAnnouncementHeaders(scene, output, feed, first, second);
        double height = first.getHeight();
        Node arrow = toggle.getGraphic();
        toggle.fire();
        require(!firstBody.isManaged() && arrow.getRotate() == 0,
                "With animation disabled, discarding the body and resetting its arrow must be immediate");
        snapshot(scene, output.resolve("announcement-collapsed.png"));
        require(!firstBody.isManaged() && secondBody.isManaged(), "Collapse must affect only its own card");
        require(publishedAt.isVisible() && publishedAt.getParent() == firstHeader && publishedAt.getWidth() > 0,
                "The date must remain in the collapsed title bar");
        require(first.getHeight() < height, "Collapsed cards must release their body height");
        toggle.fire();
        require(firstBody.isManaged() && arrow.getRotate() == -180,
                "With animation disabled, revealing the body and rotating its arrow must be immediate");
        double width = first.getWidth();
        scene.getRoot().resize(1300, 850);
        scene.getRoot().layout();
        require(first.getWidth() > width + 200, "Card width must grow with the window");
        Label title = (Label) firstHeader.getChildrenUnmodifiable().get(0);
        String originalTitle = title.getText();
        title.setText(originalTitle + "：一条需要在窄窗口中省略的长标题".repeat(8));
        scene.getRoot().resize(620, 650);
        scene.getRoot().layout();
        Text visiblePrefix = new Text(originalTitle.substring(0, 2) + title.getEllipsisString());
        visiblePrefix.setFont(title.getFont());
        double minimumTitleWidth = Math.ceil(visiblePrefix.getLayoutBounds().getWidth())
                + title.getInsets().getLeft() + title.getInsets().getRight();
        require(title.getWidth() >= minimumTitleWidth && title.getWidth() < title.prefWidth(-1)
                        && publishedAt.getWidth() >= publishedAt.prefWidth(-1) - 1
                        && toggle.getBoundsInParent().getMaxX() <= firstHeader.getWidth() - firstHeader.getInsets().getRight() + 1,
                "The narrow header must show at least two title characters and an ellipsis, the full date, and the arrow");
        writeSnapshot(scene.getRoot().snapshot(null, new WritableImage(620, 650)),
                output.resolve("announcement-narrow-long-title.png"));
        title.setText(originalTitle);
        scene.getRoot().resize(1000, 650);
        scene.getRoot().layout();
    }

    /// Verifies a full-height, translucent pinned title, a clean handoff, and the original fold action.
    private static void verifyStickyAnnouncementHeaders(Scene scene, Path output, ScrollPane feed,
                                                        VBox first, VBox second) throws Exception {
        Region firstHeader = (Region) first.getChildren().get(0);
        Region firstBody = (Region) first.getChildren().get(1);
        Region secondHeader = (Region) second.getChildren().get(0);
        Node viewport = java.util.Objects.requireNonNull(feed.lookup(".viewport"));
        double overflow = feed.getContent().getLayoutBounds().getHeight() - feed.getViewportBounds().getHeight();
        double firstTop = first.getLayoutY() + firstHeader.getLayoutY();
        double secondTop = second.getLayoutY() + secondHeader.getLayoutY();
        double headerHeight = firstHeader.getHeight();
        var background = java.util.Objects.requireNonNull(firstHeader.getBackground());
        Color color = (Color) background.getFills().get(0).getFill();
        require(headerHeight == 44 && secondHeader.getHeight() == headerHeight
                        && color.getOpacity() > 0 && color.getOpacity() < 1,
                "Every regular title must be 44 pixels high with a translucent background");
        verifyAnnouncementJoin(firstHeader, firstBody);
        require(overflow > secondTop + 20 && secondTop - firstTop > headerHeight + 100,
                "The fixture must have scrolling space for both sticky headers");

        double viewportTop = viewport.localToScene(0, 0).getY();
        double initialHeaderTop = firstHeader.localToScene(0, 0).getY();
        double initialBodyTop = firstBody.localToScene(0, 0).getY();
        require(feed.getInsets().getTop() == 4 && Math.abs(initialHeaderTop - viewportTop) <= 0.01,
                "The first title must start at the pinning line with the top inset outside the viewport");
        for (int pixels = 1; pixels <= 4; pixels++) {
            feed.setVvalue(pixels / overflow);
            scene.getRoot().layout();
            require(Math.abs(firstHeader.localToScene(0, 0).getY() - initialHeaderTop) <= 0.01
                            && Math.abs(initialBodyTop - firstBody.localToScene(0, 0).getY() - pixels) <= 0.01,
                    "The title must stay still from the first pixel of body scrolling");
        }

        feed.setVvalue((firstTop + 100) / overflow);
        scene.getRoot().layout();
        double headerBottom = viewportTop + headerHeight;
        require(Math.abs(firstHeader.localToScene(0, 0).getY() - viewportTop) <= 1,
                "The current title must stay at the viewport top while its body scrolls");
        Label pinnedDate = (Label) java.util.Objects.requireNonNull(firstHeader.lookup(".announcement-published-at"));
        require(ANNOUNCEMENT_DATE.equals(pinnedDate.getText()) && pinnedDate.getWidth() > 0
                        && pinnedDate.localToScene(0, 0).getY() >= viewportTop
                        && pinnedDate.localToScene(0, pinnedDate.getHeight()).getY() <= headerBottom,
                "The date must remain visible in the pinned header");
        Rectangle bodyClip = (Rectangle) java.util.Objects.requireNonNull(firstBody.getClip());
        require(Math.abs(firstBody.localToScene(0, bodyClip.getY()).getY() - headerBottom) <= 1,
                "Scrolling text must be clipped below the translucent title");
        snapshot(scene, output.resolve("announcement-sticky-header.png"));
        require(firstHeader.getHeight() == headerHeight && background.equals(firstHeader.getBackground()),
                "Pinning must preserve the normal title's height and background");
        verifyAnnouncementJoin(firstHeader, firstBody);

        feed.setVvalue((secondTop - headerHeight / 2) / overflow);
        scene.getRoot().layout();
        Rectangle firstClip = (Rectangle) java.util.Objects.requireNonNull(firstHeader.getClip());
        Rectangle nextClip = (Rectangle) java.util.Objects.requireNonNull(secondHeader.getClip());
        require(Math.abs(firstHeader.localToScene(0, 0).getY() - viewportTop) <= 1
                        && firstClip.getY() == 0 && firstClip.getHeight() == headerHeight,
                "The pinned title must remain whole while the next title approaches the top");
        require(Math.abs(secondHeader.localToScene(0, nextClip.getY()).getY() - headerBottom) <= 1,
                "The next title must scroll under the pinned area without showing through it");

        feed.setVvalue((secondTop + 20) / overflow);
        scene.getRoot().layout();
        require(Math.abs(secondHeader.localToScene(0, 0).getY() - viewportTop) <= 1
                        && firstHeader.getTranslateY() == 0 && nextClip.getY() == 0
                        && nextClip.getHeight() == headerHeight && background.equals(secondHeader.getBackground()),
                "The second title must take over with the same full height and background");

        feed.setVvalue((firstTop + 100) / overflow);
        scene.getRoot().layout();
        require(Math.abs(firstHeader.localToScene(0, 0).getY() - viewportTop) <= 1,
                "Scrolling back must pin the first title again");
        ButtonBase toggle = (ButtonBase) java.util.Objects.requireNonNull(firstHeader.lookup(".toggle-icon"));
        toggle.fire();
        scene.getRoot().applyCss();
        var collapsedFill = java.util.Objects.requireNonNull(firstHeader.getBackground()).getFills().get(0);
        require(!firstBody.isManaged() && second.getChildren().get(1).isManaged()
                        && firstHeader.getHeight() == headerHeight && color.equals(collapsedFill.getFill())
                        && collapsedFill.getRadii().getBottomLeftHorizontalRadius() == 4
                        && collapsedFill.getRadii().getBottomRightHorizontalRadius() == 4,
                "Collapsing must restore the title's rounded lower corners and preserve its height and color");
        feed.setVvalue(feed.getVmin());
        toggle.fire();
        scene.getRoot().layout();
        require(firstHeader.getTranslateY() == 0 && secondHeader.getTranslateY() == 0,
                "Returning to the top must restore both original header positions");
    }

    /// Checks the visible seam between the title and body, including when the body's top is clipped.
    private static void verifyAnnouncementJoin(Region header, Region body) {
        Rectangle bodyClip = (Rectangle) java.util.Objects.requireNonNull(body.getClip());
        double headerBottom = header.localToScene(0, header.getHeight()).getY();
        double visibleBodyTop = body.localToScene(0, bodyClip.getY()).getY();
        var titleFill = java.util.Objects.requireNonNull(header.getBackground()).getFills().get(0);
        var bodyFill = java.util.Objects.requireNonNull(body.getBackground()).getFills().get(0);
        require(Math.abs(headerBottom - visibleBodyTop) <= 0.01 && titleFill.getFill().equals(bodyFill.getFill()),
                "The title and body must meet directly with the same translucent fill");
        require(titleFill.getRadii().getBottomLeftHorizontalRadius() == 0
                        && titleFill.getRadii().getBottomRightHorizontalRadius() == 0
                        && bodyFill.getRadii().getTopLeftHorizontalRadius() == 0
                        && bodyFill.getRadii().getTopRightHorizontalRadius() == 0,
                "Round corners must stay off the seam of an open card");
    }

    /// Finds the fixture's first toggle before the newly selected scroll pane has laid out its skin.
    private static ButtonBase firstAnnouncementToggle(Scene scene) {
        ScrollPane feed = (ScrollPane) java.util.Objects.requireNonNull(scene.getRoot().lookup("#bf656-announcement-feed"));
        return (ButtonBase) java.util.Objects.requireNonNull(feed.getContent().lookup("#bf656-announcement-toggle-news"));
    }

    /// Runs one action on the FX thread with a bounded wait.
    private static <T> T onFx(Callable<T> action) throws Exception {
        FutureTask<T> task = new FutureTask<>(action);
        Platform.runLater(task);
        return task.get(30, TimeUnit.SECONDS);
    }

    /// Locates a semantic button in the actual skinned scene graph.
    private static ButtonBase findButton(Node root, String label) {
        if (root instanceof ButtonBase button && label.equals(button.getText()))
            return button;
        if (root instanceof Parent parent) {
            for (Node child : parent.getChildrenUnmodifiable()) {
                if (hasButton(child, label))
                    return findButton(child, label);
            }
        }
        throw new AssertionError("Missing button: " + label);
    }

    /// Checks button presence without relying on coordinates or visible desktop automation.
    private static boolean hasButton(Node root, String label) {
        return root instanceof ButtonBase button && label.equals(button.getText())
                || root instanceof Parent parent && parent.getChildrenUnmodifiable().stream().anyMatch(child -> hasButton(child, label));
    }

    /// Requires the remote image fixture to have actually decoded into an image view.
    private static boolean imageReady(Node root) {
        return imageReady(root, "下载并缓存的示例图片");
    }

    /// Identifies a completed image in one document without confusing it with images in background cards.
    private static boolean imageReady(Node root, String description) {
        return root instanceof ImageView image && image.getImage() != null && description.equals(image.getAccessibleText())
                || root instanceof Parent parent && parent.getChildrenUnmodifiable().stream().anyMatch(child -> imageReady(child, description));
    }

    /// Writes a real themed scene snapshot without showing a desktop window.
    private static void snapshot(Scene scene, Path path) throws Exception {
        scene.getRoot().applyCss();
        scene.getRoot().layout();
        writeSnapshot(scene.snapshot(null), path);
    }

    /// Saves a JavaFX snapshot at its rendered size.
    private static void writeSnapshot(WritableImage image, Path path) throws Exception {
        BufferedImage bitmap = new BufferedImage((int) image.getWidth(), (int) image.getHeight(), BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < bitmap.getHeight(); y++) {
            for (int x = 0; x < bitmap.getWidth(); x++)
                bitmap.setRGB(x, y, image.getPixelReader().getArgb(x, y));
        }
        ImageIO.write(bitmap, "png", path.toFile());
    }

    /// Fails the process when a desktop behavior regresses.
    private static void require(boolean condition, String message) {
        if (!condition)
            throw new AssertionError(message);
    }
}
