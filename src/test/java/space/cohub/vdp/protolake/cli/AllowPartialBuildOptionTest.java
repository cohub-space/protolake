package space.cohub.vdp.protolake.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import picocli.CommandLine;
import protolake.v1.Bundle;
import protolake.v1.Lake;
import space.cohub.vdp.protolake.pipeline.BuildPipelineFixture;
import space.cohub.vdp.protolake.util.bazel.BazelCommand;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.only;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AllowPartialBuildOptionTest {
    @TempDir
    Path root;

    @Test
    void buildAndPublishRequireTheOptionForPartialResultsInEitherScope() throws Exception {
        Lake lake = Lake.newBuilder().setName("lakes/lake").build();
        Bundle bundle = Bundle.newBuilder().setName("lakes/lake/bundles/api").build();
        LakeResolver resolver = mock(LakeResolver.class);
        when(resolver.resolveLake(root)).thenReturn(lake);
        when(resolver.findBundles(root, lake)).thenReturn(List.of(bundle));
        when(resolver.findBundle(root, lake, "api")).thenReturn(bundle);

        for (List<String> command : List.of(List.of("build"), List.of("build", "--install-local"),
                List.of("publish"))) {
            for (boolean scoped : List.of(false, true)) {
                String target = scoped ? "//api/..." : "//...";
                int exit = scoped ? 1 : 0;
                String output = scoped ? "ERROR: compile failed\nBuild succeeded for 1 target"
                    : "ERROR: Failed to load package, for api, skipping: absent";
                BazelCommand bazel = mock(BazelCommand.class);
                var pipeline = BuildPipelineFixture.withResult(root, bazel, exit, output);
                BuildCommand build = new BuildCommand();
                PublishCommand publish = new PublishCommand();
                build.lakeResolver = resolver;
                publish.lakeResolver = resolver;
                build.buildOrchestrator = pipeline;
                publish.buildOrchestrator = pipeline;
                CommandLine cli = new CommandLine(new CliCommandRunner.ProtolakeCli())
                    .addSubcommand("build", build).addSubcommand("publish", publish)
                    .setErr(new PrintWriter(new StringWriter()));
                List<String> args = new ArrayList<>(command);
                args.addAll(List.of("--lake-path", root.toString()));
                if (scoped) {
                    args.addAll(List.of("--bundle", "api"));
                }

                Runnable parsed = (Runnable) cli.parseArgs(args.toArray(String[]::new)).subcommand()
                    .commandSpec().userObject();
                assertThatThrownBy(parsed::run).isInstanceOf(CommandLine.ExecutionException.class)
                    .hasMessageContaining(target)
                    .hasMessageEndingWith("\nFix the problem Bazel reported and run the build again. "
                        + "To accept this partial result on the CLI, rerun the same protolakew build or protolakew "
                        + "publish command with --allow-partial-build added. gRPC builds have no such option.")
                    .hasMessageNotContaining("Fix the Bazel failure");
                assertThat(cli.execute(args.toArray(String[]::new))).isEqualTo(1);
                clearInvocations(bazel);
                args.add("--allow-partial-build");
                assertThat(cli.execute(args.toArray(String[]::new))).isZero();
                var buildArgs = ArgumentCaptor.forClass(String[].class);
                verify(bazel, only()).runWithResult(any(), buildArgs.capture());
                assertThat(buildArgs.getValue()).endsWith("--", target);
            }
        }
    }
}
