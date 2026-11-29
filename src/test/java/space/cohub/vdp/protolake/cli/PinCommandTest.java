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

/**
 * {@code protolake pin} renders the workspace, runs {@code bazel run @maven//:pin}
 * with {@code REPIN=1} in the lake root, then renders again; a Bazel failure
 * exits non-zero, skips the second render and leaves {@code maven_install.json}
 * as it was. Plain JUnit, with hand-written fakes for the injected beans.
 */
class PinCommandTest {

    private static final String PINNED = "{\"version\": \"2\", \"artifacts\": {\"pinned\": {}}}\n";
    private static final String STALE = "{\"version\": \"2\", \"artifacts\": {\"stale\": {}}}\n";
    private static final String HALF_WRITTEN = "{\"version\": \"2\", \"artifa";

    @TempDir
    Path tmp;

    private Path root;
    private Path lock;
    private final List<String> steps = new ArrayList<>();
    private boolean resolveFails;
    private boolean bazelFails;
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
                "[protolake] Commit maven_install.json: builds then check each Maven artifact they download"
                        + " against the sha256 it records.");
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

    @Test
    void halfWrittenLock_isEmptiedSoThePinCanRun() throws IOException {
        Files.writeString(lock, HALF_WRITTEN);

        int exit = pin();

        assertThat(exit).as(output()).isZero();
        assertThat(steps).containsExactly(
                "render, lock empty",
                "bazel run @maven//:pin in " + root + " with {REPIN=1}, lock empty",
                "render, lock " + PINNED);
        assertThat(out.toString(StandardCharsets.UTF_8)).contains(
                "[protolake] maven_install.json is not a lock rules_jvm_external can read,"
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
        bazelFails = true;

        int exit = pin();

        assertThat(exit).as(output()).isNotZero();
        assertThat(steps).hasSize(2);
        assertThat(steps.get(0)).startsWith("render, ");
        assertThat(steps.get(1)).startsWith("bazel run @maven//:pin in " + root + " with {REPIN=1}");
        String stderr = err.toString(StandardCharsets.UTF_8);
        assertThat(stderr).contains(
                "[protolake] Pin failed: Bazel command failed with exit code 1",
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

    @Test
    void secondRenderFailure_exitsNonZero_andKeepsTheNewLock() throws IOException {
        secondRenderFails = true;

        int exit = pin();

        assertThat(exit).as(output()).isNotZero();
        assertThat(steps).hasSize(3);
        assertThat(lock).hasContent(PINNED);
        assertThat(err.toString(StandardCharsets.UTF_8)).contains(
                "[protolake] The pin wrote maven_install.json, but rendering the workspace again failed: disk full\n",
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
                "[protolake] Pin failed: No lake.yaml found in " + root + "\n",
                "[protolake] Nothing was changed.");
    }

    @Test
    void isLock_acceptsAJsonObjectWithALockMarker_only() {
        assertThat(PinCommand.isLock(STALE.getBytes(StandardCharsets.UTF_8))).isTrue();
        assertThat(PinCommand.isLock("{\"dependency_tree\": {}}".getBytes(StandardCharsets.UTF_8))).isTrue();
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
                if (bazelFails) {
                    // As rules_jvm_external's pin.sh would leave it if its copy stopped part way.
                    Files.writeString(lock, "{\"vers");
                    throw new IOException("Bazel command failed with exit code 1\n"
                            + "Error: coursier could not resolve io.grpc:grpc-api");
                }
                Files.writeString(lock, PINNED);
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
