// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.launch;

import org.jackhuang.hmcl.auth.AuthInfo;
import org.jackhuang.hmcl.game.*;
import org.jackhuang.hmcl.java.JavaRuntime;
import org.jackhuang.hmcl.java.JavaInfo;
import org.jackhuang.hmcl.util.platform.CommandBuilder;
import org.jackhuang.hmcl.util.platform.OperatingSystem;
import org.jackhuang.hmcl.util.platform.SystemInfo;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/// Regression checks for collector compatibility, fallback, custom arguments and heap preservation.
@NotNullByDefault
public final class GcStrategySupportTest {
    /// Java 21/22 need the explicit generational flag; Java 23+ must not receive the removed flag.
    @ParameterizedTest
    @ValueSource(ints = {21, 22, 23, 24, 25, 26, 27})
    public void selectsVersionAppropriateGenerationalArguments(int version) {
        var result = GcStrategySupport.resolve(GcStrategy.ZGC, version, true, ignored -> true);
        assertEquals(GcStrategy.ZGC, result.strategy());
        assertTrue(result.generational());
        assertEquals(version < 23 ? List.of("-XX:+UseZGC", "-XX:+ZGenerational") : List.of("-XX:+UseZGC"),
                result.arguments());
    }

    /// Unsupported Java versions/bitness remain unresolved; they must never silently select G1.
    @ParameterizedTest
    @CsvSource({"21,true,ZGC", "17,true,ZGC", "15,true,ZGC", "14,true,DEFAULT",
            "8,true,DEFAULT", "7,true,DEFAULT", "21,false,DEFAULT"})
    public void fallsBackAcrossVersionsAndBitness(int version, boolean is64bit, GcStrategy expected) {
        assertEquals(expected, GcStrategySupport.resolve(
                GcStrategy.ZGC, version, is64bit, ignored -> true).strategy());
    }

    /// A vendor runtime may support ordinary ZGC but reject the generational flag.
    @Test
    public void probesCapabilitiesInsteadOfAssumingVendorSupport() {
        var result = GcStrategySupport.resolve(GcStrategy.ZGC, 21, true,
                args -> !args.contains("-XX:+ZGenerational"));
        assertEquals(GcStrategy.ZGC, result.strategy());
        assertFalse(result.generational());
        assertEquals(List.of("-XX:+UseZGC"), result.arguments());
        assertEquals(GcStrategy.DEFAULT, GcStrategySupport.resolve(GcStrategy.ZGC, 21, true,
                args -> !args.contains("-XX:+UseZGC")).strategy());
        assertEquals(GcStrategy.DEFAULT, GcStrategySupport.resolve(
                GcStrategy.ZGC, 21, true, ignored -> false).strategy());
    }

    /// The unified preference selects generational mode on Java 21+, with version-appropriate flags.
    @ParameterizedTest
    @CsvSource({"17,false", "21,true", "23,true", "25,true"})
    public void unifiedPreferenceSelectsAppropriateMode(int version, boolean generational) {
        var result = GcStrategySupport.resolve(GcStrategy.ZGC, version, true, ignored -> true);
        assertEquals(GcStrategy.ZGC, result.strategy());
        assertEquals(generational, result.generational());
        assertEquals(version >= 21 && version < 23 ? List.of("-XX:+UseZGC", "-XX:+ZGenerational")
                : List.of("-XX:+UseZGC"), result.arguments());
    }

    /// Java 23 can still use its legacy mode if generational mode is rejected by the runtime.
    @Test
    public void java23CanExplicitlyFallBackToNonGenerationalZgc() {
        var result = GcStrategySupport.resolve(GcStrategy.ZGC, 23, true,
                args -> args.contains("-XX:-ZGenerational"));
        assertEquals(GcStrategy.ZGC, result.strategy());
        assertFalse(result.generational());
        assertEquals(List.of("-XX:+UseZGC", "-XX:-ZGenerational"), result.arguments());
    }

    /// Java 24+ removed non-generational mode, so unavailable ZGC never emits its removed selector or G1.
    @ParameterizedTest
    @ValueSource(ints = {24, 25, 26, 27})
    public void modernRuntimesNeverProbeRemovedOrDifferentCollectors(int version) {
        var probes = new AtomicInteger();
        var result = GcStrategySupport.resolve(GcStrategy.ZGC, version, true, args -> {
            probes.incrementAndGet();
            assertEquals(List.of("-XX:+UseZGC"), args);
            return false;
        });
        assertEquals(1, probes.get());
        assertEquals(GcStrategy.DEFAULT, result.strategy());
        assertTrue(result.arguments().isEmpty());
    }

