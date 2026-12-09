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
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.abort;

/** Exercises creation with a strict local buf stand-in and records the commit boundary. */
class LakeInitializerBufLockTest {

    private static final String UPDATE_FAILURE = "Failed to initialize lake: First buf.lock update failed. "
            + "java.io.IOException: buf dep update failed with exit code 1: Failure: could not reach buf.build\n"
            + "If the registry was unavailable, restore access to the deps' registry (buf.build for the default deps).\n";
    private static final String FIRST_LOCK = "version: v1\ndeps:\n"
            + "  - remote: buf.build\n    owner: googleapis\n    repository: googleapis\n"
            + "    commit: c17df5b2beca46928cc87d5656bd5343\n"
            + "  - remote: buf.build\n    owner: bufbuild\n    repository: protovalidate\n"
            + "    commit: 511051f7f4374c3ca873b53ae68a9288\n";
    private static final String RETRY = "Correct the cause above. Retry lake creation in the same place.";
    private static final String MOVE = "Correct the cause above. Move these entries aside, then retry lake creation in the same place: ";
    private static final String TEMP_NAME = "protolake_init_input.proto";

    @TempDir
    Path base;

    private final List<String> steps = new ArrayList<>();
    private Path snapshot;
    private boolean updateFails;
    private boolean foreignFile;
    private boolean replaceReadme;
    private boolean readOnlyTools;
    private boolean toolsWritable;
    private boolean renderFails;
    private boolean finishCompetingCreation;
    private boolean gitLeavesMetadata;
    private boolean tempDeleteFails;
    private String updateConfig;
    private Path originalProto;
    private boolean cleanupFails;
    private boolean keepTempEntry;
    private String gitFailure;
    private String expectedLock = FIRST_LOCK;
    private String updateProto;
    private Path temporaryProto;
    private String module = ".";

    @Test
    void creationRunsOneUpdate_afterBufYaml_beforeTheFirstCommit_whichHoldsBufLock() throws IOException {
        Lake lake = initializer().initializeLake("demo", "Demo", "", LakeConfig.getDefaultInstance(), "");

        assertThat(steps).containsExactly(
                "render buf.yaml",
                "buf dep update in " + base.resolve("demo") + ", buf.yaml present",
                "git init", "git config user.name", "git config user.email",
                "git add all, buf.lock present",
                "git commit Initialize ProtoLake: demo");
        assertThat(lake.getName()).isEqualTo("lakes/demo");
        assertThat(updateProto).contains("import public \"google/api/annotations.proto\";",
                "import public \"buf/validate/validate.proto\";");
        assertThat(Files.readString(base.resolve("demo/buf.lock"))).isEqualTo(FIRST_LOCK);
    }

