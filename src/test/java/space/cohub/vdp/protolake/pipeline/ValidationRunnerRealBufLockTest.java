package space.cohub.vdp.protolake.pipeline;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import protolake.v1.BuildOperationMetadata;
import protolake.v1.Lake;
import protolake.v1.PhaseStatus;
import space.cohub.vdp.protolake.model.ValidationError;
import space.cohub.vdp.protolake.model.ValidationResult;
import space.cohub.vdp.protolake.util.buf.BufCommand;
import space.cohub.vdp.protolake.util.git.GitCommand;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.abort;

/** Offline contract for the buf release installed in the image. */
class ValidationRunnerRealBufLockTest {
    private static final String DEP = "buf.build/googleapis/googleapis";
    private static final String ADVICE = "Run ./protolakew pin in the lake and commit buf.lock"
            + " and any other lock changes it lists.";
    private static final String CONFIG = "version: v1\ndeps: [" + DEP + "]\n";
    private static final String LOCK = "version: v1\n";

    @TempDir
    Path tmp;

    private Path lake;
    private Path lock;
    private Path calls;
    private ValidationRunner runner;

    private static final String BUF_VERSION = "1.72.0";

    @BeforeEach
    void setUp() throws Exception {
        String required = System.getenv("PROTOLAKE_REQUIRE_REAL_BUF");
        var binary = Arrays.stream(System.getenv().getOrDefault("PATH", "").split(File.pathSeparator))
                .map(dir -> Path.of(dir, "buf").toAbsolutePath())
                .filter(path -> Files.isRegularFile(path) && Files.isExecutable(path)).findFirst();
        if (binary.isEmpty()) {
            unavailableBuf("no buf on PATH", required);
        }

        calls = tmp.resolve("commands");
        Path wrapper = tmp.resolve("isolated-buf");
        Files.writeString(wrapper, """
                #!/bin/sh
                set -eu
                work=$(mktemp -d %s/buf-env.XXXXXXXX)
                mkdir "$work/home" "$work/cache"
                printf '%%s\\n' "$1" >> %s
                exec /usr/bin/env -i PATH=/usr/bin:/bin HOME="$work/home" BUF_CACHE_DIR="$work/cache" TMPDIR=%s \\
                  HTTP_PROXY=http://127.0.0.1:9 HTTPS_PROXY=http://127.0.0.1:9 ALL_PROXY=http://127.0.0.1:9 \\
                  http_proxy=http://127.0.0.1:9 https_proxy=http://127.0.0.1:9 all_proxy=http://127.0.0.1:9 \\
                  NO_PROXY=127.0.0.1,localhost,::1 no_proxy=127.0.0.1,localhost,::1 %s "$@"
                """.formatted(quote(tmp), quote(calls), quote(tmp), quote(binary.orElseThrow())));
        assertThat(wrapper.toFile().setExecutable(true)).isTrue();
        BufCommand buf = new BufCommand();
        var command = BufCommand.class.getDeclaredField("bufCommand");
        command.setAccessible(true);
        command.set(buf, wrapper.toString());
        var timeout = BufCommand.class.getDeclaredField("timeoutSeconds");
        timeout.setAccessible(true);
        timeout.setInt(buf, 60);
        Path versionOutput = tmp.resolve("version");
        Process check = new ProcessBuilder(wrapper.toString(), "--version").redirectOutput(versionOutput.toFile())
                .redirectError(ProcessBuilder.Redirect.INHERIT).start();
        try {
            assertThat(check.waitFor(60, TimeUnit.SECONDS)).as("buf --version completed").isTrue();
            assertThat(check.exitValue()).as("buf --version").isZero();
        } finally {
            check.destroyForcibly();
        }
        String version = Files.readString(versionOutput).strip();
        if (!BUF_VERSION.equals(version)) {
            unavailableBuf("found " + version + " at " + binary.get(), required);
        }
        assertThat(version).isEqualTo(BUF_VERSION);
        System.out.println("Testing buf " + version + " at " + binary.get());
        assertThat(Files.readAllLines(calls)).containsExactly("--version");

        lake = Files.createDirectory(tmp.resolve("lake"));
        lock = lake.resolve("buf.lock");
        Files.createDirectories(lake.resolve("demo/v1"));
        Files.writeString(lake.resolve("demo/v1/thing.proto"), "syntax = \"proto3\";\n\npackage demo.v1;\n"
                + "\nmessage Thing {\n  string label = 1;\n}\n");
        runner = BufLocks.runner(tmp, buf, new GitCommand());
        runner.gitCommand.init(lake);
    }