    /// Confirmed unsupported ZGC stops command generation and preserves heap settings without inserting G1.
    @Test
    public void unsupportedZgcStopsLaunchInsteadOfFallingBack() {
        JavaRuntime current = java.util.Objects.requireNonNull(JavaRuntime.CURRENT_JAVA);
        var oldJava = new JavaRuntime(current.getBinary(),
                new JavaInfo(current.getPlatform(), "1.8.0_442", current.getVendor()), false, true);
        var command = new CommandBuilder().add("-Xmx6144m");
        var options = new LaunchOptions.Builder().setJava(oldJava).setGcStrategy(GcStrategy.ZGC).create();
        var failure = assertThrows(GcStrategyException.class, () -> GcStrategySupport.apply(command, options));
        assertEquals(GcStrategyException.Reason.UNSUPPORTED, failure.getReason());
        assertEquals(oldJava.getBinary(), failure.getExecutable());
        assertEquals(oldJava.getVersion(), failure.getJavaVersion());
        assertEquals(List.of("-Xmx6144m"), command.asList());
    }

    /// Only collector rejection diagnostics count as unsupported, rather than generic VM failures.
    @ParameterizedTest
    @ValueSource(strings = {"Unrecognized VM option 'UseZGC'", "Unrecognized VM option 'ZGenerational'",
            "Error: ZGC is not supported on this platform", "Selected garbage collector is not supported",
            "Option -XX:+UseShenandoahGC not supported", "Unknown -XX:ShenandoahGCMode option",
            "Unrecognized VM option 'ShenandoahGCMode=generational'"})
    public void recognizesUnsupportedCollectorDiagnostics(String diagnostic) {
        assertTrue(GcStrategySupport.isUnsupportedDiagnostic(diagnostic));
    }

    /// Memory and executable failures must not be mislabeled as unsupported ZGC.
    @ParameterizedTest
    @ValueSource(strings = {"Could not reserve enough space for object heap", "Error: Could not create the Java Virtual Machine",
            "Access is denied", "ZGC initialization failed: insufficient memory",
            "Shenandoah initialization failed: insufficient memory"})
    public void rejectsUnrelatedFailureDiagnostics(String diagnostic) {
        assertFalse(GcStrategySupport.isUnsupportedDiagnostic(diagnostic));
    }

    /// Recognized user GC selections and tuning suppress the whole generated policy before probing Java.
    @ParameterizedTest
    @ValueSource(strings = {"-XX:+UseG1GC", "-XX:-UseG1GC", "-XX:+UseParallelGC", "-XX:+UseZGC",
            "-XX:+ZGenerational", "-XX:G1HeapRegionSize=8m", "-XX:MaxGCPauseMillis=100",
            "-XX:InitiatingHeapOccupancyPercent=40", "-XX:+UseShenandoahGC", "-Xmn512m"})
    public void customCollectorArgumentsWin(String argument) throws IOException {
        var command = new CommandBuilder().add(argument);
        assertEquals(GcStrategy.DEFAULT, GcStrategySupport.apply(command, new LaunchOptions.Builder().create()));
        assertEquals(List.of(argument), command.asList());
    }

    /// Heap capacity and unrelated VM/JIT parameters do not disable collector selection.
    @ParameterizedTest
    @ValueSource(strings = {"-Xmx6g", "-Xms1g", "-Xss1m", "-XX:MaxRAMPercentage=60",
            "-XX:ReservedCodeCacheSize=400M", "-Dexample=GC", "-XX:+UnlockExperimentalVMOptions"})
    public void unrelatedArgumentsDoNotOverrideStrategy(String argument) {
        assertFalse(GcStrategySupport.isGcArgument(argument));
    }

    /// GC parameters in an external argument file have the same priority as directly supplied options.
    @Test
    public void honorsExternalArgumentFiles(@TempDir Path directory) throws IOException {
        Path file = directory.resolve("JVM options.txt");
        Files.writeString(file, "# custom collector\n-XX:+UseParallelGC\n");
        var command = new CommandBuilder().addAllWithoutParsingAndReadExternal(List.of("@" + file));
        assertEquals(GcStrategy.DEFAULT, GcStrategySupport.apply(command, new LaunchOptions.Builder().create()));
        assertEquals(List.of("@" + file), command.asList());
    }

    /// Disabling generation or choosing unspecified does not invoke a runtime probe.
    @Test
    public void inactivePoliciesDoNotProbeOrGenerateArguments() throws IOException {
        for (LaunchOptions options : List.of(
                new LaunchOptions.Builder().setNoGeneratedJVMArgs(true).create(),
                new LaunchOptions.Builder().setNoGeneratedOptimizingJVMArgs(true).create(),
                new LaunchOptions.Builder().setGcStrategy(GcStrategy.DEFAULT).create())) {
            var command = new CommandBuilder();
            assertEquals(GcStrategy.DEFAULT, GcStrategySupport.apply(command, options));
            assertTrue(command.asList().isEmpty());
        }
        var probes = new AtomicInteger();
        GcStrategySupport.resolve(GcStrategy.DEFAULT, 21, true, ignored -> {
            probes.incrementAndGet();
            return true;
        });
        assertEquals(0, probes.get());
    }

