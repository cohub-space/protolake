package space.cohub.vdp.protolake.pipeline;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import protolake.v1.BuildOperationMetadata;
import space.cohub.vdp.protolake.util.bazel.BazelCommand;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Maven publish-target selection by mode: local installs run the {@code _local}
 * twin ({@code <version>-local} coordinates) so they can never squat the
 * release coordinates; remote registries run the plain target. And what a
 * build passes Bazel for PROTOLAKE_BAZEL_CONFIG, with the lines it logs.
 */
class BazelBuildRunnerTest {

    private static final String MARKER = "MARKER-2b81d6f0-registry-token";

    @TempDir
    Path dir;

    /** Records each command instead of running Bazel, and answers as a build that succeeded. */
    static final class RecordingBazel extends BazelCommand {
        final List<List<String>> commands = new ArrayList<>();

        @Override
        public CommandResult runWithResult(Path workingDir, String... args) {
            commands.add(List.of(args));
            return new CommandResult("INFO: Build completed successfully", 0);
        }

        @Override
        public String runWithOutput(Path workingDir, String... args) {
            commands.add(List.of(args));
            return "/home/protolake/.cache/bazel/execroot/_main/bazel-out/k8-fastbuild/bin\n";
        }
    }

    /** Every line logged under ProtoLake's loggers while it runs, with its parameters. */
    static final class Capture extends Handler {
        final List<String> lines = new CopyOnWriteArrayList<>();

        @Override
        public void publish(LogRecord record) {
            lines.add(record.getLevel() + " " + record.getMessage()
                    + (record.getParameters() == null ? "" : " " + Arrays.toString(record.getParameters())));
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    }

    interface Build {
        void run() throws IOException;
    }

    static List<String> logged(Build build) throws IOException {
        Logger logger = Logger.getLogger("space.cohub.vdp.protolake");
        Level before = logger.getLevel();
        Capture capture = new Capture();
        capture.setLevel(Level.ALL);
        logger.setLevel(Level.ALL);
        logger.addHandler(capture);
        try {
            build.run();
        } finally {
            logger.removeHandler(capture);
            logger.setLevel(before);
        }
        return capture.lines;
    }

    private Path lake(String bucket) throws IOException {
        Path lake = Files.createTempDirectory(dir, "lake");
        Files.writeString(lake.resolve(".bazelrc"), BazelConfigSelectionTest.BAZELRC);
        Files.writeString(lake.resolve(".bazelrc.cohub-cache"), BazelConfigSelectionTest.rendered(bucket));
        return lake;
    }

    private static BazelBuildRunner runner(RecordingBazel bazel, Map<String, String> environment) {
        BazelBuildRunner runner = new BazelBuildRunner();
        runner.bazelCommand = bazel;
        runner.defaultBazelOptions = "--jobs=4";
        runner.environment = environment;
        return runner;
    }

    @Test
    void aBuildThatCarriesARegistryToken_neverWrites_andNoLogLineOrArgumentHoldsTheToken() throws IOException {
        Path lake = lake("b-cache");
        RecordingBazel bazel = new RecordingBazel();
        BazelBuildRunner runner = runner(bazel, Map.of("PROTOLAKE_BAZEL_CONFIG", "cohub-cache-write@b-cache",
                "REGISTRY_TOKEN", MARKER, "NPM_REGISTRY_TOKEN", MARKER));

        List<String> lines = logged(() -> {
            runner.buildTarget(lake, ".", BuildOperationMetadata.getDefaultInstance());
            runner.bazelBin(lake, BuildOperationMetadata.getDefaultInstance());
            runner.buildAspect(lake, "//tools:aspect.bzl%api", "api", List.of("//b:b"),
                    BuildOperationMetadata.getDefaultInstance());
        });

        assertThat(bazel.commands).hasSize(3).allSatisfy(command -> assertThat(command)
                .contains("--config=cohub-cache", "--remote_cache=https://storage.googleapis.com/b-cache")
                .doesNotContain("--config=cohub-cache-write"));
        assertThat(lines).anyMatch(line -> line.startsWith("WARN")
                && line.contains("REGISTRY_TOKEN and NPM_REGISTRY_TOKEN are set")
                && line.contains("passing cohub-cache, which only reads"));
        assertThat(lines).isNotEmpty().noneMatch(line -> line.contains(MARKER));
        assertThat(bazel.commands).allSatisfy(command -> assertThat(String.join(" ", command)).doesNotContain(MARKER));
    }