    @Test
    void losingReservationKeepsTheCompletedLake() throws IOException {
        Path lake = base.resolve("demo");
        finishCompetingCreation = true;
        assertThatThrownBy(() -> initializer().initializeLake("demo", "", "", LakeConfig.getDefaultInstance(), ""))
                .isInstanceOf(LakeInitializer.ReservationConflict.class)
                .hasMessageStartingWith("Cannot reserve " + lake.resolve("lake.yaml") + " because it already exists.\nRemoved: []")
                .hasMessageContaining("Left " + lake + " (directory is not empty).")
                .satisfies(error -> assertKept(error, lake.resolve("lake.yaml"), lake.resolve("buf.lock")))
                .hasMessageEndingWith("Another creation may be running in this folder. Wait for it to finish."
                        + " If it succeeded, use that lake."
                        + " If it failed, follow its account for any remaining entries, then retry creation.")
                .hasMessageNotContaining("Move").hasMessageNotContaining("clear").hasMessageNotContaining("delete");
        assertThat(Files.readString(lake.resolve("lake.yaml"))).isEqualTo("lake.yaml.tmpl");
        assertThat(Files.readString(lake.resolve("buf.lock"))).isEqualTo(FIRST_LOCK);
        assertThat(steps).containsOnlyOnce("git commit Initialize ProtoLake: demo");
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
                .hasMessageContaining("First buf.lock update failed")
                .satisfies(error -> assertKept(error, api.resolve("notes"), lake.resolve("buf.yaml")))
                .hasMessageNotContaining("\nLeft ").hasMessageEndingWith(RETRY);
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
    void interruptedModuleInputsAreNamedAndKeptOutOfTheFirstCommit() throws IOException {
        Path lake = Files.createDirectory(base.resolve("demo"));
        module = "api";
        Files.createDirectory(lake.resolve(module));
        Files.writeString(lake.resolve("buf.yaml"), "version: v2\nmodules: [{path: api}, {path: other}]\n");
        Files.createDirectory(lake.resolve("other"));
        originalProto = Files.writeString(lake.resolve("api/mine.proto"), "syntax = \"proto3\";\n");
        snapshot = base.resolve("interrupted");
        initializer().initializeLake("demo", "", "", LakeConfig.getDefaultInstance(), "");
        Files.move(lake, base.resolve("completed"));
        Files.move(snapshot, lake);
        snapshot = null;
        steps.clear();

        var conflicts = List.of(lake.resolve("lake.yaml"), lake.resolve("README.md"),
                lake.toRealPath().resolve("api/" + TEMP_NAME), lake.toRealPath().resolve("other/" + TEMP_NAME));
        assertThatThrownBy(() -> initializer().initializeLake("demo", "", "", LakeConfig.getDefaultInstance(), ""))
                .isInstanceOf(LakeInitializer.CreationConflict.class)
                .hasMessageContaining("These entries are in the way: " + conflicts)
                .hasMessageContaining("Move the named entries aside, then run init or CreateLake again.");
        assertThat(steps).isEmpty();
        Path aside = Files.createDirectory(base.resolve("aside"));
        for (Path path : conflicts) {
            Path saved = aside.resolve(lake.toRealPath().relativize(path.toRealPath()));
            Files.createDirectories(saved.getParent());
            Files.move(path, saved);
        }
        initializer().initializeLake("demo", "", "", LakeConfig.getDefaultInstance(), "");
        assertThat(steps).endsWith("git add all, buf.lock present", "git commit Initialize ProtoLake: demo");
        assertThat(Files.readString(originalProto)).isEqualTo("syntax = \"proto3\";\n");
    }

    @ParameterizedTest
    @ValueSource(strings = {"file", "link", "directory"})
    void anotherWritersTemporaryNameIsKeptBeforeAndAfterPreflight(String kind) throws IOException {
        Path lake = Files.createDirectory(base.resolve("demo"));
        Path proto = lake.resolve(TEMP_NAME);
        Path target = Files.writeString(base.resolve("outside"), "original");
        switch (kind) {
            case "file" -> Files.writeString(proto, "mine");
            case "link" -> Files.createSymbolicLink(proto, target);
            case "directory" -> Files.createDirectory(proto);
            default -> throw new AssertionError(kind);
        }
        assertThatThrownBy(() -> initializer().initializeLake("demo", "", "", LakeConfig.getDefaultInstance(), ""))
                .isInstanceOf(LakeInitializer.CreationConflict.class)
                .hasMessageContaining("These entries are in the way: [" + proto + "]");
        assertThat(steps).isEmpty();
        Path saved = Files.move(proto, base.resolve("saved"));
        LakeInitializer init = initializer();
        WorkspaceInitializer renderer = init.workspaceInitializer;
        init.workspaceInitializer = new WorkspaceInitializer() {
            @Override
            public void initializeWorkspace(Lake rendering) throws IOException {
                renderer.initializeWorkspace(rendering);
                Files.move(saved, proto);
            }
        };
        assertThatThrownBy(() -> init.initializeLake("demo", "", "", LakeConfig.getDefaultInstance(), ""))
                .hasRootCauseInstanceOf(java.nio.file.FileAlreadyExistsException.class)
                .hasMessageEndingWith(MOVE + List.of(proto));
        assertThat(steps).containsExactly("render buf.yaml");
        switch (kind) {
            case "file" -> assertThat(Files.readString(proto)).isEqualTo("mine");
            case "link" -> assertThat(Files.readSymbolicLink(proto)).isEqualTo(target);
            case "directory" -> assertThat(Files.isDirectory(proto, LinkOption.NOFOLLOW_LINKS)).isTrue();
            default -> throw new AssertionError(kind);
        }
        assertThat(Files.readString(target)).isEqualTo("original");
        Files.move(proto, saved);
        initializer().initializeLake("demo", "", "", LakeConfig.getDefaultInstance(), "");
        assertThat(steps).endsWith("git commit Initialize ProtoLake: demo");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void refusesEveryConflictBeforeWritingAndAcceptsTheClearedFolder(boolean gitDirectory) throws IOException {
        Path lake = Files.createDirectory(base.resolve("demo"));
        Path target = Files.writeString(base.resolve("outside"), "outside bytes");
        Path git = lake.resolve(".git");
        if (gitDirectory) {
            Files.createDirectory(git);
            Files.writeString(git.resolve("config"), "original config");
        } else {
            Files.writeString(git, "gitdir: elsewhere");
        }
        Path marker = Files.writeString(lake.resolve("lake.yaml"), "partial");
        Path readme = Files.writeString(lake.resolve("README.md"), "my notes");
        Path module = Files.createDirectory(lake.resolve("MODULE.bazel"));
        Path link = Files.createSymbolicLink(lake.resolve("package.json"), target);
        Path dangling = Files.createSymbolicLink(lake.resolve("protolakew"), Path.of("missing"));
        Path seed = Files.createSymbolicLink(lake.resolve(".bazelrc"), Path.of("missing-seed"));
        Path rules = Files.createLink(Files.createDirectory(lake.resolve("tools")).resolve("BUILD.bazel"), target);
        var conflicts = List.of(git, marker, readme, module, link, dangling, seed, rules);
        Files.setLastModifiedTime(lake, java.nio.file.attribute.FileTime.fromMillis(1_000_000));
        var modified = Files.getLastModifiedTime(lake);
        List<Path> before;
        try (var paths = Files.walk(lake)) {
            before = paths.sorted().toList();
        }

        assertThatThrownBy(() -> initializer().initializeLake("demo", "", "", LakeConfig.getDefaultInstance(), ""))
                .isInstanceOf(LakeInitializer.CreationConflict.class)
                .hasMessageContaining("Move the named entries aside")
                .hasMessageContaining("An interrupted init")
                .hasMessageContaining("DeleteLake that kept files")
                .satisfies(error -> conflicts.forEach(path -> assertThat(error.getMessage()).contains(path.toString())));
        assertThat(steps).isEmpty();
        try (var paths = Files.walk(lake)) {
            assertThat(paths.sorted().toList()).isEqualTo(before);
        }
        assertThat(Files.getLastModifiedTime(lake)).isEqualTo(modified);
        assertThat(Files.readString(marker)).isEqualTo("partial");
        assertThat(Files.readString(readme)).isEqualTo("my notes");
        assertThat(Files.readString(gitDirectory ? git.resolve("config") : git))
                .isEqualTo(gitDirectory ? "original config" : "gitdir: elsewhere");
        assertThat(Files.readSymbolicLink(link)).isEqualTo(target);
        assertThat(Files.readSymbolicLink(dangling)).isEqualTo(Path.of("missing"));
        assertThat(Files.readSymbolicLink(seed)).isEqualTo(Path.of("missing-seed"));
        assertThat(Files.isSameFile(target, rules)).isTrue();
        assertThat(Files.readString(target)).isEqualTo("outside bytes");

        Path saved = Files.createDirectory(base.resolve("aside"));
        for (Path path : conflicts) {
            Files.move(path, saved.resolve(path.getFileName()));
        }
        initializer().initializeLake("demo", "", "", LakeConfig.getDefaultInstance(), "");
        assertThat(Files.readString(lake.resolve("buf.lock"))).isEqualTo(FIRST_LOCK);
    }

    @ParameterizedTest
    @ValueSource(strings = {"demo", "tools", "tools/publish", ".github", "bundles"})
    void refusesLinkedOutputDirectoriesWithoutFollowingThem(String entry) throws IOException {
        Path lake = base.resolve("demo");
        Path link = entry.equals("demo") ? lake : lake.resolve(entry);
        Files.createDirectories(link.getParent());
        Path outside = Files.createDirectory(base.resolve("outside"));
        Files.createSymbolicLink(link, outside);
        assertThatThrownBy(() -> initializer().initializeLake("demo", "", "", LakeConfig.getDefaultInstance(), ""))
                .isInstanceOf(LakeInitializer.CreationConflict.class).hasMessageContaining(link.toString());
        assertThat(Files.readSymbolicLink(link)).isEqualTo(outside);
        assertThat(steps).isEmpty();
        try (var files = Files.list(outside)) {
            assertThat(files.toList()).isEmpty();
        }
        assertThat(Files.exists(lake.resolve("lake.yaml"), LinkOption.NOFOLLOW_LINKS)).isFalse();
    }

    @Test
    void refusesAnUnsearchableOutputDirectoryBeforeWriting() throws IOException {
        Path lake = Files.createDirectory(base.resolve("demo"));
        Path github = Files.createDirectory(lake.resolve(".github"));
        Path seed = Files.writeString(Files.createDirectory(github.resolve("workflows")).resolve("release.yml"), "mine");
        Files.setLastModifiedTime(lake, FileTime.fromMillis(1_000_000));
        var modified = Files.getLastModifiedTime(lake);
        var permissions = Files.getPosixFilePermissions(github);
        try {
            Files.setPosixFilePermissions(github, Set.of());
            assertThat(Files.getPosixFilePermissions(github)).isEmpty();
            if (Files.isExecutable(github)) {
                assertThat(Files.readString(seed)).isEqualTo("mine");
                String reason = "This account can search a mode-000 directory.";
                System.out.println(reason);
                abort(reason);
            }
            assertThatThrownBy(() -> Files.readAttributes(seed, "basic:isRegularFile"))
                    .isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(() -> initializer().initializeLake("demo", "", "", LakeConfig.getDefaultInstance(), ""))
                    .isInstanceOf(LakeInitializer.CreationConflict.class)
                    .hasMessageContaining("These entries are in the way: [" + github + "]");
            assertThat(steps).isEmpty();
            assertThat(lake.resolve("lake.yaml")).doesNotExist();
            assertThat(Files.getLastModifiedTime(lake)).isEqualTo(modified);
        } finally {
            Files.setPosixFilePermissions(github, permissions);
        }
        assertThat(Files.readString(seed)).isEqualTo("mine");
    }

    @Test
    void fifoIsRefusedWithoutOpeningIt() throws Exception {
        Path lake = Files.createDirectory(base.resolve("demo"));
        Path fifo = lake.resolve("README.md");
        Process fixture = new ProcessBuilder("mkfifo", fifo.toString()).redirectErrorStream(true).start();
        String diagnostic = new String(fixture.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        assertThat(fixture.waitFor()).as("mkfifo: %s", diagnostic).isZero();
        assertThat((int) Files.getAttribute(fifo, "unix:mode") & 0170000).isEqualTo(0010000);

        assertThatThrownBy(() -> initializer().initializeLake("demo", "", "", LakeConfig.getDefaultInstance(), ""))
                .isInstanceOf(LakeInitializer.CreationConflict.class).hasMessageContaining(fifo.toString());
        assertThat(steps).isEmpty();
        assertThat(lake.resolve("lake.yaml")).doesNotExist();
        assertThat((int) Files.getAttribute(fifo, "unix:mode") & 0170000).isEqualTo(0010000);
    }

    @Test
    void sourcesAndBufYamlSupplyTheFirstLock() throws IOException {
        Path lake = Files.createDirectory(base.resolve("demo"));
        String config = "version: v1\ndeps:\n  - buf.build/example/api\n";
        Files.writeString(lake.resolve("buf.yaml"), config);
        originalProto = Files.writeString(lake.resolve("user.proto"), "syntax = \"proto3\";\n");
        expectedLock = FIRST_LOCK.replace("googleapis", "example").replace("repository: example", "repository: api");
        initializer().initializeLake("demo", "", "", LakeConfig.getDefaultInstance(), "");
        assertThat(Files.readString(lake.resolve("buf.yaml"))).isEqualTo(config);
        assertThat(updateConfig).isEqualTo(config);
        assertThat(Files.readString(originalProto)).isEqualTo("syntax = \"proto3\";\n");
        assertThat(updateProto).isEqualTo("syntax = \"proto3\";\n");
        assertThat(Files.readString(lake.resolve("buf.lock"))).isEqualTo(expectedLock);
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
                .isInstanceOf(IOException.class).hasMessageStartingWith(UPDATE_FAILURE + "Removed: [")
                .hasMessageContaining(temporaryProto.normalize().toString())
                .hasMessageContaining(base.resolve("demo/lake.yaml").toString())
                .hasMessageNotContaining("\nLeft ").hasMessageEndingWith(RETRY);
        assertThat(steps).noneMatch(step -> step.startsWith("git add") || step.startsWith("git commit"));
        assertThat(base.resolve("demo")).doesNotExist();

        updateFails = false;
        initializer().initializeLake("demo", "Demo", "", LakeConfig.getDefaultInstance(), "");
        assertThat(base.resolve("demo/buf.lock")).isRegularFile();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void failedUpdateKeepsAnotherWritersFileInsideACreatedFolder(boolean existing) throws IOException {
        Path lake = base.resolve("demo");
        if (existing) {
            Files.createDirectory(lake);
        }
        updateFails = foreignFile = true;
        assertThatThrownBy(() -> initializer().initializeLake("demo", "", "", LakeConfig.getDefaultInstance(), ""))
                .hasMessageStartingWith(UPDATE_FAILURE + "Removed: [")
                .satisfies(error -> {
                    assertKept(error, lake.resolve("bundles/notes"));
                    if (existing) {
                        assertKept(error, lake);
                    } else {
                        assertThat(error).hasMessageContaining("Left " + lake + " (directory is not empty)");
                    }
                })
                .hasMessageContaining("Left " + lake.resolve("bundles") + " (directory is not empty)")
                .hasMessageEndingWith(RETRY);
        try (var paths = Files.walk(lake)) {
            assertThat(paths.map(lake::relativize).map(Path::toString).toList())
                    .containsExactlyInAnyOrder("", "bundles", "bundles/notes");
        }
        assertThat(Files.readString(lake.resolve("bundles/notes"))).isEqualTo("other writer");
    }

    @Test
    void rollbackKeepsAReplacementAtARecordedPath() throws IOException {
        replaceReadme = updateFails = true;
        Path readme = base.resolve("demo/README.md");
        assertThatThrownBy(() -> initializer().initializeLake("demo", "", "", LakeConfig.getDefaultInstance(), ""))
                .hasMessageStartingWith(UPDATE_FAILURE)
                .hasMessageContaining("Left " + readme + " (identity changed or could not be verified)")
                .hasMessageEndingWith(MOVE + List.of(readme));
        assertThat(Files.readString(readme)).isEqualTo("replacement");
        assertThat(base.resolve("demo/buf.lock")).doesNotExist();
    }

    @Test
    void partialRenderRemovesItsOutputsAndKeepsOtherEntries() throws IOException {
        Path lake = Files.createDirectory(base.resolve("demo"));
        Path seed = Files.writeString(lake.resolve(".bazelrc"), "keep my settings");
        Path script = lake.resolve("tools/bundler/wheel_builder_generated.py");
        Path notes = script.resolveSibling("notes");
        renderFails = true;
        assertThatThrownBy(() -> initializer().initializeLake("demo", "", "", LakeConfig.getDefaultInstance(), ""))
                .hasMessageStartingWith("Failed to initialize lake: render interrupted\nRemoved: [")
                .hasMessageContaining(script.toString())
                .satisfies(error -> assertKept(error, notes, seed))
                .hasMessageEndingWith(RETRY);
        assertThat(script).doesNotExist();
        assertThat(lake.resolve("buf.gen.yaml")).doesNotExist();
        assertThat(lake.resolve("lake.yaml")).doesNotExist();
        assertThat(Files.readString(seed)).isEqualTo("keep my settings");
        assertThat(Files.readString(notes)).isEqualTo("keep this");
        assertThat(steps).containsExactly("render buf.yaml");
    }

    @Test
    void failedCommitKeepsUnrecordedGitMetadata() throws IOException {
        Path lake = base.resolve("demo");
        gitLeavesMetadata = true;
        gitFailure = "commit";
        assertThatThrownBy(() -> initializer().initializeLake("demo", "", "", LakeConfig.getDefaultInstance(), ""))
                .hasMessageStartingWith("Failed to initialize lake: git commit failed\nRemoved: [")
                .hasMessageContaining("Left " + lake.resolve(".git") + " (directory is not empty)")
                .satisfies(error -> assertKept(error, lake.resolve(".git/config"), lake.resolve(".git/notes")))
                .hasMessageEndingWith(MOVE + List.of(lake.resolve(".git")));
        assertThat(Files.readString(lake.resolve(".git/config"))).isEqualTo("git metadata");
        assertThat(Files.readString(lake.resolve(".git/notes"))).isEqualTo("unattributed");
        assertThat(lake.resolve("buf.lock")).doesNotExist();
        Files.move(lake.resolve(".git"), base.resolve("saved-git"));
        gitFailure = null;
        gitLeavesMetadata = false;
        initializer().initializeLake("demo", "", "", LakeConfig.getDefaultInstance(), "");
        assertThat(steps).endsWith("git commit Initialize ProtoLake: demo");
    }

    @Test
    void aCleanupThatCannotRemoveTheLake_neverReplacesTheUpdatesFailure() throws IOException {
        Path lake = base.resolve("demo");
        Path tools = lake.resolve("tools");
        readOnlyTools = updateFails = true;
        try {
            var failure = assertThatThrownBy(() -> initializer().initializeLake("demo", "", "",
                    LakeConfig.getDefaultInstance(), "")).hasMessageStartingWith(UPDATE_FAILURE);
            if (toolsWritable) {
                System.out.println("This user can write the read-only directory. Checking complete cleanup.");
                failure.hasMessageNotContaining("\nLeft ").hasMessageEndingWith(RETRY);
                assertThat(lake).doesNotExist();
            } else {
                failure.hasMessageContaining("Left " + tools.resolve("BUILD.bazel") + " (could not delete:")
                        .hasMessageContaining("Left " + tools + " (directory is not empty)")
                        .hasMessageEndingWith(MOVE + List.of(tools.resolve("BUILD.bazel")));
                assertThat(Files.readString(tools.resolve("BUILD.bazel"))).isEqualTo("rules");
                assertThat(lake.resolve("lake.yaml")).doesNotExist();
            }
            assertThat(steps).noneMatch(step -> step.startsWith("git"));
        } finally {
            if (Files.exists(tools)) {
                assertThat(tools.toFile().setWritable(true)).isTrue();
            }
        }
    }

    @Test
    void movingOnlyTheRemainingMarkerAsideAllowsCreationToBeRetried() throws IOException {
        Path lake = base.resolve("demo");
        updateFails = cleanupFails = true;
        assertThatThrownBy(() -> initializer().initializeLake("demo", "", "", LakeConfig.getDefaultInstance(), ""))
                .hasMessageStartingWith(UPDATE_FAILURE)
                .hasMessageContaining("Left " + lake.resolve("lake.yaml") + " (could not delete: java.io.IOException: cleanup failed)")
                .hasMessageEndingWith(MOVE + List.of(lake.resolve("lake.yaml")));
        assertThat(lake.resolve("lake.yaml")).isRegularFile();
        assertThat(lake.resolve("README.md")).doesNotExist();
        assertNoProto(lake);
        Path saved = Files.move(lake.resolve("lake.yaml"), base.resolve("saved-marker"));
        updateFails = cleanupFails = false;
        initializer().initializeLake("demo", "", "", LakeConfig.getDefaultInstance(), "");
        assertThat(saved).isRegularFile();
        assertThat(Files.readString(lake.resolve("buf.lock"))).isEqualTo(FIRST_LOCK);
    }

    @Test
    void failureRemovingTheTemporaryProtoKeepsTheFilesystemCause() {
        tempDeleteFails = true;
        assertThatThrownBy(() -> initializer().initializeLake("demo", "", "", LakeConfig.getDefaultInstance(), ""))
                .isInstanceOf(IOException.class)
                .hasMessageStartingWith("Failed to initialize lake: Could not remove temporary proto ")
                .hasMessageContaining("java.nio.file.AccessDeniedException")
                .hasMessageEndingWith(RETRY);
        assertThat(steps).noneMatch(step -> step.startsWith("git add") || step.startsWith("git commit"));
        assertThat(base.resolve("demo")).doesNotExist();
    }

    @Test
    void combinedFailuresShowBufThenTemporaryAndLakeCleanup() {
        updateFails = keepTempEntry = cleanupFails = true;
        assertThatThrownBy(() -> initializer().initializeLake("demo", "", "", LakeConfig.getDefaultInstance(), ""))
                .hasMessageStartingWith(UPDATE_FAILURE + "Cleanup failed: Could not remove temporary proto ")
                .hasMessageContaining("temporary entry changed or disappeared")
                .satisfies(error -> assertKept(error, base.resolve("demo").resolve(TEMP_NAME).resolve("child")))
                .hasMessageContaining("Left " + base.resolve("demo/lake.yaml") + " (could not delete: java.io.IOException: cleanup failed)")
                .hasMessageEndingWith(MOVE + List.of(base.resolve("demo/lake.yaml"), base.resolve("demo").resolve(TEMP_NAME)));
    }

    @Test
    void failedGitCommitReportsRemainingLakeWhenRollbackFails() {
        gitFailure = "commit";
        cleanupFails = true;
        assertThatThrownBy(() -> initializer().initializeLake("demo", "", "", LakeConfig.getDefaultInstance(), ""))
                .hasMessageStartingWith("Failed to initialize lake: git commit failed\nRemoved: [")
                .hasMessageContaining("Left " + base.resolve("demo/lake.yaml"))
                .hasMessageEndingWith(MOVE + List.of(base.resolve("demo/lake.yaml")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"add", "commit"})
    void gitFailureAfterTheUpdateReportsOnlyTheGitFailure(String step) {
        gitFailure = step;
        assertThatThrownBy(() -> initializer().initializeLake("demo", "Demo", "", LakeConfig.getDefaultInstance(), ""))
                .isInstanceOf(IOException.class).hasMessageStartingWith("Failed to initialize lake: git " + step + " failed\nRemoved: [")
                .hasMessageNotContaining("First buf.lock").hasMessageNotContaining("\nLeft ").hasMessageEndingWith(RETRY);
        assertThat(base.resolve("demo")).doesNotExist();
    }

    @Test
    void renderedEntriesMatchTheCreationPlan() throws IOException {
        LakeInitializer init = initializer();
        WorkspaceInitializer workspace = new WorkspaceInitializer();
        workspace.basePath = base.toString();
        workspace.cohubApiModule = new CohubApiModule(base.resolve("module").toString());
        workspace.templateEngine = new TemplateEngine() {
            private final io.quarkus.qute.Engine engine = io.quarkus.qute.Engine.builder().addDefaults().build();

            @Override
            public String renderString(String template, Map<String, Object> context) {
                var instance = engine.parse(template).instance();
                context.forEach(instance::data);
                return instance.render();
            }
        };
        workspace.releasePleaseScaffolding = new ReleasePleaseScaffolding();
        workspace.releasePleaseScaffolding.basePath = base.toString();
        workspace.releasePleaseScaffolding.templateEngine = workspace.templateEngine;
        init.templateEngine = workspace.templateEngine;
        init.workspaceInitializer = workspace;

        // Exercise the real workspace renderer's offline fallback on every host.
        try (var processes = org.mockito.Mockito.mockConstruction(ProcessBuilder.class,
                org.mockito.Mockito.withSettings().defaultAnswer(org.mockito.Mockito.RETURNS_SELF),
                (builder, context) -> org.mockito.Mockito.when(builder.start())
                        .thenThrow(new IOException("pnpm unavailable in this fixture")))) {
            init.initializeLake("demo", "", "", LakeConfig.getDefaultInstance(), "");
            assertThat(processes.constructed()).hasSize(1);
            org.mockito.Mockito.verify(processes.constructed().get(0)).start();
        }
        Path lake = base.resolve("demo");
        Set<String> expected = new LinkedHashSet<>(LakeInitializer.CREATION_OUTPUTS);
        expected.addAll(LakeInitializer.WORKSPACE_OUTPUTS);
        expected.addAll(LakeInitializer.SEEDED_OUTPUTS);
        expected.addAll(LakeInitializer.CREATION_DIRECTORIES);
        for (String name : List.copyOf(expected)) {
            for (Path parent = Path.of(name).getParent(); parent != null; parent = parent.getParent()) {
                expected.add(parent.toString());
            }
        }
        try (var files = Files.walk(lake)) {
            assertThat(files.filter(p -> !p.equals(lake)).map(lake::relativize).map(Path::toString)
                    .collect(Collectors.toSet())).isEqualTo(expected);
        }
    }

    private static void assertKept(Throwable error, Path... entries) {
        String prefix = "Kept entries not recorded as created by this run: [";
        assertThat(error.getMessage().lines().filter(line -> line.startsWith(prefix)).toList())
                .singleElement().satisfies(line -> {
                    var paths = List.of(line.substring(prefix.length(), line.length() - 1).split(", "));
                    for (Path entry : entries) {
                        assertThat(paths).contains(entry.toString());
                        assertThat(error).hasMessageNotContaining("\nLeft " + entry + " (");
                    }
                });
    }

    private static void assertNoProto(Path lake) throws IOException {
        try (var files = Files.walk(lake)) {
            assertThat(files.filter(p -> p.toString().endsWith(".proto")).toList()).isEmpty();
        }
    }

    private LakeInitializer initializer() {
        LakeInitializer initializer = new LakeInitializer() {
            @Override
            void beforeLakeReservation(Path lake) throws IOException {
                if (finishCompetingCreation) {
                    finishCompetingCreation = false;
                    initializer().initializeLake("demo", "", "", LakeConfig.getDefaultInstance(), "");
                }
            }

            @Override
            void deleteCreatedEntry(Path path) throws IOException {
                if (tempDeleteFails && path.toString().endsWith(".proto")) {
                    tempDeleteFails = false;
                    throw new java.nio.file.AccessDeniedException(path.toString());
                }
                if (cleanupFails && path.getFileName().toString().equals("lake.yaml")) {
                    throw new IOException("cleanup failed");
                }
                super.deleteCreatedEntry(path);
            }
        };
        initializer.basePath = base.toString();
        initializer.gitUserName = "t";
        initializer.gitUserEmail = "t@example.com";
        initializer.gitCommand = new GitCommand() {
            @Override
            public void init(Path directory) throws IOException {
                steps.add("git init");
                if (gitLeavesMetadata) {
                    Files.writeString(directory.resolve(".git/config"), "git metadata");
                    Files.writeString(directory.resolve(".git/notes"), "unattributed");
                }
            }

            @Override
            public void config(Path directory, String key, String value) {
                steps.add("git config " + key);
            }

            @Override
            public void addAll(Path directory) throws IOException {
                try (var paths = Files.walk(directory)) {
                    assertThat(paths.filter(p -> p.toString().endsWith(".proto") && !p.equals(originalProto)).toList()).isEmpty();
                }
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
                Path root = base.resolve("demo");
                if (readOnlyTools) {
                    Path tools = Files.createDirectory(root.resolve("tools"));
                    Files.writeString(tools.resolve("BUILD.bazel"), "rules");
                    assertThat(tools.toFile().setWritable(false, false)).isTrue();
                    toolsWritable = Files.isWritable(tools);
                }
                if (renderFails) {
                    // Keep the marker's write distinguishable from its reservation even on coarse clocks.
                    Path marker = root.resolve("lake.yaml");
                    var written = Files.getLastModifiedTime(marker);
                    Files.setLastModifiedTime(marker, FileTime.from(written.toInstant().plusSeconds(60)));
                    assertThat(Files.getLastModifiedTime(marker)).isGreaterThan(written);
                    Files.createDirectories(root.resolve("tools/bundler"));
                    Files.writeString(root.resolve("tools/bundler/wheel_builder_generated.py"), "partial render");
                    Files.writeString(root.resolve("tools/bundler/notes"), "keep this");
                    Files.writeString(root.resolve("buf.gen.yaml"), "new seed");
                    throw new IOException("render interrupted");
                }
                Path config = root.resolve("buf.yaml");
                if (Files.notExists(config)) {
                    Files.writeString(config, "version: v1\ndeps:\n  - buf.build/googleapis/googleapis\n"
                            + "  - buf.build/bufbuild/protovalidate\n");
                }
            }
        };
        initializer.bufLock = BufLocks.with(new BufCommand() {
            @Override
            public void depUpdate(Path lake) throws IOException {
                if (snapshot != null) {
                    // Capture the disk state while buf has the inputs and before the initializer's finally.
                    try (var paths = Files.walk(lake)) {
                        for (Path path : paths.toList()) {
                            Files.copy(path, snapshot.resolve(lake.relativize(path)));
                        }
                    }
                }
                updateConfig = Files.readString(lake.resolve("buf.yaml"));
                BufLocks.requireProto(lake.resolve(module));
                try (var protos = Files.newDirectoryStream(lake.resolve(module), "protolake_init_*.proto")) {
                    Path proto = protos.iterator().next();
                    temporaryProto = proto;
                    updateProto = Files.readString(proto);
                    if (keepTempEntry) {
                        Files.delete(proto);
                        Files.createDirectory(proto);
                        Files.createFile(proto.resolve("child"));
                    }
                }
                steps.add("buf dep update in " + lake + ", buf.yaml " + presence(lake.resolve("buf.yaml")));
                if (replaceReadme) {
                    Files.move(lake.resolve("README.md"), base.resolve("first-readme"));
                    Files.writeString(lake.resolve("README.md"), "replacement");
                }
                if (foreignFile) {
                    Files.writeString(lake.resolve("bundles/notes"), "other writer");
                }
                if (updateFails) {
                    Files.writeString(lake.resolve("buf.lock"), "partial lock");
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