    /// Direct callers receive the entire tuned G1 argument bundle and keep their heap settings.
    @Test
    public void appliesTunedG1DefaultsToSuppliedCommand() throws IOException {
        JavaRuntime runtime = java.util.Objects.requireNonNull(JavaRuntime.CURRENT_JAVA);
        var options = new LaunchOptions.Builder().setJava(runtime).setGcStrategy(GcStrategy.TUNED_G1).create();
        var command = new CommandBuilder().add("-Xmx6144m");

        assertEquals(GcStrategy.TUNED_G1, GcStrategySupport.apply(command, options));
        assertEquals(List.of("-Xmx6144m", "-XX:+UseG1GC", "-XX:G1MixedGCCountTarget=5",
                "-XX:G1NewSizePercent=20", "-XX:G1ReservePercent=20", "-XX:MaxGCPauseMillis=50",
                "-XX:G1HeapRegionSize=32m"), command.asList());
    }

    /// The generated launch command uses HMCL's tuning defaults for tuned G1 and preserves the configured heap.
    @ParameterizedTest
    @ValueSource(strings = {"TUNED_G1", "G1", "DEFAULT"})
    public void producesG1ArgumentsWithoutChangingMemory(GcStrategy strategy, @TempDir Path directory) throws IOException {
        var repository = new DefaultGameRepository(directory) {
            @Override
            protected DefaultGameRepositoryLayout createLayout(Path baseDirectory) {
                return new DefaultGameRepositoryLayout(baseDirectory);
            }

            @Override
            protected DefaultGameInstance createInstance(DefaultGameRepositorySnapshot snapshot, GameInstanceID id,
                                                         GameInstanceManifest manifest, @Nullable Path manifestFile) {
                return new DefaultGameInstance(snapshot, id, manifest, manifestFile) {
                    @Override
                    protected DefaultGameInstance withNewSnapshot(DefaultGameRepositorySnapshot newSnapshot) {
                        return createInstance(newSnapshot, id, manifest, manifestFile);
                    }

                    @Override
                    protected DefaultGameInstance withManifest(DefaultGameRepositorySnapshot newSnapshot, GameInstanceManifest newManifest) {
                        return createInstance(newSnapshot, id, newManifest, manifestFile);
                    }
                };
            }
        };
        var id = new GameInstanceID("gc-test");
        repository.save(new GameInstanceManifest(id).withMainClass("example.Main"));
        var instance = repository.getInstance(id);
        var manifest = instance.getResolvedManifest();
        Files.createFile(instance.getInstanceJarFile());
        Path assetIndex = instance.getLayout().getAssetIndexFile(manifest.getAssetIndex().getId());
        Files.createDirectories(assetIndex.getParent());
        Files.writeString(assetIndex, "{\"objects\":{}}");

        JavaRuntime runtime = java.util.Objects.requireNonNull(JavaRuntime.CURRENT_JAVA);
        var options = new LaunchOptions.Builder().setJava(runtime).setGcStrategy(strategy).setGameDir(directory)
                .setMinMemory(1024).setMaxMemory(6144).setWidth(854).setHeight(480).setUseCustomNatives(true).create();
        var auth = new AuthInfo("Player", UUID.randomUUID(), "", AuthInfo.USER_TYPE_LEGACY, "{}");
        boolean isWindows = SystemInfo.CURRENT_OS == OperatingSystem.WINDOWS;
        Path scriptFile = directory.resolve(isWindows ? "launch.bat" : "launch.sh");
        new DefaultLauncher(instance, manifest, auth, options, null, false).makeLaunchScript(scriptFile);

        String script = Files.readString(scriptFile, isWindows ? SystemInfo.NATIVE_CHARSET : StandardCharsets.UTF_8);
        assertEquals(strategy == GcStrategy.DEFAULT ? 0 : 1, script.split("-XX:\\+UseG1GC", -1).length - 1);
        for (String flag : List.of("G1MixedGCCountTarget=5", "G1NewSizePercent=20", "G1ReservePercent=20",
                "MaxGCPauseMillis=50", "G1HeapRegionSize=32m")) {
            assertEquals(strategy == GcStrategy.TUNED_G1, script.contains("-XX:" + flag), flag);
        }
        assertTrue(script.contains("-Xmx6144m"));
        assertTrue(script.contains("-Xms1024m"));
    }

    /// Capability detection must use the selected executable, never the launcher's own Java as a substitute.
    @Test
    public void probesSelectedExecutable(@TempDir Path directory) throws IOException {
        var options = new LaunchOptions.Builder()
                .setJava(java.util.Objects.requireNonNull(JavaRuntime.CURRENT_JAVA))
                .setJavaExecutable(directory.resolve("missing-java.exe"))
                .setGcStrategy(GcStrategy.G1).create();
        var command = new CommandBuilder();
        var failure = assertThrows(GcStrategyException.class, () -> GcStrategySupport.apply(command, options));
        assertEquals(GcStrategyException.Reason.DETECTION_FAILED, failure.getReason());
        assertTrue(command.asList().isEmpty());
    }
}
