// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.setting;

import com.google.common.jimfs.Configuration;
import com.google.common.jimfs.Jimfs;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.jackhuang.hmcl.game.Renderer;
import org.jackhuang.hmcl.game.MemoryCleaner;
import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Tests for instance-specific game settings.
@NotNullByDefault
public final class GameSettingsInstanceTest {
    /// Legacy instances default to off; the updater preference persists only on instance settings.
    @Test
    public void storesInstanceUpdaterIndependentlyOfPresets() {
        GameSettings.Instance instance = LauncherSettings.SETTINGS_GSON.fromJson("{}", GameSettings.Instance.class);
        assertFalse(instance.useInstanceUpdaterProperty().getValue());
        instance.useInstanceUpdaterProperty().setValue(true);
        String json = LauncherSettings.SETTINGS_GSON.toJson(instance, GameSettings.Instance.class);
        GameSettings.Instance restored = LauncherSettings.SETTINGS_GSON.fromJson(json, GameSettings.Instance.class);
        assertTrue(restored.useInstanceUpdaterProperty().getValue());

        GameSettings.Preset preset = new GameSettings.Preset(
                GameSettingsPresetID.parse("game-settings-preset:123e4567-e89b-12d3-a456-426614174000"));
        JsonObject presetJson = JsonParser.parseString(
                LauncherSettings.SETTINGS_GSON.toJson(preset, GameSettings.Preset.class)).getAsJsonObject();
        assertFalse(presetJson.has("useInstanceUpdater"));
    }

    /// Bundled mode and portable path persist with independent payload inheritance from a preset.
    @Test
    public void inheritsAndPersistsBundledJava() {
        GameSettings.Preset parent = new GameSettings.Preset(
                GameSettingsPresetID.parse("game-settings-preset:123e4567-e89b-12d3-a456-426614174000"));
        parent.javaTypeProperty().setValue(JavaVersionType.BUNDLED);
        parent.bundledJavaPathProperty().setValue("runtimes/parent/bin/java.exe");
        GameSettings.Instance instance = new GameSettings.Instance();
        instance.bundledJavaPathProperty().setValue("runtimes/实例 21/bin/java.exe");
        var effective = GameSettings.resolve(parent, instance);
        assertEquals(JavaVersionType.BUNDLED, effective.getInheritable(GameSettings::javaTypeProperty));
        assertEquals("runtimes/parent/bin/java.exe", effective.getInheritable(GameSettings::bundledJavaPathProperty));
        instance.getOverrideProperties().add(GameSettings.PROPERTY_BUNDLED_JAVA_PATH);
        String json = LauncherSettings.SETTINGS_GSON.toJson(instance, GameSettings.Instance.class);
        GameSettings.Instance restored = LauncherSettings.SETTINGS_GSON.fromJson(json, GameSettings.Instance.class);
        assertEquals("runtimes/实例 21/bin/java.exe",
                GameSettings.resolve(parent, restored).getInheritable(GameSettings::bundledJavaPathProperty));
        instance.javaTypeProperty().setValue(JavaVersionType.BUNDLED);
        instance.getOverrideProperties().add(GameSettings.PROPERTY_JAVA_TYPE);
        json = LauncherSettings.SETTINGS_GSON.toJson(instance, GameSettings.Instance.class);
        JsonObject serialized = JsonParser.parseString(json).getAsJsonObject();
        assertEquals("BUNDLED", serialized.get("javaType").getAsString());
        assertFalse(serialized.get("bundledJavaPath").getAsString().contains(":/"));
        restored = LauncherSettings.SETTINGS_GSON.fromJson(json, GameSettings.Instance.class);
        assertEquals(JavaVersionType.BUNDLED, GameSettings.resolve(parent, restored).getInheritable(GameSettings::javaTypeProperty));
        assertFalse(restored.memoryCleanupProperty().getValue());
    }

    /// Older, null and unknown profile values must resolve to the original basic operation set.
    @ParameterizedTest
    @CsvSource({"{}", "'{\"memoryCleanupProfile\":null}'", "'{\"memoryCleanupProfile\":\"FUTURE_PROFILE\"}'"})
    public void defaultsMissingOrUnknownCleanupProfiles(String json) {
        GameSettings.Preset parent = new GameSettings.Preset(
                GameSettingsPresetID.parse("game-settings-preset:123e4567-e89b-12d3-a456-426614174000"));
        GameSettings.Instance instance = LauncherSettings.SETTINGS_GSON.fromJson(json, GameSettings.Instance.class);
        instance.getOverrideProperties().add(GameSettings.PROPERTY_MEMORY_CLEANUP_PROFILE);
        assertEquals(MemoryCleaner.Profile.SAFE,
                GameSettings.resolve(parent, instance).getInheritable(GameSettings::memoryCleanupProfileProperty));
    }

