package space.cohub.vdp.protolake.initializer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import protolake.v1.Lake;
import protolake.v1.LakeConfig;
import space.cohub.vdp.protolake.pipeline.BufLocks;
import space.cohub.vdp.protolake.util.buf.BufCommand;
import space.cohub.vdp.protolake.util.git.GitCommand;
import space.cohub.vdp.protolake.util.template.TemplateEngine;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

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

    private static final String UPDATE_FAILURE = "Failed to initialize lake: First buf.lock update failed. "
            + "java.io.IOException: buf dep update failed with exit code 1: Failure: could not reach buf.build\n"
            + "If the registry was unavailable, restore access to the deps' registry (buf.build for the default deps).\n";
    private static final String FIRST_LOCK = "version: v1\ndeps:\n"
            + "  - remote: buf.build\n    owner: googleapis\n    repository: googleapis\n"
            + "    commit: c17df5b2beca46928cc87d5656bd5343\n"
            + "  - remote: buf.build\n    owner: bufbuild\n    repository: protovalidate\n"
            + "    commit: 511051f7f4374c3ca873b53ae68a9288\n";
    private static final String RETRY = " Retry lake creation after correcting the cause above.";

    @TempDir
    Path base;

    private final List<String> steps = new ArrayList<>();
    private boolean updateFails;
    private boolean blockOriginalRestore;
    private boolean stuck;
    private boolean cleanupFails;
    private boolean keepTempEntry;
    private String gitFailure;
    private String expectedLock = FIRST_LOCK;
    private String updateProto;
    private String module = ".";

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
        assertThat(updateProto).contains("import public \"google/api/annotations.proto\";",
                "import public \"buf/validate/validate.proto\";");
        assertThat(Files.readString(base.resolve("demo/buf.lock"))).isEqualTo(FIRST_LOCK);
    }

    @Test
    void anExistingBufConfigKeepsItsOwnDependencies() throws IOException {
        Path lake = Files.createDirectories(base.resolve("demo"));
        String config = "version: v1\n";
        Files.writeString(lake.resolve("buf.yaml"), config);
        expectedLock = "version: v1\n";

        initializer().initializeLake("demo", "Demo", "", LakeConfig.getDefaultInstance(), "");
        assertThat(Files.readString(lake.resolve("buf.yaml"))).isEqualTo(config);
        assertThat(updateProto).isEqualTo("syntax = \"proto3\";\n");
        assertNoProto(lake);
    }

    @Test
    void failedUpdatePreservesAnExistingNestedModuleAndCanBeRetried() throws IOException {
        Path lake = Files.createDirectory(base.resolve("demo"));
        module = "api";
        Path api = Files.createDirectory(lake.resolve(module));
        String config = "version: v2\nmodules:\n  - path: api\n";
        Files.writeString(lake.resolve("buf.yaml"), config);
        Files.writeString(api.resolve("notes"), "keep these bytes");
        expectedLock = "version: v2\n";
        updateFails = true;
        assertThatThrownBy(() -> initializer().initializeLake("demo", "Demo", "", LakeConfig.getDefaultInstance(), ""))
                .hasMessageContaining("First buf.lock update failed").hasMessageContaining("Original files remain");
        assertThat(lake.resolve("lake.yaml")).doesNotExist();
        assertThat(Files.readString(lake.resolve("buf.yaml"))).isEqualTo(config);
        assertThat(Files.readString(api.resolve("notes"))).isEqualTo("keep these bytes");
        assertNoProto(lake);
        updateFails = false;
        initializer().initializeLake("demo", "Demo", "", LakeConfig.getDefaultInstance(), "");
        assertThat(steps).contains("git commit Initialize ProtoLake: demo");
        assertThat(Files.readString(api.resolve("notes"))).isEqualTo("keep these bytes");
    }

    @Test
    void partialRollbackNamesTheBackupAndRetainsTheCreationMarker() throws IOException {
        Path lake = Files.createDirectories(base.resolve("demo"));
        Files.createDirectory(lake.resolve("tools"));
        Files.writeString(lake.resolve("tools/BUILD.bazel"), "original tool rules");
        blockOriginalRestore = updateFails = true;

        assertThatThrownBy(() -> initializer().initializeLake("demo", "", "", LakeConfig.getDefaultInstance(), ""))
                .hasMessageContaining("First buf.lock update failed")
                .hasMessageContaining("Could not finish restoring")
                .hasMessageContaining("recover any remaining original entries")
                .hasMessageNotContaining("Original files remain at")
                .hasMessageNotContaining("Move " + lake + " aside");
        assertThat(lake.resolve("lake.yaml")).isRegularFile();
        try (var backups = Files.newDirectoryStream(base, ".protolake-init-backup-*")) {
            Path original = backups.iterator().next().resolve("originals/tools/BUILD.bazel");
            assertThat(Files.readString(original)).isEqualTo("original tool rules");
        }
    }

    @Test
    void unreadableGeneratedDirectoryKeepsTheBackupDiagnosticForIncompleteRestoration() throws IOException {
        Path lake = Files.createDirectory(base.resolve("demo"));
        Path tools = Files.createDirectory(lake.resolve("tools"));
        Files.writeString(tools.resolve("BUILD.bazel"), "uncommitted tool rules");
        LakeCreationBackup saved = LakeCreationBackup.prepare(lake, List.of("tools/BUILD.bazel", "generated"));
        Files.move(tools, lake.resolve("displaced"));
        Files.writeString(tools, "restore cannot recreate a child of this file");
        Path unreadable = Files.createDirectories(lake.resolve("generated/nested"));
        Files.writeString(unreadable.resolve("output"), "generated");
        try {
            org.junit.jupiter.api.Assumptions.assumeTrue(unreadable.toFile().setReadable(false, false)
                    && !Files.isReadable(unreadable));
            try (var backups = Files.newDirectoryStream(base, ".protolake-init-backup-*")) {
                Path originals = backups.iterator().next().resolve("originals");
                assertThatThrownBy(saved::restore).isInstanceOf(LakeCreationBackup.RecoveryRequired.class)
                        .hasMessageContaining(originals.toString())
                        .satisfies(error -> assertThat(error.getCause().getSuppressed()).hasSize(1));
                assertThat(Files.readString(originals.resolve("tools/BUILD.bazel")))
                        .isEqualTo("uncommitted tool rules");
            }
        } finally {
            unreadable.toFile().setReadable(true, true);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void initializeLake_sharedWorktreeRestoresIndexOnRefusalAndCommitsOnRetry(boolean initializePrimary)
            throws Exception {
        Path lake = base.resolve("demo");
        Path sibling = base.resolve("sibling");
        Path main = Files.createDirectory(initializePrimary ? lake : sibling);
        Path linked = initializePrimary ? sibling : lake;
        git(main, "init", "-b", "primary");
        git(main, "config", "user.name", "Fixture");
        git(main, "config", "user.email", "fixture@example.invalid");
        git(main, "commit", "--allow-empty", "-m", "seed");
        git(main, "worktree", "add", "-b", "linked", linked.toString());
        Files.writeString(lake.resolve("notes"), "staged");
        git(lake, "add", "notes");
        Files.writeString(lake.resolve("notes"), "unstaged");
        Path hooks = Files.createDirectory(base.resolve("hooks"));
        git(main, "config", "core.hooksPath", hooks.toString());
        Files.createLink(hooks.resolve("registered-config"), main.resolve(".git/config"));
        Path hook = Files.writeString(hooks.resolve("pre-commit"), """
                #!/bin/sh
                test "$(git rev-parse --git-common-dir)/config" -ef "$(dirname "$0")/registered-config" || exit 2
                echo "fixture refuses this commit" >&2
                exit 1
                """);
        assertThat(hook.toFile().setExecutable(true)).isTrue();
        Path index = Path.of(git(lake, "rev-parse", "--path-format=absolute", "--git-path", "index"));
        byte[] staged = Files.readAllBytes(index);
        Path siblingIndex = Path.of(git(sibling, "rev-parse", "--path-format=absolute", "--git-path", "index"));
        byte[] siblingStaged = Files.readAllBytes(siblingIndex);
        byte[] config = Files.readAllBytes(main.resolve(".git/config"));
        String head = git(main, "rev-parse", "HEAD");

        LakeInitializer init = initializer();
        init.gitCommand = new GitCommand();
        init.gitUserName = "Lake Author";
        init.gitUserEmail = "lake@example.invalid";
        assertThatThrownBy(() -> init.initializeLake("demo", "", "", LakeConfig.getDefaultInstance(), ""))
                .isInstanceOf(IOException.class).hasMessageContaining("fixture refuses this commit");
        assertThat(Files.readAllBytes(index)).isEqualTo(staged);
        assertThat(Files.readString(lake.resolve("notes"))).isEqualTo("unstaged");
        assertThat(git(lake, "rev-parse", "HEAD")).isEqualTo(head);
        assertThat(Files.readAllBytes(main.resolve(".git/config"))).isEqualTo(config);
        assertThat(Files.readAllBytes(siblingIndex)).isEqualTo(siblingStaged);
        assertThat(git(sibling, "rev-parse", "HEAD")).isEqualTo(head);
        assertThat(lake.resolve("lake.yaml")).doesNotExist();

        Files.delete(hook);
        init.initializeLake("demo", "", "", LakeConfig.getDefaultInstance(), "");
        assertThat(git(lake, "rev-parse", "HEAD^")).isEqualTo(head);
        assertThat(git(lake, "log", "-1", "--format=%an <%ae>")).isEqualTo("Lake Author <lake@example.invalid>");
        assertThat(git(lake, "status", "--porcelain")).isEmpty();
        assertThat(Files.readAllBytes(main.resolve(".git/config"))).isEqualTo(config);
        assertThat(Files.readAllBytes(siblingIndex)).isEqualTo(siblingStaged);
        assertThat(git(sibling, "rev-parse", "HEAD")).isEqualTo(head);
    }

    private static String git(Path repo, String... args) throws Exception {
        List<String> command = new ArrayList<>(List.of("git", "-C", repo.toString()));
        command.addAll(List.of(args));
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
        builder.environment().put("GIT_CONFIG_GLOBAL", "/dev/null");
        builder.environment().put("GIT_CONFIG_NOSYSTEM", "1");
        Process process = builder.start();
        String output = new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        assertThat(process.waitFor()).as(output).isZero();
        return output.strip();
    }

    @Test
    void existingGeneratedDestinationIsRestoredAfterAFailedUpdate() throws IOException {
        Path lake = Files.createDirectory(base.resolve("demo"));
        Files.writeString(lake.resolve("README.md"), "my readme");
        updateFails = true;
        assertThatThrownBy(() -> initializer().initializeLake("demo", "Demo", "", LakeConfig.getDefaultInstance(), ""))
                .hasMessageContaining("First buf.lock update failed");
        assertThat(Files.readString(lake.resolve("README.md"))).isEqualTo("my readme");
        assertThat(lake.resolve("lake.yaml")).doesNotExist();
    }

    @Test
    void filteredModuleAsksForAnIncludedSourceAndPreservesExcludedSources() throws IOException {
        Path lake = Files.createDirectory(base.resolve("demo"));
        module = "api/included";
        Files.createDirectories(lake.resolve(module));
        Files.writeString(lake.resolve("buf.yaml"), "version: v2\nmodules:\n  - path: api\n    includes: [api/included]\n");
        Path excluded = lake.resolve("outside.proto");
        Files.writeString(excluded, "syntax = \"proto3\";");
        assertThatThrownBy(() -> initializer().initializeLake("demo", "Demo", "", LakeConfig.getDefaultInstance(), ""))
                .hasMessageContaining("had no .proto files").hasMessageContaining("included module path");
        assertThat(Files.readString(excluded)).isEqualTo("syntax = \"proto3\";");
        assertThat(lake.resolve("lake.yaml")).doesNotExist();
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
                failure.isInstanceOf(IOException.class).hasMessageStartingWith(UPDATE_FAILURE)
                        .hasMessageContaining("Move " + lake + " aside before retrying");
            }
            assertThat(steps).noneMatch(step -> step.startsWith("git add") || step.startsWith("git commit"));
        } finally {
            Path dir = base.resolve("demo/stuck");
            if (Files.exists(dir)) {
                assertThat(dir.toFile().setWritable(true)).isTrue();
            }
        }
    }

    @Test
    void movingTheRemainingLakeAsideAllowsCreationToBeRetried() throws IOException {
        Path lake = base.resolve("demo");
        updateFails = cleanupFails = true;
        assertThatThrownBy(() -> initializer().initializeLake("demo", "Demo", "", LakeConfig.getDefaultInstance(), ""))
                .hasMessageStartingWith(UPDATE_FAILURE)
                .hasMessageContaining("Cleanup failed: cleanup failed")
                .hasMessageEndingWith("Move " + lake + " aside before retrying so its remaining files are preserved." + RETRY);
        assertThat(lake.resolve("lake.yaml")).isRegularFile();
        assertNoProto(lake);
        Path saved = Files.move(lake, base.resolve("saved"));
        updateFails = cleanupFails = false;
        initializer().initializeLake("demo", "Demo", "", LakeConfig.getDefaultInstance(), "");
        assertThat(saved.resolve("lake.yaml")).isRegularFile();
        assertThat(Files.readString(lake.resolve("buf.lock"))).isEqualTo(FIRST_LOCK);
    }

    @Test
    void failureRemovingTheTemporaryProtoKeepsTheFilesystemCause() {
        keepTempEntry = true;
        assertThatThrownBy(() -> initializer().initializeLake("demo", "Demo", "", LakeConfig.getDefaultInstance(), ""))
                .isInstanceOf(IOException.class)
                .hasMessageStartingWith("Failed to initialize lake: Could not remove temporary proto ")
                .hasMessageContaining("java.nio.file.DirectoryNotEmptyException")
                .hasMessageEndingWith("The new lake directory was removed." + RETRY);
        assertThat(steps).noneMatch(step -> step.startsWith("git add") || step.startsWith("git commit"));
        assertThat(base.resolve("demo")).doesNotExist();
    }

    @Test
    void combinedFailuresShowBufThenTemporaryAndLakeCleanup() {
        updateFails = keepTempEntry = cleanupFails = true;
        assertThatThrownBy(() -> initializer().initializeLake("demo", "Demo", "", LakeConfig.getDefaultInstance(), ""))
                .hasMessageStartingWith(UPDATE_FAILURE)
                .hasMessageContaining("Cleanup failed: Could not remove temporary proto " + base.resolve("demo/protolake_init_"))
                .hasMessageContaining("Cleanup failed: cleanup failed")
                .hasMessageContaining("Move " + base.resolve("demo") + " aside");
    }

    @Test
    void failedGitCommitReportsRemainingLakeWhenRollbackFails() {
        gitFailure = "commit";
        cleanupFails = true;
        assertThatThrownBy(() -> initializer().initializeLake("demo", "Demo", "", LakeConfig.getDefaultInstance(), ""))
                .hasMessageStartingWith("Failed to initialize lake: git commit failed")
                .hasMessageContaining("Move " + base.resolve("demo") + " aside");
    }

    @ParameterizedTest
    @ValueSource(strings = {"add", "commit"})
    void gitFailureAfterTheUpdateReportsOnlyTheGitFailure(String step) {
        gitFailure = step;
        assertThatThrownBy(() -> initializer().initializeLake("demo", "Demo", "", LakeConfig.getDefaultInstance(), ""))
                .isInstanceOf(IOException.class).hasMessage("Failed to initialize lake: git " + step + " failed");
        assertThat(base.resolve("demo")).doesNotExist();
    }

    private static void assertNoProto(Path lake) throws IOException {
        try (var files = Files.walk(lake)) {
            assertThat(files.filter(p -> p.toString().endsWith(".proto")).toList()).isEmpty();
        }
    }

    private LakeInitializer initializer() {
        LakeInitializer initializer = new LakeInitializer() {
            @Override
            void deleteDirectory(Path path) throws IOException {
                if (cleanupFails) {
                    throw new IOException("cleanup failed");
                }
                super.deleteDirectory(path);
            }
        };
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
            public void addAll(Path directory) throws IOException {
                assertNoProto(directory);
                assertThat(Files.readString(directory.resolve("buf.lock"))).isEqualTo(expectedLock);
                if ("add".equals(gitFailure)) {
                    throw new IOException("git add failed");
                }
                steps.add("git add all, buf.lock " + presence(directory.resolve("buf.lock")));
            }

            @Override
            public void commit(Path directory, String message) throws IOException {
                if ("commit".equals(gitFailure)) {
                    throw new IOException("git commit failed");
                }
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
                Path config = base.resolve("demo/buf.yaml");
                if (Files.notExists(config)) {
                    Files.writeString(config, "version: v1\ndeps:\n  - buf.build/googleapis/googleapis\n"
                            + "  - buf.build/bufbuild/protovalidate\n");
                }
            }
        };
        initializer.bufLock = BufLocks.with(new BufCommand() {
            @Override
            public void depUpdate(Path lake) throws IOException {
                BufLocks.requireProto(lake.resolve(module));
                try (var protos = Files.newDirectoryStream(lake.resolve(module), "*.proto")) {
                    Path proto = protos.iterator().next();
                    updateProto = Files.readString(proto);
                    if (keepTempEntry) {
                        Files.delete(proto);
                        Files.createDirectory(proto);
                        Files.createFile(proto.resolve("child"));
                    }
                }
                steps.add("buf dep update in " + lake + ", buf.yaml " + presence(lake.resolve("buf.yaml")));
                if (stuck) {
                    Path dir = Files.createDirectories(lake.resolve("stuck"));
                    Files.writeString(dir.resolve("file"), "x");
                    assertThat(dir.toFile().setWritable(false)).isTrue();
                }
                if (updateFails) {
                    if (blockOriginalRestore) {
                        Files.move(lake.resolve("tools"), lake.resolve("displaced-tools"));
                        Files.writeString(lake.resolve("tools"), "blocks restoring the directory");
                    }
                    throw new IOException("buf dep update failed with exit code 1: Failure: could not reach buf.build");
                }
                Files.writeString(lake.resolve("buf.lock"), expectedLock);
            }
        }, base.resolve("module").toString());
        return initializer;
    }

    private static String presence(Path file) {
        return Files.isRegularFile(file) ? "present" : "absent";
    }
}
