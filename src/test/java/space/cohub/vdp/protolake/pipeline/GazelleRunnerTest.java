package space.cohub.vdp.protolake.pipeline;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import protolake.v1.BuildOperationMetadata;
import protolake.v1.Lake;
import space.cohub.vdp.protolake.util.gazelle.GazelleCommand;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static space.cohub.vdp.protolake.util.bazel.ForwardedRegistryTokens.NO_UPLOAD;

/**
 * The gazelle phase's {@code bazel run}s build the gazelle binaries, so while a registry token is
 * forwarded each ends with the no-upload option (RF6), the fallback's runs included; with neither
 * token they pass as before.
 */
class GazelleRunnerTest {

    private static final String MARKER = "MARKER-9a3e07c2-registry-token";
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
    void theWrapperRun_endsWithTheNoUploadOption_whileATokenIsForwarded() throws IOException {
        for (Map<String, String> tokens : List.of(Map.of("REGISTRY_TOKEN", MARKER), Map.of("NPM_REGISTRY_TOKEN", ""))) {
            BazelBuildRunnerTest.RecordingBazel bazel = new BazelBuildRunnerTest.RecordingBazel();
            runner(bazel, tokens).runForLake(LAKE, BuildOperationMetadata.getDefaultInstance());
            assertThat(bazel.commands).as(tokens.keySet().toString())
                    .containsExactly(List.of("run", "//tools:gazelle_wrapper", NO_UPLOAD));
        }

        BazelBuildRunnerTest.RecordingBazel bazel = new BazelBuildRunnerTest.RecordingBazel();
        runner(bazel, Map.of("MAVEN_REPO", "file:///m2")).runForLake(LAKE, BuildOperationMetadata.getDefaultInstance());
        assertThat(bazel.commands).containsExactly(List.of("run", "//tools:gazelle_wrapper"));
    }

    @Test
    void theFallbacksRun_endsWithTheNoUploadOption_whileATokenIsForwarded() throws IOException {
        BazelBuildRunnerTest.RecordingBazel bazel = new BazelBuildRunnerTest.RecordingBazel();
        bazel.failingTarget = "//tools:gazelle_wrapper";
        runner(bazel, Map.of("NPM_REGISTRY_TOKEN", MARKER)).runForLake(LAKE, BuildOperationMetadata.getDefaultInstance());
        assertThat(bazel.commands).containsExactly(
                List.of("run", "//tools:gazelle_wrapper", NO_UPLOAD),
                List.of("run", "//:gazelle-protolake", NO_UPLOAD));

        BazelBuildRunnerTest.RecordingBazel without = new BazelBuildRunnerTest.RecordingBazel();
        without.failingTarget = "//tools:gazelle_wrapper";
        runner(without, Map.of()).runForLake(LAKE, BuildOperationMetadata.getDefaultInstance());
        assertThat(without.commands).containsExactly(
                List.of("run", "//tools:gazelle_wrapper"),
                List.of("run", "//:gazelle-protolake"));
    }
}