    /// All profiles persist, with independent enable/profile inheritance and instance overrides.
    @ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(MemoryCleaner.Profile.class)
    public void inheritsAndPersistsCleanupProfiles(MemoryCleaner.Profile selected) {
        GameSettings.Preset parent = new GameSettings.Preset(
                GameSettingsPresetID.parse("game-settings-preset:123e4567-e89b-12d3-a456-426614174000"));
        parent.memoryCleanupProperty().setValue(true);
        parent.memoryCleanupProfileProperty().setValue(MemoryCleaner.Profile.FULL);
        GameSettings.Instance instance = new GameSettings.Instance();
        instance.memoryCleanupProfileProperty().setValue(selected);
        assertEquals(MemoryCleaner.Profile.FULL,
                GameSettings.resolve(parent, instance).getInheritable(GameSettings::memoryCleanupProfileProperty));
        instance.getOverrideProperties().add(GameSettings.PROPERTY_MEMORY_CLEANUP_PROFILE);
        String json = LauncherSettings.SETTINGS_GSON.toJson(instance, GameSettings.Instance.class);
        GameSettings.Instance restored = LauncherSettings.SETTINGS_GSON.fromJson(json, GameSettings.Instance.class);
        var effective = GameSettings.resolve(parent, restored);
        assertEquals(selected, effective.getInheritable(GameSettings::memoryCleanupProfileProperty));
        assertTrue(effective.getInheritable(GameSettings::memoryCleanupProperty));
        restored.memoryCleanupProperty().setValue(false);
        restored.getOverrideProperties().add(GameSettings.PROPERTY_MEMORY_CLEANUP);
        assertFalse(effective.getInheritable(GameSettings::memoryCleanupProperty));
        assertEquals(selected, effective.getInheritable(GameSettings::memoryCleanupProfileProperty));
    }

    /// Old configurations default to off; instance overrides survive serialization and inheritance.
    @Test
    public void inheritsAndPersistsMemoryCleanup() {
        GameSettings.Preset parent = new GameSettings.Preset(
                GameSettingsPresetID.parse("game-settings-preset:123e4567-e89b-12d3-a456-426614174000"));
        GameSettings.Instance instance = LauncherSettings.SETTINGS_GSON.fromJson("{}", GameSettings.Instance.class);
        assertFalse(GameSettings.resolve(parent, instance).getInheritable(GameSettings::memoryCleanupProperty));
        parent.memoryCleanupProperty().setValue(true);
        assertTrue(GameSettings.resolve(parent, instance).getInheritable(GameSettings::memoryCleanupProperty));
        instance.memoryCleanupProperty().setValue(false);
        instance.getOverrideProperties().add(GameSettings.PROPERTY_MEMORY_CLEANUP);
        String json = LauncherSettings.SETTINGS_GSON.toJson(instance, GameSettings.Instance.class);
        GameSettings.Instance restored = LauncherSettings.SETTINGS_GSON.fromJson(json, GameSettings.Instance.class);
        assertFalse(GameSettings.resolve(parent, restored).getInheritable(GameSettings::memoryCleanupProperty));
        restored.memoryCleanupProperty().setValue(true);
        assertTrue(GameSettings.resolve(parent, restored).getInheritable(GameSettings::memoryCleanupProperty));
    }

    /// Tests that directory settings are serialized with full `Directory` property names.
    @Test
    public void storesDirectoryPropertyNames() {
        GameSettings.Instance instance = new GameSettings.Instance();
        instance.runningDirectoryProperty().setValue("run");
        instance.useCustomNativesProperty().setValue(true);
        instance.nativesDirectoryProperty().setValue("natives");

        JsonObject serialized = JsonParser.parseString(
                LauncherSettings.SETTINGS_GSON.toJson(instance, GameSettings.Instance.class)
        ).getAsJsonObject();

        assertEquals("run", serialized.get("runningDirectory").getAsString());
        assertTrue(serialized.get("useCustomNatives").getAsBoolean());
        assertEquals("natives", serialized.get("nativesDirectory").getAsString());
        assertFalse(serialized.has("runningDir"));
        assertFalse(serialized.has("nativesDirectoryType"));
        assertFalse(serialized.has("nativesDirType"));
        assertFalse(serialized.has("nativesDir"));
    }