    private static void unavailableBuf(String reason, String required) {
        String message = "ValidationRunnerRealBufLockTest: requires buf " + BUF_VERSION + ", " + reason;
        if ("1".equals(required)) {
            throw new AssertionError(message);
        }
        System.out.println("Skipping " + message);
        abort("Skipping " + message);
    }

    @Test
    void requiredBufFailsWithTheReason() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> unavailableBuf("no buf on PATH", "1"))
                .isInstanceOf(AssertionError.class)
                .hasMessage("ValidationRunnerRealBufLockTest: requires buf " + BUF_VERSION + ", no buf on PATH");
    }

    private static String quote(Path path) {
        return "'" + path.toString().replace("'", "'\\''") + "'";
    }

    @ParameterizedTest
    @CsvSource({"v1,buf.build/googleapis/googleapis,false", "v1,buf.build/googleapis/googleapis,true",
            "v1,bsr.corp.example:8443/acme/common,false", "v2,buf.build/googleapis/googleapis:main,false"})
    void firstCommandRefusesAnUnlockedDependency(String version, String dep, boolean used) throws IOException {
        if (used) {
            Files.writeString(lake.resolve("demo/v1/thing.proto"), "syntax = \"proto3\";\npackage demo.v1;\n"
                    + "import \"google/api/annotations.proto\";\n");
        }
        Files.writeString(lake.resolve("buf.yaml"), "version: " + version + "\ndeps: [" + dep + "]\n");
        Files.writeString(lock, "version: " + version + "\n");
        byte[] before = Files.readAllBytes(lock);

        assertFailure(validate(), "buf build failed with exit code 1: " + missing(dep.replace(":main", ""))
                + "\n" + ADVICE);
        assertThat(Files.readAllLines(calls)).containsExactly("--version", "build");
        assertThat(Files.readAllBytes(lock)).isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void undecodableLockGetsBufsDiagnosticAndPinAdvice(boolean conflict) throws IOException {
        Files.writeString(lake.resolve("buf.yaml"), CONFIG);
        Files.writeString(lock, conflict ? "version: v1\n<<<<<<< HEAD\n=======\n>>>>>>> branch\n"
                : "version: v1\ndeps: [\n");
        byte[] before = Files.readAllBytes(lock);
        String cause = conflict ? "could not find expected ':'" : "did not find expected node content";

        assertFailure(validate(), "buf build failed with exit code 1: Failure: decode buf.lock: yaml: line 2: "
                + cause + "\n" + ADVICE);
        assertThat(Files.readAllLines(calls)).containsExactly("--version", "build");
        assertThat(Files.readAllBytes(lock)).isEqualTo(before);
    }

    @Test
    void providedImportGetsPinAdviceFromTheCopy() throws IOException {
        Path provided = tmp.resolve("module/cohub/api/v1/exposure.proto");
        Files.createDirectories(provided.getParent());
        Files.writeString(provided, "syntax = \"proto3\";\npackage cohub.api.v1;\n");
        Files.writeString(lake.resolve("demo/v1/thing.proto"), "syntax = \"proto3\";\npackage demo.v1;\n"
                + "import \"cohub/api/v1/exposure.proto\";\n");
        Files.writeString(lake.resolve("buf.yaml"), CONFIG);
        Files.writeString(lock, LOCK);
        byte[] before = Files.readAllBytes(lock);

        ValidationResult result = validate();
        assertFailure(result, "buf build failed with exit code 1: " + missing(DEP) + "\n" + ADVICE);
        assertThat(result.getMetadata().getPhaseStatuses().getValidation().getLogLinesList()).containsExactly(
                "buf checks a copy of the lake's protos that also holds cohub/api/v1/exposure.proto,"
                        + " which the protolake image provides");
        assertThat(Files.readAllLines(calls)).containsExactly("--version", "build");
        assertThat(Files.readAllBytes(lock)).isEqualTo(before);
        assertThat(lake.resolve("cohub")).doesNotExist();
    }

    @Test
    void syntaxErrorKeepsItsCompilationHeadline() throws IOException {
        Files.writeString(lake.resolve("buf.yaml"), "version: v1\n");
        Files.writeString(lake.resolve("demo/v1/thing.proto"), "syntax = \"proto3\";\npackage demo.v1;\n"
                + "message Thing {\n  string label = 1\n}\n");
        ValidationResult result = validate();
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getErrors().getErrors()).singleElement().satisfies(error -> {
            assertThat(error.getSeverity()).isEqualTo(ValidationError.Severity.ERROR);
            assertThat(error.getType()).isEqualTo(ValidationError.Type.SYNTAX);
            assertThat(error.getMessage()).isEqualTo("demo/v1/thing.proto:5:1:unexpected `}` after definition");
        });
        assertThat(result.getMetadata().getPhaseStatuses().getValidation().getErrorMessage())
                .isEqualTo("Validation failed with 1 errors");
        assertThat(Files.readAllLines(calls)).containsExactly("--version", "build");
    }

    @Test
    void missingLockRefusesBeforeBufRuns() throws IOException {
        Files.writeString(lake.resolve("buf.yaml"), CONFIG);
        assertFailure(validate(), "buf.yaml declares dependencies, but the lake has no buf.lock."
                + " Validation uses the lake's lock as written and never updates it. " + ADVICE);
        assertThat(Files.readAllLines(calls)).containsExactly("--version");
        assertThat(lock).doesNotExist();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void bufDecidesHowToHandleANonRegularLock(boolean dangling) throws IOException {
        Files.writeString(lake.resolve("buf.yaml"), CONFIG);
        if (dangling) {
            Files.createSymbolicLink(lock, Path.of("missing.lock"));
        } else {
            Files.createDirectory(lock);
        }
        assertThat(validate().isSuccess()).isTrue();
        assertThat(Files.readAllLines(calls)).containsExactly("--version", "build", "lint", "format");
        if (dangling) {
            assertThat(Files.readSymbolicLink(lock)).isEqualTo(Path.of("missing.lock"));
        } else {
            assertThat(lock).isDirectory();
        }
    }

    @Test
    void cleanValidationLeavesLockBytesAlone() throws IOException {
        Files.writeString(lake.resolve("buf.yaml"), "version: v1\n");
        Files.writeString(lock, "# kept exactly\r\nversion: v1\r\n");
        byte[] before = Files.readAllBytes(lock);
        assertThat(validate().isSuccess()).isTrue();
        assertThat(Files.readAllLines(calls)).containsExactly("--version", "build", "lint", "format");
        assertThat(Files.readAllBytes(lock)).isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void baselineLockFailureClearsWhenTheCorrectedCommitBecomesTheParent(boolean baselineNeedsOverlay) throws IOException {
        String baseline = commitBaselineAndCorrection(baselineNeedsOverlay);
        byte[] before = Files.readAllBytes(lock);
        assertBaselineFailure(baseline, "For HEAD~1, make a new commit after the corrected lock is committed.", before);

        Files.writeString(lake.resolve("README.md"), "A clean baseline.\n");
        runner.gitCommand.add(lake, "README.md");
        runner.gitCommand.commit(lake, "Document the lake");
        assertCleanComparison(before);
    }

    @Test
    void baselineLockFailureClearsAfterTheFixLandsAndTheBranchRebases() throws Exception {
        GitCommand git = runner.gitCommand;
        String baseline = commitBaselineAndCorrection(false);
        String corrected = git.getCurrentCommit(lake);
        runGit("update-ref", "refs/remotes/origin/main", baseline);

        git.checkout(lake, baseline);
        git.createBranch(lake, "topic-" + baseline);
        runGit("cherry-pick", "--no-commit", corrected);
        Files.writeString(lake.resolve("README.md"), "Keep this branch change.\n");
        git.addAll(lake);
        git.commit(lake, "Carry the correction and document the lake");
        byte[] before = Files.readAllBytes(lock);
        // Rebasing before the fetch still uses the old origin/main.
        runGit("rebase", "origin/main");
        assertBaselineFailure(baseline, "The change that corrects the lock still fails this check against the old"
                + " merge base until it lands on main at origin."
                + " Run git fetch origin, then git rebase origin/main.", before);

        runGit("update-ref", "refs/remotes/origin/main", corrected);
        assertThat(git.mergeBase(lake, "origin/main")).contains(baseline);
        runGit("rebase", "origin/main");
        assertThat(git.mergeBase(lake, "origin/main")).contains(corrected);
        assertThat(Files.readString(lake.resolve("README.md"))).isEqualTo("Keep this branch change.\n");
        assertCleanComparison(before);
    }

    private void runGit(String... args) throws Exception {
        var command = new ArrayList<>(List.of("git"));
        command.addAll(List.of(args));
        Process process = new ProcessBuilder(command).directory(lake.toFile()).inheritIO().start();
        try {
            assertThat(process.waitFor(60, TimeUnit.SECONDS)).as("completed %s", command).isTrue();
            assertThat(process.exitValue()).as("%s", command).isZero();
        } finally {
            process.destroyForcibly();
        }
    }

    private String commitBaselineAndCorrection(boolean baselineNeedsOverlay) throws IOException {
        GitCommand git = runner.gitCommand;
        git.config(lake, "user.name", "Fixture");
        git.config(lake, "user.email", "fixture@example.invalid");
        git.config(lake, "commit.gpgsign", "false");
        git.config(lake, "core.hooksPath", "/dev/null");
        Files.writeString(lake.resolve("buf.yaml"), CONFIG);
        Files.writeString(lock, LOCK);
        Path proto = lake.resolve("demo/v1/thing.proto");
        String original = Files.readString(proto);
        if (baselineNeedsOverlay) {
            Path provided = tmp.resolve("module/cohub/api/v1/exposure.proto");
            Files.createDirectories(provided.getParent());
            Files.writeString(provided, "syntax = \"proto3\";\npackage cohub.api.v1;\n");
            Files.writeString(proto, original.replace("package demo.v1;", "package demo.v1;\n"
                    + "import \"cohub/api/v1/exposure.proto\";"));
        }
        git.addAll(lake);
        git.commit(lake, "Declare an unused dependency");
        String baseline = git.getCurrentCommit(lake);
        Files.writeString(lake.resolve("buf.yaml"), "version: v1\n");
        Files.writeString(lock, "version: v1\ndeps: []\n");
        Files.writeString(proto, original);
        git.addAll(lake);
        git.commit(lake, "Remove the unused dependency");
        return baseline;
    }

    private void assertBaselineFailure(String baseline, String remedy, byte[] before) throws IOException {
        assertFailure(validate(), "buf breaking failed with exit code 1: " + missing(DEP)
                + "\nThe lock failure is in baseline commit " + baseline + ". " + remedy);
        assertThat(Files.readAllLines(calls)).containsExactly("--version", "build", "lint", "breaking");
        assertThat(Files.readAllBytes(lock)).isEqualTo(before);
    }

    private void assertCleanComparison(byte[] before) throws IOException {
        assertThat(validate().isSuccess()).isTrue();
        assertThat(Files.readAllLines(calls)).endsWith("build", "lint", "breaking", "format");
        assertThat(Files.readAllBytes(lock)).isEqualTo(before);
    }

    private static String missing(String module) {
        return "Failure: \"" + module + "\" declared in buf.yaml deps but not present in buf.lock;"
                + " run \"buf dep update\" to update the lock file";
    }

    private ValidationResult validate() throws IOException {
        return runner.validateLake(Lake.newBuilder().setName("lakes/lake").build(), false,
                BuildOperationMetadata.getDefaultInstance());
    }

    private static void assertFailure(ValidationResult result, String message) {
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getErrors().getErrors()).singleElement().satisfies(error -> {
            assertThat(error.getType()).isEqualTo(ValidationError.Type.DEPENDENCY);
            assertThat(error.getSeverity()).isEqualTo(ValidationError.Severity.ERROR);
            assertThat(error.getMessage()).isEqualTo(message);
        });
        PhaseStatus phase = result.getMetadata().getPhaseStatuses().getValidation();
        assertThat(phase.getStatus()).isEqualTo(PhaseStatus.Status.FAILED);
        assertThat(phase.getErrorMessage()).isEqualTo(message);
    }
}