    @Test
    void aNamedSelection_isPassedWithItsAddressRightAfterIt_beforeTheTargets() throws IOException {
        Path lake = lake("b-cache");
        RecordingBazel bazel = new RecordingBazel();
        BazelBuildRunner runner = runner(bazel, Map.of("PROTOLAKE_BAZEL_CONFIG", "cohub-cache-write@b-cache"));

        List<String> lines = logged(() -> runner.buildTarget(lake, ".", BuildOperationMetadata.getDefaultInstance()));

        List<String> command = bazel.commands.get(0);
        int config = command.indexOf("--config=cohub-cache-write");
        assertThat(config).isPositive();
        assertThat(command.get(config + 1)).isEqualTo("--remote_cache=https://storage.googleapis.com/b-cache");
        assertThat(command.indexOf("--")).isGreaterThan(config + 1);
        assertThat(lines).noneMatch(line -> line.startsWith("WARN"));
    }

    @Test
    void aConfigurationTheLakeDoesNotDefine_isLeftOut_andTheBuildGoesOnWithItsWarning() throws IOException {
        Path lake = lake("b-cache");
        Files.writeString(lake.resolve(".bazelrc.remote-cache"), "# Remote cache is not configured.\n");
        for (String selection : List.of("ci", "cohub-cache-write@other-cache")) {
            RecordingBazel bazel = new RecordingBazel();
            BazelBuildRunner runner = runner(bazel, Map.of("PROTOLAKE_BAZEL_CONFIG", selection));

            List<String> lines = logged(() -> assertThat(runner.buildTarget(lake, ".",
                    BuildOperationMetadata.getDefaultInstance()).getPhaseStatuses().getBuild().getStatus())
                    .hasToString("SUCCEEDED"));

            assertThat(bazel.commands.get(0)).as(selection).noneMatch(arg -> arg.startsWith("--config")
                    || arg.startsWith("--remote_cache"));
            assertThat(lines).as(selection).anyMatch(line -> line.startsWith("WARN")
                    && line.contains("PROTOLAKE_BAZEL_CONFIG=" + selection + ": building without"));
        }
    }

    private static final String MAVEN = "//cohub/vdp:publish_vdp_to_maven";
    private static final String MAVEN_LOCAL = "//cohub/vdp:publish_vdp_to_maven_local";
    private static final String PYPI = "//cohub/vdp:publish_vdp_to_pypi";
    private static final String NPM = "//cohub/vdp:publish_vdp_to_npm";

    @Test
    void localMode_picksLocalTwin_dropsReleaseTarget() {
        List<String> selected = BazelBuildRunner.selectMavenTargetsForMode(
                List.of(MAVEN, MAVEN_LOCAL, PYPI, NPM), "/home/protolake/.m2/repository");

        assertThat(selected).containsExactly(MAVEN_LOCAL, PYPI, NPM);
    }

    @Test
    void localMode_fileScheme_picksLocalTwin() {
        List<String> selected = BazelBuildRunner.selectMavenTargetsForMode(
                List.of(MAVEN, MAVEN_LOCAL), "file:///home/protolake/.m2/repository");

        assertThat(selected).containsExactly(MAVEN_LOCAL);
    }

    @Test
    void remoteMode_picksReleaseTarget_dropsLocalTwin() {
        List<String> selected = BazelBuildRunner.selectMavenTargetsForMode(
                List.of(MAVEN, MAVEN_LOCAL, PYPI), "https://us-maven.pkg.dev/x/y");

        assertThat(selected).containsExactly(MAVEN, PYPI);
    }

    @Test
    void localMode_lakeWithoutLocalTwin_fallsBackToReleaseTarget() {
        // Lakes generated before the _local twin existed: publish something
        // (with a warning) rather than nothing.
        List<String> selected = BazelBuildRunner.selectMavenTargetsForMode(
                List.of(MAVEN, PYPI), null);

        assertThat(selected).containsExactly(MAVEN, PYPI);
    }

    @Test
    void bazelBinFrom_takesThePathAfterWarningsThatQuotePaths() {
        String output = """
                (02:01:15) WARNING: /proto-lake/lake/BUILD.bazel:94:19: target is deprecated
                Starting local Bazel server and connecting to it...
                /home/protolake/.cache/bazel/execroot/_main/bazel-out/aarch64-fastbuild/bin
                """;

        assertThat(BazelBuildRunner.bazelBinFrom(output))
                .contains(Path.of("/home/protolake/.cache/bazel/execroot/_main/bazel-out/aarch64-fastbuild/bin"));
        assertThat(BazelBuildRunner.bazelBinFrom("ERROR: no MODULE.bazel\n")).isEmpty();
    }

    @Test
    void nonMavenTargets_passThroughUnchanged_bothModes() {
        assertThat(BazelBuildRunner.selectMavenTargetsForMode(List.of(PYPI, NPM), null))
                .containsExactly(PYPI, NPM);
        assertThat(BazelBuildRunner.selectMavenTargetsForMode(List.of(PYPI, NPM), "https://r"))
                .containsExactly(PYPI, NPM);
    }
}