    /// Tests that renderer settings are stored as renderer names and restored from them.
    @Test
    public void roundTripsRenderers() {
        GameSettings.Instance instance = new GameSettings.Instance();
        instance.openGLRendererProperty().setValue(Renderer.OpenGL.LLVMPIPE);
        instance.vulkanRendererProperty().setValue(Renderer.Vulkan.LAVAPIPE);

        String serialized = LauncherSettings.SETTINGS_GSON.toJson(instance, GameSettings.Instance.class);
        JsonObject jsonObject = JsonParser.parseString(serialized).getAsJsonObject();
        assertEquals("LLVMPIPE", jsonObject.get(GameSettings.PROPERTY_OPENGL_RENDERER).getAsString());
        assertEquals("LAVAPIPE", jsonObject.get(GameSettings.PROPERTY_VULKAN_RENDERER).getAsString());

        GameSettings.Instance deserialized =
                LauncherSettings.SETTINGS_GSON.fromJson(serialized, GameSettings.Instance.class);

        assertEquals(Renderer.OpenGL.LLVMPIPE, deserialized.openGLRendererProperty().getValue());
        assertEquals(Renderer.Vulkan.LAVAPIPE, deserialized.vulkanRendererProperty().getValue());
    }

    /// Tests that legacy default Java selections are migrated to automatic selection.
    @ParameterizedTest
    @CsvSource({
            "java, Default, false",
            "javaVersionType, 0, true",
            "javaVersionType, DEFAULT, false"
    })
    public void migratesLegacyDefaultJavaSelectionsToAuto(String propertyName, String value, boolean numericValue) {
        JsonObject source = new JsonObject();
        if (numericValue) {
            source.addProperty(propertyName, Integer.parseInt(value));
        } else {
            source.addProperty(propertyName, value);
        }
        GameSettings.Instance instance = LegacyGameSettingsMigrator.toInstance(null, source, false);

        assertEquals(JavaVersionType.AUTO, instance.javaTypeProperty().getValue());
    }

    /// Tests that legacy detected Java selection is migrated to a detected Java reference.
    @Test
    public void migratesLegacyDetectedJavaSelection() throws IOException {
        try (FileSystem fileSystem = Jimfs.newFileSystem(Configuration.unix())) {
            Path tempDir = createInstanceSettingsTestDirectory(fileSystem, "legacy-detected-java");
            Path javaBinary = tempDir.resolve("java.exe");
            Files.writeString(javaBinary, "");

            JsonObject source = new JsonObject();
            source.addProperty("javaVersionType", "DETECTED");
            source.addProperty("java", "17.0.11+9");
            source.addProperty("defaultJavaPath", javaBinary.toString());

            GameSettings.Instance instance = LegacyGameSettingsMigrator.toInstance(null, source, false, (version, javaBinaryPath) -> {
                assertEquals(javaBinary.toString(), javaBinaryPath);
                return new GameSettings.DetectedJava(version, GameSettings.DetectedJava.hashExistingPath(javaBinary));
            });

            assertEquals(JavaVersionType.DETECTED, instance.javaTypeProperty().getValue());
            assertEquals("17.0.11+9", instance.detectedJavaProperty().getValue().version());
            assertEquals(GameSettings.DetectedJava.hashExistingPath(javaBinary), instance.detectedJavaProperty().getValue().pathHash());
            assertTrue(instance.getOverrideProperties().contains(GameSettings.PROPERTY_JAVA_TYPE));
            assertTrue(instance.getOverrideProperties().contains(GameSettings.PROPERTY_DETECTED_JAVA));
        }
    }

    /// Tests that legacy Java version selection is migrated to the custom Java version field.
    @Test
    public void migratesLegacyVersionJavaSelection() {
        GameSettings.Instance instance = LegacyGameSettingsMigrator.toInstance(null, JsonParser.parseString("""
                {
                  "javaVersionType": "VERSION",
                  "java": "17"
                }
                """).getAsJsonObject(), false);

        assertEquals(JavaVersionType.VERSION, instance.javaTypeProperty().getValue());
        assertEquals("17", instance.customJavaVersionProperty().getValue());
        assertTrue(instance.getOverrideProperties().contains(GameSettings.PROPERTY_JAVA_TYPE));
        assertTrue(instance.getOverrideProperties().contains(GameSettings.PROPERTY_CUSTOM_JAVA_VERSION));
    }

