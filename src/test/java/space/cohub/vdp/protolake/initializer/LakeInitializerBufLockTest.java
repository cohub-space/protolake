package space.cohub.vdp.protolake.initializer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import protolake.v1.Lake;
import protolake.v1.LakeConfig;
import space.cohub.vdp.protolake.pipeline.BufLock;
import space.cohub.vdp.protolake.util.git.GitCommand;
import space.cohub.vdp.protolake.util.template.TemplateEngine;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Lake creation (CLI init, gRPC CreateLake) writes the lake's first buf.lock
 * with one buf dep update, after buf.yaml is rendered and before the first
 * commit, so that commit holds it; a failed update fails the creation and
 * removes the lake. Plain JUnit; hand-written collaborators stand in for git,
 * the templates, the workspace render and the update.
 */
class LakeInitializerBufLockTest {

    private static final String UPDATE_FAILURE = "Failed to initialize lake: Could not resolve buf.yaml's deps"
            + " to write the first buf.lock. buf dep update failed with exit code 1: Failure: could not reach buf.build\n";
    private static final String RETRY = " Retry lake creation after correcting the cause above, with access to"
            + " the deps' registry (buf.build for the default deps).";

    @TempDir
    Path base;

    private final List<String> steps = new ArrayList<>();
    private boolean updateFails;
    private boolean stuck;

    @Test
    void creationRunsOneUpdate_afterBufYaml_beforeTheFirstCommit_whichHoldsBufLock() throws IOException {
        Lake lake = initializer().initializeLake("demo", "Demo", "", LakeConfig.getDefaultInstance(), "");

        assertThat(steps).containsExactly(
                "git init", "git config user.name", "git config user.email",
                "render buf.yaml",
                "buf dep update in " + base.resolve("demo") + ", buf.yaml present",
                "git add all, buf.lock present",
                "git commit Initialize ProtoLake: demo");
        assertThat(lake.getName()).isEqualTo("lakes/demo");
    }

    @Test
    void aFailedUpdate_failsTheCreationWithBufsOutput_andRemovesTheLake() throws IOException {
        updateFails = true;

        assertThatThrownBy(() -> initializer().initializeLake("demo", "Demo", "", LakeConfig.getDefaultInstance(), ""))
                .isInstanceOf(IOException.class)
                .hasMessage(UPDATE_FAILURE + "The new lake directory was removed." + RETRY);
        assertThat(steps).noneMatch(step -> step.startsWith("git add") || step.startsWith("git commit"));
        assertThat(base.resolve("demo")).doesNotExist();

        updateFails = false;
        initializer().initializeLake("demo", "Demo", "", LakeConfig.getDefaultInstance(), "");
        assertThat(base.resolve("demo/buf.lock")).isRegularFile();
    }

    @Test
    void aCleanupThatCannotRemoveTheLake_neverReplacesTheUpdatesFailure() throws IOException {
        updateFails = true;
        stuck = true;

        try {
            var failure = assertThatThrownBy(() -> initializer().initializeLake(
                    "demo", "Demo", "", LakeConfig.getDefaultInstance(), ""));
            Path lake = base.resolve("demo");
            if (Files.notExists(lake)) {
                System.out.println("Cleanup removed the read-only fixture; no files remained to report.");
                failure.isInstanceOf(IOException.class)
                        .hasMessage(UPDATE_FAILURE + "The new lake directory was removed." + RETRY);
            } else {
                failure.isInstanceOf(IOException.class).hasMessage(
                        UPDATE_FAILURE + "Check " + lake + " for files left by this attempt." + RETRY);
            }
            assertThat(steps).noneMatch(step -> step.startsWith("git add") || step.startsWith("git commit"));
        } finally {
            Path dir = base.resolve("demo/stuck");
            if (Files.exists(dir)) {
                assertThat(dir.toFile().setWritable(true)).isTrue();
            }
        }
    }

    private LakeInitializer initializer() {
        LakeInitializer initializer = new LakeInitializer();
        initializer.basePath = base.toString();
        initializer.gitUserName = "t";
        initializer.gitUserEmail = "t@example.com";
        initializer.gitCommand = new GitCommand() {
            @Override
            public void init(Path directory) {
                steps.add("git init");
            }

            @Override
            public void config(Path directory, String key, String value) {
                steps.add("git config " + key);
            }

            @Override
            public void addAll(Path directory) {
                steps.add("git add all, buf.lock " + presence(directory.resolve("buf.lock")));
            }

            @Override
            public void commit(Path directory, String message) {
                steps.add("git commit " + message);
            }
        };
        initializer.templateEngine = new TemplateEngine() {
            @Override
            public void renderToFile(String templatePath, Map<String, Object> context, Path outputPath)
                    throws IOException {
                Files.createDirectories(outputPath.getParent());
                Files.writeString(outputPath, templatePath);
            }
        };
        initializer.workspaceInitializer = new WorkspaceInitializer() {
            @Override
            public void initializeWorkspace(Lake lake) throws IOException {
                steps.add("render buf.yaml");
                Files.writeString(base.resolve("demo/buf.yaml"),
                        "version: v1\ndeps:\n  - buf.build/googleapis/googleapis\n");
            }
        };
        initializer.bufLock = new BufLock() {
            @Override
            public Set<String> update(Path lake) throws IOException {
                steps.add("buf dep update in " + lake + ", buf.yaml " + presence(lake.resolve("buf.yaml")));
                if (stuck) {
                    Path dir = Files.createDirectories(lake.resolve("stuck"));
                    Files.writeString(dir.resolve("file"), "x");
                    assertThat(dir.toFile().setWritable(false)).isTrue();
                }
                if (updateFails) {
                    throw new IOException("buf dep update failed with exit code 1: Failure: could not reach buf.build");
                }
                Files.writeString(lake.resolve("buf.lock"), "version: v1\ndeps:\n  - remote: buf.build\n"
                        + "    owner: googleapis\n    repository: googleapis\n");
                return Set.of("buf.build/googleapis/googleapis");
            }
        };
        return initializer;
    }

    private static String presence(Path file) {
        return Files.isRegularFile(file) ? "present" : "absent";
    }
}
