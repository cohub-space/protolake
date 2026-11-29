package space.cohub.vdp.protolake.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;
import protolake.v1.Bundle;
import protolake.v1.Lake;
import space.cohub.vdp.protolake.pipeline.BuildPipelineFixture;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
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

        for (String command : List.of("build", "publish")) {
            for (boolean scoped : List.of(false, true)) {
                int exit = scoped ? 1 : 0;
                String output = scoped ? "ERROR: compile failed\nBuild succeeded for 1 target"
                    : "ERROR: Failed to load package, for api, skipping: absent";
                var pipeline = BuildPipelineFixture.withResult(root, exit, output);
                BuildCommand build = new BuildCommand();
                PublishCommand publish = new PublishCommand();
                build.lakeResolver = resolver;
                publish.lakeResolver = resolver;
                build.buildOrchestrator = pipeline;
                publish.buildOrchestrator = pipeline;
                CommandLine cli = new CommandLine(new CliCommandRunner.ProtolakeCli())
                    .addSubcommand("build", build).addSubcommand("publish", publish)
                    .setErr(new PrintWriter(new StringWriter()));
                List<String> args = new ArrayList<>(List.of(command, "--lake-path", root.toString()));
                if (scoped) {
                    args.addAll(List.of("--bundle", "api"));
                }

                Runnable parsed = (Runnable) cli.parseArgs(args.toArray(String[]::new)).subcommand()
                    .commandSpec().userObject();
                assertThatThrownBy(parsed::run).isInstanceOf(CommandLine.ExecutionException.class)
                    .hasMessageContaining(scoped ? "//api/..." : "//...")
                    .hasMessageEndingWith("\nTo accept this build result, run protolakew build or protolakew "
                        + "publish with --allow-partial-build. The option exists only on the CLI.")
                    .hasMessageNotContaining("Fix the Bazel failure");
                assertThat(cli.execute(args.toArray(String[]::new))).isEqualTo(1);
                args.add("--allow-partial-build");
                assertThat(cli.execute(args.toArray(String[]::new))).isZero();
            }
        }
    }
}
