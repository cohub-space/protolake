package space.cohub.vdp.protolake.cli;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import picocli.CommandLine;
import protolake.v1.Lake;
import space.cohub.vdp.protolake.initializer.WorkspaceInitializer;
import space.cohub.vdp.protolake.util.LakeUtil;
import space.cohub.vdp.protolake.util.bazel.BazelCommand;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * {@code protolake pin} renders the workspace, runs {@code bazel run @maven//:pin}
 * with {@code REPIN=1} in the lake root, then renders again; a Bazel failure
 * exits non-zero, skips the second render and leaves {@code maven_install.json}
 * as it was. Plain JUnit, with hand-written fakes for the injected beans.
 */
class PinCommandTest {

    private static final String PINNED = "{\"version\":\"3\",\"artifacts\":{},\"dependencies\":{},\"repositories\":{}}\n";
    private static final String STALE = PINNED.replace("\"3\"", "\"2\"");
    private static final String UNSUPPORTED = PINNED.replace("\"3\"", "3");
    private static final String HALF_WRITTEN = "{\"version\": \"2\", \"artifa";

    @TempDir
    Path tmp;

    private Path root;
    private Path lock;
    private final List<String> steps = new ArrayList<>();
    private boolean resolveFails;
    private enum PinWrite { COMPLETE, PARTIAL_FAILURE, NOTHING, INVALID_FORMAT, REJECT_CONTENTS, DIRECTORY, DIRECTORY_AND_FAIL }

    private PinWrite write = PinWrite.COMPLETE;
    private boolean secondRenderFails;
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();
    private PrintStream originalOut;
    private PrintStream originalErr;

    @BeforeEach
    void setUp() throws IOException {
        root = Files.createDirectories(tmp.resolve("demo"));
        lock = root.resolve("maven_install.json");
        originalOut = System.out;
        originalErr = System.err;
        System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
        System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
    }

    @AfterEach
    void restoreStreams() {
        System.setOut(originalOut);
        System.setErr(originalErr);
    }

    @Test
    void noLock_rendersPinsWithRepinInTheLakeRoot_thenRendersWithTheNewLock() throws IOException {
        int exit = pin();

        assertThat(exit).as(output()).isZero();
        assertThat(steps).containsExactly(
                "render, lock empty",
                "bazel run @maven//:pin in " + root + " with {REPIN=1}, lock empty",
                "render, lock " + PINNED);
        assertThat(lock).hasContent(PINNED);
        assertThat(out.toString(StandardCharsets.UTF_8)).contains(
                "[protolake] The lake has no maven_install.json yet, so the pin starts from an empty one.",
                "[protolake] Pinned the lake's Maven artifacts in maven_install.json,"
                        + " resolved from Maven Central (https://repo1.maven.org/maven2).",
                "[protolake] Commit maven_install.json. Builds then check each download from the lake's"
                        + " @maven repository against its recorded SHA-256.");
    }

    @Test
    void staleLock_isKeptForTheRepin() throws IOException {
        Files.writeString(lock, STALE);

        int exit = pin();

        assertThat(exit).as(output()).isZero();
        assertThat(steps).containsExactly(
                "render, lock " + STALE,
                "bazel run @maven//:pin in " + root + " with {REPIN=1}, lock " + STALE,
                "render, lock " + PINNED);
        assertThat(lock).hasContent(PINNED);
    }

    @ParameterizedTest
    @ValueSource(strings = {HALF_WRITTEN, "{\"version\":\"2\"}", "{\"dependency_tree\":{}}"})
    void unrecognizedLockIsEmptiedSoThePinCanRun(String contents) throws IOException {
        Files.writeString(lock, contents);

        int exit = pin();

        assertThat(exit).as(output()).isZero();
        assertThat(steps).containsExactly(
                "render, lock empty",
                "bazel run @maven//:pin in " + root + " with {REPIN=1}, lock empty",
                "render, lock " + PINNED);
        assertThat(out.toString(StandardCharsets.UTF_8)).contains(
                "[protolake] maven_install.json has no recognized Maven lock format,"
                        + " so the pin starts from an empty one.");
    }

    @ParameterizedTest(name = "lock before the pin: {0}")
    @ValueSource(strings = {"none", "stale", "half-written"})
    void bazelFailure_exitsNonZero_skipsTheSecondRender_andPutsTheLockBack(String before) throws IOException {
        String content = switch (before) {
            case "stale" -> STALE;
            case "half-written" -> HALF_WRITTEN;
            default -> null;
        };
        if (content != null) {
            Files.writeString(lock, content);
        }
        write = PinWrite.PARTIAL_FAILURE;

        int exit = pin();

        assertThat(exit).as(output()).isNotZero();
        assertThat(steps).hasSize(2);
        assertThat(steps.get(0)).startsWith("render, ");
        assertThat(steps.get(1)).startsWith("bazel run @maven//:pin in " + root + " with {REPIN=1}");
        String stderr = err.toString(StandardCharsets.UTF_8);
        assertThat(stderr).contains(
                "[protolake] Pin failed at " + lock + ": java.io.IOException: Bazel command failed with exit code 1",
                "Error: coursier could not resolve io.grpc:grpc-api",
                " MODULE.bazel is rendered again by the next build."
                        + " Run ./protolakew pin again once the cause above is fixed.");
        if (content == null) {
            assertThat(lock).doesNotExist();
            assertThat(stderr).contains(
                    "Removed the maven_install.json the pin created; the lake has no lock, as before.");
        } else {
            assertThat(lock).hasContent(content);
            assertThat(stderr).contains("Put maven_install.json back as it was before the pin.");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", "unsupported"})
    void bazelSuccessWithoutALockFailsAndRestoresThePriorState(String initial) throws IOException {
        if (initial.equals("unsupported")) {
            Files.writeString(lock, UNSUPPORTED);
        }
        write = PinWrite.NOTHING;

        assertThat(pin()).as(output()).isEqualTo(1);
        assertThat(steps).hasSize(2);
        assertThat(err.toString(StandardCharsets.UTF_8)).contains(
                "[protolake] Could not verify the result of bazel run @maven//:pin at " + lock
                        + ": java.io.IOException: expected a rules_jvm_external lock in v1, v2 or v3 format");
        assertThat(out.toString(StandardCharsets.UTF_8)).doesNotContain("[protolake] Pinned", "[protolake] Commit");
        if (initial.equals("unsupported")) {
            assertThat(Files.readString(lock)).isEqualTo(UNSUPPORTED);
        } else {
            assertThat(lock).doesNotExist();
        }
    }

    @Test
    void unrecognizedBazelOutputRestoresThePreviousLock() throws IOException {
        Files.writeString(lock, STALE);
        write = PinWrite.INVALID_FORMAT;

        assertThat(pin()).as(output()).isEqualTo(1);
        assertThat(steps).hasSize(2);
        assertThat(Files.readString(lock)).isEqualTo(STALE);
        assertThat(err.toString(StandardCharsets.UTF_8)).contains("Could not verify the result of bazel run @maven//:pin",
                "Put maven_install.json back as it was before the pin.");
    }

    @Test
    void directoryAtLockPathReportsTheEntryAndTheReadFailure() throws IOException {
        Files.createDirectory(lock);
        IOException cause = assertThrows(IOException.class, () -> Files.readAllBytes(lock));

        assertThat(pin()).isEqualTo(1);
        assertThat(steps).isEmpty();
        assertThat(err.toString(StandardCharsets.UTF_8)).contains(
                "[protolake] Pin failed at " + lock + ": " + cause, "[protolake] Nothing was changed.");
    }

    @Test
    void rejectedLockKeptByTheFormatCheckCanBeRegeneratedAsDirected() throws IOException {
        String rejected = STALE.replace("\"artifacts\":{}", "\"artifacts\":{\"g:a\":{}}");
        Files.writeString(lock, rejected);
        write = PinWrite.REJECT_CONTENTS;

        assertThat(pin()).isEqualTo(1);
        assertThat(Files.readString(lock)).isEqualTo(rejected);
        assertThat(err.toString(StandardCharsets.UTF_8)).contains(
                "[protolake] Pin failed at " + lock + ": java.io.IOException: invalid artifact entry",
                "[protolake] maven_install.json is unchanged.",
                "If rules_jvm_external rejected the contents of " + lock
                        + ", delete that file and run ./protolakew pin to regenerate it.");

        Files.delete(lock);
        write = PinWrite.COMPLETE;
        assertThat(pin()).as(output()).isZero();
        assertThat(lock).hasContent(PINNED);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void failedRestoreFollowsTheOriginalFailure(boolean bazelFailed) {
        write = bazelFailed ? PinWrite.DIRECTORY_AND_FAIL : PinWrite.DIRECTORY;

        assertThat(pin()).isEqualTo(1);
        String stderr = err.toString(StandardCharsets.UTF_8);
        String first = bazelFailed ? "[protolake] Pin failed at " + lock + ": java.io.IOException: copy failed"
                : "[protolake] Could not verify the result of bazel run @maven//:pin at " + lock + ": ";
        String cleanup = "[protolake] Could not put maven_install.json back as it was before the pin at " + lock
                + ": java.nio.file.DirectoryNotEmptyException";
        assertThat(stderr).contains(first, cleanup);
        assertThat(stderr.indexOf(first)).isLessThan(stderr.indexOf(cleanup));
        assertThat(steps).hasSize(2);
    }

    @Test
    void secondRenderFailure_exitsNonZero_andKeepsTheNewLock() throws IOException {
        secondRenderFails = true;

        int exit = pin();

        assertThat(exit).as(output()).isNotZero();
        assertThat(steps).hasSize(3);
        assertThat(lock).hasContent(PINNED);
        assertThat(err.toString(StandardCharsets.UTF_8)).contains(
                "[protolake] The pin wrote maven_install.json, but rendering the workspace again failed at "
                        + root + ": java.io.IOException: disk full\n",
                "[protolake] The next build renders MODULE.bazel with the lock; commit maven_install.json.");
    }

    @Test
    void lakeNotFound_exitsNonZero_beforeAnyStep() {
        resolveFails = true;

        int exit = pin();

        assertThat(exit).as(output()).isNotZero();
        assertThat(steps).isEmpty();
        assertThat(lock).doesNotExist();
        assertThat(err.toString(StandardCharsets.UTF_8)).contains(
                "[protolake] Pin failed at " + root.resolve("lake.yaml") + ": java.io.IOException: No lake.yaml found in "
                        + root + "\n",
                "[protolake] Nothing was changed.");
    }

    @Test
    void isLock_recognizesTheSupportedFormats() {
        assertThat(PinCommand.isLock(STALE.getBytes(StandardCharsets.UTF_8))).isTrue();
        String v1 = "{\"dependency_tree\":{\"version\":\"0.1.0\",\"dependencies\":[{\"coord\":\"g:a:1\"}]}}";
        assertThat(PinCommand.isLock(v1.getBytes(StandardCharsets.UTF_8))).isTrue();
        assertThat(PinCommand.isLock(PINNED.getBytes(StandardCharsets.UTF_8))).isTrue();
        for (String invalid : List.of(UNSUPPORTED, STALE.replace("\"2\"", "\"4\""),
                STALE.replace("\"artifacts\"", "\"Artifacts\""), STALE.replace("\"dependencies\"", "\"deps\""),
                STALE.replace("\"repositories\"", "\"repos\""), STALE.replace("\"artifacts\":{}", "\"artifacts\":null"),
                "{\"dependency_tree\":{}}", v1.replace("0.1.0", "1"), v1.replace("[{\"coord\":\"g:a:1\"}]", "[]"))) {
            assertThat(PinCommand.isLock(invalid.getBytes(StandardCharsets.UTF_8))).as(invalid).isFalse();
        }
        assertThat(PinCommand.isLock((PINNED + " trailing").getBytes(StandardCharsets.UTF_8))).isFalse();
        assertThat(PinCommand.isLock(new byte[0])).isFalse();
        assertThat(PinCommand.isLock(HALF_WRITTEN.getBytes(StandardCharsets.UTF_8))).isFalse();
        assertThat(PinCommand.isLock("{}".getBytes(StandardCharsets.UTF_8))).isFalse();
        assertThat(PinCommand.isLock("{\"version\": \"2\"} trailing".getBytes(StandardCharsets.UTF_8))).isFalse();
        assertThat(PinCommand.isLock("<<<<<<< HEAD\n".getBytes(StandardCharsets.UTF_8))).isFalse();
    }

    private int pin() {
        Lake lake = Lake.newBuilder().setName(LakeUtil.toResourceName("demo")).build();
        PinCommand command = new PinCommand();
        command.basePath = tmp.toString();
        command.lakeResolver = new LakeResolver() {
            @Override
            public Lake resolveLake(Path lakePath) throws IOException {
                assertThat(lakePath).isEqualTo(root);
                if (resolveFails) {
                    throw new IOException("No lake.yaml found in " + lakePath);
                }
                return lake;
            }
        };
        command.workspaceInitializer = new WorkspaceInitializer() {
            @Override
            public void initializeWorkspace(Lake renderedLake) throws IOException {
                steps.add("render, lock " + lockState());
                if (secondRenderFails && steps.size() == 3) {
                    throw new IOException("disk full");
                }
            }
        };
        command.bazelCommand = new BazelCommand() {
            @Override
            public String runWithOutput(Path workingDir, Map<String, String> env, String... args) throws IOException {
                steps.add("bazel " + String.join(" ", args) + " in " + workingDir + " with " + env
                        + ", lock " + lockState());
                switch (write) {
                    case COMPLETE -> Files.writeString(lock, PINNED);
                    case NOTHING -> { }
                    case INVALID_FORMAT -> Files.writeString(lock, UNSUPPORTED);
                    case REJECT_CONTENTS -> throw new IOException("invalid artifact entry");
                    case PARTIAL_FAILURE -> {
                        Files.writeString(lock, "{\"vers");
                        throw new IOException("Bazel command failed with exit code 1\n"
                                + "Error: coursier could not resolve io.grpc:grpc-api");
                    }
                    case DIRECTORY, DIRECTORY_AND_FAIL -> {
                        Files.delete(lock);
                        Files.createDirectory(lock);
                        Files.createFile(lock.resolve("child"));
                        if (write == PinWrite.DIRECTORY_AND_FAIL) {
                            throw new IOException("copy failed");
                        }
                    }
                }
                return "Successfully pinned resolved artifacts for @maven";
            }
        };
        return new CommandLine(command).execute("--lake-path", root.toString());
    }

    private String lockState() throws IOException {
        if (!Files.exists(lock)) {
            return "absent";
        }
        String content = Files.readString(lock);
        return content.isEmpty() ? "empty" : content;
    }

    private String output() {
        return "stdout:\n" + out.toString(StandardCharsets.UTF_8) + "\nstderr:\n" + err.toString(StandardCharsets.UTF_8);
    }
}
