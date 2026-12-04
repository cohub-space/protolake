package space.cohub.vdp.protolake.pipeline;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import protolake.v1.BuildOperationMetadata;
import protolake.v1.InstallLocalConfig;
import protolake.v1.Lake;
import protolake.v1.PhaseStatus;
import protolake.v1.TargetBuildInfo;
import space.cohub.vdp.protolake.operation.InMemoryOperationManager;
import space.cohub.vdp.protolake.util.bazel.BazelCommand;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static space.cohub.vdp.protolake.pipeline.BazelBuildRunner.checkBuildResult;

class LakeBuildResultTest {
    private static final String TARGET = "//cohub/...";
    private static final String SKIP = "(12:07:31) ERROR: Failed to list directory contents, for cohub/build, skipping: "
        + "/proto-lake/cohub-protolake/cohub/build (No such file or directory)";
    private static final String PATH_AND_REASON = "cohub/build: /proto-lake/cohub-protolake/cohub/build (No such file or directory)";
    private static final String PARTIAL_WARNING = "Partial build success for target //cohub/... (exit code 1). "
        + "Some targets failed but build continued with --keep_going.";
    private static final String SYMLINK_SKIP = "ERROR: Infinite symlink expansion, for cohub/x/loop, skipping: "
        + "Infinite symlink expansion";
    private static final String ADD_THE_OPTION = "Fix the problem Bazel reported and run the build again. "
        + "To accept this partial result on the CLI, rerun the same protolakew build or protolakew publish "
        + "command with --allow-partial-build added. gRPC builds have no such option.";
    private static final String FIX_THE_FAILURE = "Fix the Bazel failure and retry. Bazel did not report partial "
        + "success, so the CLI option --allow-partial-build does not apply.";

    @Test
    void successfulBuildIgnoresLinesOutsideTheSkipForm() throws IOException {
        String output = String.join("\r\n",
            "INFO: Build completed successfully", "action output: " + SKIP, "WARNING: " + SKIP,
            "INFO: " + SKIP, "ERROR: while compiling: " + SKIP, "ERROR: skipping a step",
            SKIP.replace("ERROR: ", "ERROR:\t"), SKIP.replace(", for ", ", for\u00a0"),
            SKIP.replace("ERROR: ", "error: "), SKIP.replace("cohub/build, skipping:", ", skipping:"),
            "ERROR: Failed to load package, for path, skipping: ",
            "WARNING: " + SYMLINK_SKIP.substring("ERROR: ".length()), "action output: " + SYMLINK_SKIP,
            "ERROR: Infinite symlink expansion detected, for cohub/x/loop, skipping: it",
            "ERROR: Infinite symlink expansion");
        assertThat(checkBuildResult(TARGET, 0, output, false)).isEmpty();
    }

    @Test
    void eachPartialSuccessMarkerNeedsTheCliOptIn() throws IOException {
        String error = "(12:07:31) ERROR: //cohub/a:compile failed";
        for (String marker : List.of("Build succeeded for 177 of 180 targets",
                "command succeeded, but there were errors parsing the target pattern")) {
            String output = marker + "\n" + error + "\nINFO: timing";
            IOException refusal = refusal(1, output, false);
            assertThat(refusal.getMessage()).contains(TARGET, "exited with code 1", error)
                .endsWith("\n" + ADD_THE_OPTION).doesNotContain("INFO: timing", "Fix the Bazel failure");
            assertThat(refusal.getCause()).hasMessage(output);
            assertThat(checkBuildResult(TARGET, 1, output, true)).containsExactly(PARTIAL_WARNING);
        }
    }

    @Test
    void failureWithoutMarkerStillRequiresARepairEvenWithTheOption() {
        for (boolean allow : List.of(false, true)) {
            assertThat(refusal(3, "ERROR: broken build", allow).getMessage()).contains(
                TARGET, "exited with code 3", "ERROR: broken build", "Fix the Bazel failure",
                "--allow-partial-build does not apply")
                .endsWith("\n" + FIX_THE_FAILURE).doesNotContain("To accept this partial result");
        }
    }

    @Test
    void skippedPackagesNameEveryPathAndReasonEvenWhenBazelExitsZero() throws IOException {
        String output = String.join("\r\n", SKIP,
            "ERROR: Failed to get information about path, for cohub/one two, skipping: permission denied",
            "\u001b[31mERROR: \u001b[0mFailed to load package, for cohub/three, skipping: load failed");
        String skipped = "Bazel skipped packages for target " + TARGET + ":\n" + PATH_AND_REASON
            + "\ncohub/one two: permission denied\ncohub/three: load failed";
        assertThat(refusal(0, output, false).getMessage()).contains("exited with code 0", skipped)
            .endsWith("\n" + ADD_THE_OPTION).doesNotContain("Fix the Bazel failure");
        assertThat(checkBuildResult(TARGET, 0, output, true)).containsExactly(skipped);
        String withMarker = output + "\nBuild succeeded for 1 target";
        assertThat(refusal(1, withMarker, false).getMessage()).contains("exited with code 1", skipped)
            .endsWith("\n" + ADD_THE_OPTION).doesNotContain("Fix the Bazel failure");
        assertThat(checkBuildResult(TARGET, 1, withMarker, true)).containsExactly(PARTIAL_WARNING, skipped);
        assertThat(refusal(1, output, true).getMessage()).contains(skipped, "Fix the Bazel failure")
            .endsWith("\n" + FIX_THE_FAILURE).doesNotContain("To accept this partial result");
    }

