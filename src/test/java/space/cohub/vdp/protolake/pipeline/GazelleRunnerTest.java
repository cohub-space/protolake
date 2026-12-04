package space.cohub.vdp.protolake.pipeline;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import protolake.v1.BuildOperationMetadata;
import protolake.v1.Lake;
import protolake.v1.PhaseStatus;
import space.cohub.vdp.protolake.util.gazelle.GazelleCommand;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static space.cohub.vdp.protolake.util.bazel.ForwardedRegistryTokens.NO_UPLOAD;

/**
 * The gazelle phase runs its two passes, standard Gazelle and protolake-gazelle, itself through
 * BazelCommand, and never the lake's {@code //tools:gazelle_wrapper}, whose own Bazel runs would
 * pass no option of ProtoLake's. Each pass builds a gazelle binary, so while a registry token is
 * forwarded each ends with the no-upload option and is reported (RF6), the fallback's runs
 * included; with neither token they pass as before.
 */
class GazelleRunnerTest {

    private static final String MARKER = "MARKER-9a3e07c2-registry-token";
    private static final String REPORT = "Remote cache upload of locally run results is off for this bazel ";
    private static final Lake LAKE = Lake.newBuilder().setName("lakes/lake").build();

    @TempDir
    Path base;

    private GazelleRunner runner(BazelBuildRunnerTest.RecordingBazel bazel, Map<String, String> environment)
            throws IOException {
        Files.createDirectories(base.resolve("lake"));
        Files.writeString(base.resolve("lake").resolve("BUILD.bazel"), "");
        GazelleRunner runner = new GazelleRunner();
        runner.bazelCommand = bazel;
        runner.basePath = base.toString();
        // The fallback's standard gazelle has its own test (GazelleCommandTest).
        runner.gazelleCommand = new GazelleCommand() {
            @Override
            public void run(Path workingDir) {
            }
        };
        bazel.inherit(environment);
        return runner;
    }

    @Test
    void theTwoPasses_runThroughBazelCommand_eachEndingWithTheNoUploadOption_whileATokenIsForwarded()
            throws IOException {
        for (Map<String, String> tokens : List.of(Map.of("REGISTRY_TOKEN", MARKER), Map.of("NPM_REGISTRY_TOKEN", ""),
                Map.of("REGISTRY_TOKEN", MARKER, "NPM_REGISTRY_TOKEN", MARKER))) {
            String why = tokens.keySet().toString();
            BazelBuildRunnerTest.RecordingBazel bazel = new BazelBuildRunnerTest.RecordingBazel();
            GazelleRunner runner = runner(bazel, tokens);
            BuildOperationMetadata[] result = new BuildOperationMetadata[1];

            List<String> lines = BazelBuildRunnerTest.logged(
                    () -> result[0] = runner.runForLake(LAKE, BuildOperationMetadata.getDefaultInstance()));

            // Exactly the two passes: no run of the wrapper, and no fallback.
            assertThat(bazel.commands).as(why).containsExactly(
                    List.of("run", "//:gazelle", NO_UPLOAD),
                    List.of("run", "//:gazelle-protolake", NO_UPLOAD));
            assertThat(result[0].getPhaseStatuses().getGazelle().getStatus()).as(why)
                    .isEqualTo(PhaseStatus.Status.SUCCEEDED);
            // One report per pass, the count E11 case 5 expects of the gazelle phase, by name only.
            assertThat(lines.stream().filter(line -> line.contains(REPORT)).toList()).as(why).hasSize(2)
                    .allSatisfy(line -> assertThat(line).startsWith("WARN").doesNotContain(MARKER));
        }
    }

    @Test
    void withNeitherToken_theTwoPassesRunAsBefore() throws IOException {
        BazelBuildRunnerTest.RecordingBazel bazel = new BazelBuildRunnerTest.RecordingBazel();
        GazelleRunner runner = runner(bazel, Map.of("MAVEN_REPO", "file:///m2"));

        List<String> lines = BazelBuildRunnerTest.logged(
                () -> runner.runForLake(LAKE, BuildOperationMetadata.getDefaultInstance()));

        assertThat(bazel.commands).containsExactly(List.of("run", "//:gazelle"), List.of("run", "//:gazelle-protolake"));
        assertThat(lines).noneMatch(line -> line.contains(REPORT));
    }

    @Test
    void theFallbacksRun_endsWithTheNoUploadOption_whileATokenIsForwarded() throws IOException {
        // The first pass fails: the fallback runs the standard gazelle, then protolake-gazelle.
        BazelBuildRunnerTest.RecordingBazel first = new BazelBuildRunnerTest.RecordingBazel();
        first.failingTarget = "//:gazelle";
        BuildOperationMetadata metadata = runner(first, Map.of("NPM_REGISTRY_TOKEN", MARKER))
                .runForLake(LAKE, BuildOperationMetadata.getDefaultInstance());
        assertThat(first.commands).containsExactly(
                List.of("run", "//:gazelle", NO_UPLOAD),
                List.of("run", "//:gazelle-protolake", NO_UPLOAD));
        assertThat(metadata.getPhaseStatuses().getGazelle().getStatus()).isEqualTo(PhaseStatus.Status.SUCCEEDED);

        // The second pass fails: the fallback runs protolake-gazelle once more.
        BazelBuildRunnerTest.RecordingBazel second = new BazelBuildRunnerTest.RecordingBazel();
        second.failingTarget = "//:gazelle-protolake";
        runner(second, Map.of("REGISTRY_TOKEN", MARKER)).runForLake(LAKE, BuildOperationMetadata.getDefaultInstance());
        assertThat(second.commands).containsExactly(
                List.of("run", "//:gazelle", NO_UPLOAD),
                List.of("run", "//:gazelle-protolake", NO_UPLOAD),
                List.of("run", "//:gazelle-protolake", NO_UPLOAD));

        BazelBuildRunnerTest.RecordingBazel without = new BazelBuildRunnerTest.RecordingBazel();
        without.failingTarget = "//:gazelle";
        runner(without, Map.of()).runForLake(LAKE, BuildOperationMetadata.getDefaultInstance());
        assertThat(without.commands).containsExactly(
                List.of("run", "//:gazelle"),
                List.of("run", "//:gazelle-protolake"));
    }
}