    /// Tests that Java payload settings inherit independently from the Java selection mode.
    @Test
    public void inheritsJavaPayloadPropertiesIndependently() {
        GameSettings.Preset parent = new GameSettings.Preset(
                GameSettingsPresetID.parse("game-settings-preset:123e4567-e89b-12d3-a456-426614174000"));
        parent.javaTypeProperty().setValue(JavaVersionType.VERSION);
        parent.customJavaVersionProperty().setValue("17");
        parent.customJavaPathProperty().setValue("/parent/java");
        parent.detectedJavaProperty().setValue(new GameSettings.DetectedJava("17.0.11+9", "parent-hash"));

        GameSettings.Instance instance = new GameSettings.Instance();
        instance.javaTypeProperty().setValue(JavaVersionType.CUSTOM);
        instance.customJavaVersionProperty().setValue("21");
        instance.customJavaPathProperty().setValue("/instance/java");
        instance.detectedJavaProperty().setValue(new GameSettings.DetectedJava("21.0.1+12", "instance-hash"));
        instance.getOverrideProperties().add(GameSettings.PROPERTY_JAVA_TYPE);
        instance.getOverrideProperties().add(GameSettings.PROPERTY_CUSTOM_JAVA_PATH);

        GameSettings.Effective effective = GameSettings.resolve(parent, instance);

        assertEquals(JavaVersionType.CUSTOM, effective.getInheritable(GameSettings::javaTypeProperty));
        assertEquals("17", effective.getInheritable(GameSettings::customJavaVersionProperty));
        assertEquals("/instance/java", effective.getInheritable(GameSettings::customJavaPathProperty));
        assertEquals("17.0.11+9", effective.getInheritable(GameSettings::detectedJavaProperty).version());
    }

    /// Tests that legacy non-positive maximum memory values are normalized to the suggested memory.
    @Test
    public void normalizesLegacyNonPositiveMaxMemory() {
        GameSettings.Instance instance = LegacyGameSettingsMigrator.toInstance(null, JsonParser.parseString("""
                {
                  "maxMemory": 0
                }
                """).getAsJsonObject(), false);

        assertEquals(GameSettings.SUGGESTED_MEMORY, instance.maxMemoryProperty().getValue());
    }

    /// Tests that legacy native directory fields migrate to the renamed game setting properties.
    @ParameterizedTest
    @CsvSource({
            "CUSTOM, false",
            "1, true"
    })
    public void migratesLegacyNativeDirectoryFields(String value, boolean numericValue) {
        JsonObject source = new JsonObject();
        if (numericValue) {
            source.addProperty("nativesDirType", Integer.parseInt(value));
        } else {
            source.addProperty("nativesDirType", value);
        }
        source.addProperty("nativesDir", "natives");
        GameSettings.Instance instance = LegacyGameSettingsMigrator.toInstance(null, source, false);

        assertTrue(instance.useCustomNativesProperty().getValue());
        assertEquals("natives", instance.nativesDirectoryProperty().getValue());
        assertTrue(instance.getOverrideProperties().contains(GameSettings.PROPERTY_USE_CUSTOM_NATIVES));
        assertTrue(instance.getOverrideProperties().contains(GameSettings.PROPERTY_NATIVES_DIRECTORY));
    }

    /// Tests that inheriting a legacy parent keeps copied fields unset on the instance itself.
    @Test
    public void preservesLegacyParentInheritanceWithoutCopyingValues() {
        GameSettings.Instance instance = LegacyGameSettingsMigrator.toInstance(null, JsonParser.parseString("""
                {
                  "javaVersionType": "VERSION",
                  "java": "17",
                  "maxMemory": 4096
                }
                """).getAsJsonObject(), true);

        assertEquals(JavaVersionType.AUTO, instance.javaTypeProperty().getValue());
        assertEquals("", instance.customJavaVersionProperty().getValue());
        assertEquals(GameSettings.SUGGESTED_MEMORY, instance.maxMemoryProperty().getValue());
        assertNull(instance.minMemoryProperty().getValue());
    }

    /// Tests that legacy global version-folder isolation is preserved for inherited instance settings.
    @Test
    public void preservesInheritedLegacyVersionFolderIsolation() {
        GameSettingsPresetID parentId =
                GameSettingsPresetID.parse("game-settings-preset:123e4567-e89b-12d3-a456-426614174000");
        GameSettings.Preset parent = new GameSettings.Preset(parentId);
        parent.defaultIsolationTypeProperty().setValue(DefaultIsolationType.ALWAYS);

        GameSettings.Instance instance = LegacyGameSettingsMigrator.toInstance(
                parentId,
                parent,
                JsonParser.parseString("""
                        {
                          "usesGlobal": true
                        }
                        """).getAsJsonObject(),
                true,
                GameSettings.DetectedJava::ofLegacyPath);

        assertEquals(parentId, instance.parentProperty().getValue());
        assertTrue(instance.getOverrideProperties().contains(GameSettings.PROPERTY_RUNNING_DIRECTORY));
        assertEquals("", instance.runningDirectoryProperty().getValue());
    }

    /// Creates a temporary directory in an in-memory file system for instance settings tests.
    private static Path createInstanceSettingsTestDirectory(FileSystem fileSystem, String prefix) throws IOException {
        Path root = fileSystem.getPath("/instance-settings-tests");
        Files.createDirectories(root);
        return Files.createTempDirectory(root, prefix + "-");
    }
}