    @Test
    void infiniteSymlinkExpansionSkipIsRefusedByDefaultAndAcceptedWithTheOption() throws IOException {
        String skipped = "Bazel skipped packages for target " + TARGET + ":\n"
            + "cohub/x/loop: Infinite symlink expansion";
        for (String line : List.of(SYMLINK_SKIP, "(12:07:31) " + SYMLINK_SKIP)) {
            assertThat(refusal(0, line, false)).as(line).hasMessageContainingAll("exited with code 0", skipped)
                .hasMessageEndingWith("\n" + ADD_THE_OPTION).hasMessageNotContaining("Fix the Bazel failure");
            assertThat(checkBuildResult(TARGET, 0, line, true)).containsExactly(skipped);
        }
    }

    @Test
    void nonZeroExitBoundsTheErrorExcerptAndKeepsSkipsBeyondIt() {
        String output = IntStream.rangeClosed(1, 12).mapToObj(i -> "ERROR: failure #" + i)
            .collect(Collectors.joining("\r\n")) + "\r\n" + SKIP;
        String message = refusal(1, output, false).getMessage();
        assertThat(message).contains("ERROR: failure #1\n", "ERROR: failure #5\n",
            "Additional Bazel ERROR lines omitted: 8", PATH_AND_REASON)
            .doesNotContain("ERROR: failure #6", "ERROR: failure #12");
    }

    @Test
    void generatedBuildsRespectExitCodeSkipFormAndOptIn() {
        Random random = new Random(1129);
        List<String> fragments = List.of("Build succeeded for 1 target", "command succeeded", SKIP,
            "ERROR: Failed to load package, for a, skipping: absent", SYMLINK_SKIP, "action: " + SKIP,
            "WARNING: skipping: absent", "ERROR: unrelated failure", "INFO: complete");
        for (int sample = 0; sample < 200; sample++) {
            List<String> lines = new ArrayList<>();
            boolean marker = false;
            boolean skip = false;
            int length = random.nextInt(12);
            for (int i = 0; i < length; i++) {
                int kind = random.nextInt(fragments.size());
                marker |= kind == 0 || kind == 1;
                skip |= kind == 2 || kind == 3 || kind == 4;
                lines.add(fragments.get(kind));
            }
            String output = String.join("\n", lines);
            for (int exit : List.of(0, 1, 3, 37)) {
                boolean strict = refusal(exit, output, false) == null;
                boolean tolerant = refusal(exit, output, true) == null;
                assertThat(strict).as("default, exit %d, %s", exit, lines).isEqualTo(exit == 0 && !skip);
                assertThat(tolerant).as("opt-in, exit %d, %s", exit, lines).isEqualTo(exit == 0 || marker);
                if (strict) {
                    assertThat(tolerant).as("opt-in must accept default success, %s", lines).isTrue();
                }
            }
        }
    }

    @Test
    void grpcBuildStoresTheRefusalInItsFailedPhaseAndTarget(@TempDir Path root) throws Exception {
        var pipeline = BuildPipelineFixture.withResult(root, mock(BazelCommand.class), 0, SKIP);
        pipeline.operationManager = mock(InMemoryOperationManager.class);
        when(pipeline.operationManager.get("operation")).thenReturn(BuildOperationMetadata.getDefaultInstance());
        Lake lake = Lake.newBuilder().setName("lakes/lake").build();

        IOException failure = catchThrowableOfType(() -> pipeline.buildTarget(lake, "lake", false,
            InstallLocalConfig.getDefaultInstance(), "operation", null), IOException.class);

        assertThat(failure).hasMessageContaining(PATH_AND_REASON);
        verify(pipeline.operationManager).updateMetadata(eq("operation"), argThat(metadata -> {
            var phase = metadata.getPhaseStatuses().getBuild();
            var target = metadata.getTargetBuildsMap().get("//...");
            return phase.getStatus() == PhaseStatus.Status.FAILED && phase.getErrorMessage().equals(failure.getMessage())
                && target != null && target.getStatus() == TargetBuildInfo.Status.FAILED
                && target.getErrorMessage().equals(failure.getMessage());
        }));
    }

    private static IOException refusal(int exit, String output, boolean allow) {
        return catchThrowableOfType(() -> checkBuildResult(TARGET, exit, output, allow), IOException.class);
    }
}
