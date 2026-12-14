package space.cohub.vdp.protolake.cli;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import picocli.CommandLine;
import protolake.v1.Lake;
import space.cohub.vdp.protolake.initializer.WorkspaceInitializer;
import protolake.v1.BuildOperationMetadata;
import space.cohub.vdp.protolake.model.ValidationError;
import space.cohub.vdp.protolake.util.git.GitCommand;
import space.cohub.vdp.protolake.pipeline.BufLocks;
import space.cohub.vdp.protolake.util.LakeUtil;
import space.cohub.vdp.protolake.util.bazel.BazelCommand;
import space.cohub.vdp.protolake.util.buf.BufCommand;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.FileChannel;
import java.nio.channels.ServerSocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.spi.FileSystemProvider;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@code protolake pin} renders the workspace, rewrites {@code buf.lock} with
 * buf dep update, runs {@code bazel run @maven//:pin} with
 * {@code REPIN=1} in the lake root and reads {@code maven_install.json} back,
 * then renders again. A failure during pinning before that render reports the
 * result of restoring each lock and exits 1. Plain JUnit: hand-written fakes
 * stand in for the injected beans and external commands.
 */
class PinCommandTest {

    private static final String PINNED = "{\"version\":\"3\",\"artifacts\":{},\"dependencies\":{},\"repositories\":{}}\n";
    private static final String STALE = PINNED.replace("\"3\"", "\"2\"");
    private static final String UNSUPPORTED = PINNED.replace("\"3\"", "3");
    private static final String HALF_WRITTEN = "{\"version\": \"2\", \"artifa";
    private static final String GOOGLEAPIS = "buf.build/googleapis/googleapis";
    private static final String BUF_PINNED = "version: v1\ndeps:\n  - remote: buf.build\n    owner: googleapis\n"
            + "    repository: googleapis\n    commit: c17df5b2beca46928cc87d5656bd5343\n";
    private static final String PORT_LOCK = "version: v1\ndeps:\n  - remote: bsr.corp.example:8443\n    owner: acme\n"
            + "    repository: common\n    commit: c17df5b2beca46928cc87d5656bd5343\n";
    private static final String BUF_STALE = BUF_PINNED.replace("c17df5b2", "0000aaaa");
    private static final String BUF_UNPARSEABLE = "version: v1\ndeps: [\n";
    private static final String RETRY = "[protolake] MODULE.bazel is rendered again by the next build."
            + " Run ./protolakew pin again once the cause above is fixed.";

    @TempDir
    Path tmp;

    private Path root;
    private Path lock;
    private Path bufLock;
    private final List<String> steps = new ArrayList<>();
    private boolean resolveFails;
    private enum PinWrite {
        COMPLETE, PARTIAL_FAILURE, NOTHING, INVALID_FORMAT, REJECT_CONTENTS, DIRECTORY, DIRECTORY_AND_FAIL, DANGLING_LINK,
        REMOVED
    }

    private PinWrite write = PinWrite.COMPLETE;
    /** What the stand-in for buf dep update does in the directory it runs in. */
    private enum BufWrite { PINNED, PORT, WRITE_THROUGH_LINK, EMPTY_LOCK, NOTHING, PARTIAL_FAILURE, DIRECTORY_AND_FAIL }

    private BufWrite bufWrite = BufWrite.PINNED;
    private boolean firstRenderFails;
    private boolean secondRenderFails;
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();
    private PrintStream originalOut;
    private PrintStream originalErr;

    @BeforeEach
    void setUp() throws IOException {
        root = Files.createDirectories(tmp.resolve("demo"));
        lock = root.resolve("maven_install.json");
        bufLock = root.resolve("buf.lock");
        Files.writeString(root.resolve("demo.proto"), "syntax = \"proto3\";\n");
        Files.writeString(root.resolve("buf.yaml"), "version: v1\ndeps:\n  - " + GOOGLEAPIS + "\n");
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
    void noLocks_rendersUpdatesBufPinsWithRepinInTheLakeRoot_thenRendersWithTheNewLock() throws IOException {
        int exit = pin();

        assertThat(exit).as(output()).isZero();
        assertThat(steps).containsExactly(
                "render, lock empty",
                "buf dep update in " + root + ", buf.lock absent",
                "bazel run @maven//:pin in " + root + " with {REPIN=1}, lock empty",
                "render, lock " + PINNED);
        assertThat(lock).hasContent(PINNED);
        assertThat(bufLock).hasContent(BUF_PINNED);
        assertThat(out.toString(StandardCharsets.UTF_8)).contains(
                "[protolake] The lake has no maven_install.json yet, so the pin starts from an empty one.",
                "[protolake] Created buf.lock.\n",
                "[protolake] Completed buf dep update.\n",
                "[protolake] Pinned the lake's Maven artifacts in maven_install.json,"
                        + " resolved from Maven Central (https://repo1.maven.org/maven2).",
                "[protolake] Commit maven_install.json and buf.lock. Builds then check each download from the lake's"
                        + " @maven repository against its recorded SHA-256.\n");
    }

    @Test
    void pinLeavesARegistryOnAPortToBuf() throws IOException {
        String port = "bsr.corp.example:8443/acme/common";
        Files.writeString(root.resolve("buf.yaml"), "version: v1\ndeps:\n  - " + port + "\n");
        bufWrite = BufWrite.PORT;

        assertThat(pin()).as(output()).isZero();
        assertThat(steps).containsExactly("render, lock empty", "buf dep update in " + root + ", buf.lock absent",
                "bazel run @maven//:pin in " + root + " with {REPIN=1}, lock empty", "render, lock " + PINNED);
        assertThat(out.toString(StandardCharsets.UTF_8).lines().filter(line -> line.contains(port)).toList())
                .isEmpty();
        assertThat(bufLock).hasContent(PORT_LOCK);
        assertThat(lock).hasContent(PINNED);
        assertThat(output()).contains("Commit maven_install.json and buf.lock.").doesNotContain("buf.lock does not pin");
    }

    @Test
    void pinInAnEmptyModuleNamesTheMissingProtoAndSucceedsAfterAddingOne() throws IOException {
        Files.delete(root.resolve("demo.proto"));
        assertThat(pin()).as(output()).isEqualTo(1);
        assertThat(err.toString(StandardCharsets.UTF_8)).contains("Failure: Module \"path: \".\"\" had no .proto files");
        assertThat(bufLock).doesNotExist();
        assertThat(lock).doesNotExist();

        Files.writeString(root.resolve("demo.proto"), "syntax = \"proto3\";\n");
        assertThat(pin()).as(output()).isZero();
        assertThat(bufLock).hasContent(BUF_PINNED);
        assertThat(lock).hasContent(PINNED);
    }

    @Test
    void staleLocks_areKeptForTheRefresh() throws IOException {
        Files.writeString(lock, STALE);
        Files.writeString(bufLock, BUF_STALE);

        int exit = pin();

        assertThat(exit).as(output()).isZero();
        assertThat(steps).containsExactly(
                "render, lock " + STALE,
                "buf dep update in " + root + ", buf.lock " + BUF_STALE,
                "bazel run @maven//:pin in " + root + " with {REPIN=1}, lock " + STALE,
                "render, lock " + PINNED);
        assertThat(lock).hasContent(PINNED);
        assertThat(bufLock).hasContent(BUF_PINNED);
    }

    @Test
    void aBufYamlWithoutDeps_needsNoBufLock_andPinNamesOnlyTheMavenLock() throws IOException {
        Files.writeString(root.resolve("buf.yaml"), "version: v1\n");
        bufWrite = BufWrite.NOTHING;

        assertThat(pin()).as(output()).isZero();
        assertThat(bufLock).doesNotExist();
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertThat(stdout).doesNotContain("buf.lock").contains("[protolake] Commit maven_install.json."
                + " Builds then check each download from the lake's @maven repository against its recorded SHA-256.\n");
    }

    @ParameterizedTest(name = "no deps, buf.lock {0}")
    @ValueSource(strings = {"created", "rewritten", "removed", "identical"})
    void successListsTheActualBufLockChangeWithoutDeps(String state) throws IOException {
        String emptyLock = "# Generated by buf. DO NOT EDIT.\nversion: v1\n";
        Files.writeString(root.resolve("buf.yaml"), "version: v1\n");
        bufWrite = BufWrite.EMPTY_LOCK;
        String account = switch (state) {
            case "created" -> "Created buf.lock.";
            case "rewritten" -> {
                Files.writeString(bufLock, BUF_STALE);
                yield "Rewrote buf.lock.";
            }
            case "removed" -> {
                Files.writeString(bufLock, BUF_UNPARSEABLE);
                bufWrite = BufWrite.NOTHING;
                yield "Removed buf.lock.";
            }
            case "identical" -> {
                Files.writeString(bufLock, emptyLock);
                yield null;
            }
            default -> throw new AssertionError(state);
        };

        assertThat(pin()).as(output()).isZero();
        String stdout = out.toString(StandardCharsets.UTF_8);
        if (account == null) {
            assertThat(stdout).contains("Commit maven_install.json.").doesNotContain("buf.lock");
        } else {
            assertThat(stdout).contains("[protolake] " + account, "Commit maven_install.json and buf.lock.");
        }
        if (state.equals("removed")) {
            assertThat(bufLock).doesNotExist();
        } else {
            assertThat(Files.readString(bufLock)).isEqualTo(emptyLock);
        }
    }

    @Test
    void identicalBufLockWithDepsIsOmittedFromTheSuccessAccount() throws IOException {
        Files.writeString(bufLock, BUF_PINNED);

        assertThat(pin()).as(output()).isZero();
        assertThat(out.toString(StandardCharsets.UTF_8)).contains("[protolake] Completed buf dep update.\n",
                "[protolake] Commit maven_install.json."
                + " Builds then check each download from the lake's @maven repository against its recorded SHA-256.\n").doesNotContain("buf.lock");
    }

    @Test
    void successfulReplacementOfALinkIsReportedEvenWithIdenticalBytes() throws IOException {
        Path target = Files.writeString(tmp.resolve("elsewhere.lock"), BUF_PINNED);
        Path relative = root.relativize(target);
        Files.createSymbolicLink(bufLock, relative);

        assertThat(pin()).as(output()).isZero();
        assertThat(Files.isSymbolicLink(bufLock)).isFalse();
        assertThat(Files.readString(target)).isEqualTo(BUF_PINNED);
        assertThat(out.toString(StandardCharsets.UTF_8)).contains(
                "Replaced buf.lock (a link to " + relative + ") with a regular file.",
                "Commit maven_install.json and buf.lock.");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void successReportsTheLostHardLinkEvenWithIdenticalBytes(boolean identical) throws IOException {
        String original = identical ? BUF_PINNED : BUF_STALE;
        Path other = Files.writeString(tmp.resolve("shared.lock"), original);
        Files.createLink(bufLock, other);

        assertThat(pin()).as(output()).isZero();
        assertThat(Files.isSameFile(bufLock, other)).isFalse();
        assertThat(Files.readString(other)).isEqualTo(original);
        assertThat(Files.readString(bufLock)).isEqualTo(BUF_PINNED);
        String stdout = out.toString(StandardCharsets.UTF_8);
        assertThat(stdout).contains("[protolake] buf.lock no longer shares the original hard link.");
        if (identical) {
            assertThat(stdout).contains("Commit maven_install.json.").doesNotContain("Rewrote buf.lock.");
        } else {
            assertThat(stdout).contains("Rewrote buf.lock.", "Commit maven_install.json and buf.lock.");
        }
    }

    enum FailingStep { FIRST_RENDER, BUF_UPDATE, BAZEL, MAVEN_READ_BACK }

    static Stream<Arguments> failures() {
        List<Arguments> cases = new ArrayList<>();
        for (FailingStep step : FailingStep.values()) {
            cases.add(Arguments.of(step, false));
            cases.add(Arguments.of(step, true));
        }
        return cases.stream();
    }

    @ParameterizedTest(name = "fails at {0}, locks before: {1}")
    @MethodSource("failures")
    void aFailureAtEachStep_exitsOne_printsItFirst_andLeavesBothLocksAsTheyWere(FailingStep failing, boolean locked)
            throws IOException {
        if (locked) {
            Files.writeString(lock, STALE);
            Files.writeString(bufLock, BUF_STALE);
        }
        firstRenderFails = failing == FailingStep.FIRST_RENDER;
        bufWrite = switch (failing) {
            case BUF_UPDATE -> BufWrite.PARTIAL_FAILURE;
            default -> BufWrite.PINNED;
        };
        write = switch (failing) {
            case BAZEL -> PinWrite.PARTIAL_FAILURE;
            case MAVEN_READ_BACK -> PinWrite.INVALID_FORMAT;
            default -> PinWrite.COMPLETE;
        };

        assertThat(pin()).as(output()).isEqualTo(1);

        String first = switch (failing) {
            case FIRST_RENDER -> "[protolake] Pin failed at " + lock + ": java.io.IOException: render failed";
            case BUF_UPDATE -> "[protolake] Pin failed at " + bufLock
                    + ": java.io.IOException: buf dep update failed with exit code 1: Failure: no route to buf.build";
            case BAZEL -> "[protolake] Pin failed at " + lock + ": java.io.IOException: Bazel command failed";
            case MAVEN_READ_BACK -> "[protolake] Could not verify the result of bazel run @maven//:pin at " + lock;
        };
        boolean mavenTouched = failing == FailingStep.BAZEL || failing == FailingStep.MAVEN_READ_BACK;
        String mavenAccount = "[protolake] " + (locked
                ? mavenTouched ? "Put maven_install.json back as it was before the pin." : "maven_install.json is unchanged."
                : "Removed the maven_install.json the pin created; the lake has none, as before.");
        boolean bufTouched = failing != FailingStep.FIRST_RENDER;
        String bufAccount = "[protolake] " + (locked
                ? bufTouched ? "Put buf.lock back as it was before the pin." : "buf.lock is unchanged."
                : bufTouched ? "Removed the buf.lock the pin created; the lake has none, as before."
                        : "The lake has no buf.lock, as before.");
        String stderr = err.toString(StandardCharsets.UTF_8);
        assertThat(stderr).as(output()).startsWith(first).containsSubsequence(first, mavenAccount, bufAccount, RETRY);
        if (locked) {
            assertThat(lock).hasContent(STALE);
            assertThat(bufLock).hasContent(BUF_STALE);
        } else {
            assertThat(lock).doesNotExist();
            assertThat(bufLock).doesNotExist();
        }
        assertThat(out.toString(StandardCharsets.UTF_8)).doesNotContain("[protolake] Pinned", "[protolake] Commit");
        List<String> ran = steps.stream().map(step -> step.substring(0, step.indexOf(' '))).toList();
        assertThat(ran).as("the steps up to the failure, in order, and no second render")
                .isEqualTo(List.of("render,", "buf", "bazel").subList(0, switch (failing) {
                    case FIRST_RENDER -> 1;
                    case BUF_UPDATE -> 2;
                    case BAZEL, MAVEN_READ_BACK -> 3;
                }));
    }

    @Test
    void unreadableBufLock_stopsBeforeAnyStep_namingThePathAndTheCause() throws IOException {
        Files.writeString(lock, STALE);
        Files.createDirectory(bufLock);
        IOException cause = assertThrows(IOException.class, () -> Files.readAllBytes(bufLock));

        assertThat(pin()).isEqualTo(1);
        assertThat(steps).isEmpty();
        assertThat(lock).hasContent(STALE);
        assertThat(err.toString(StandardCharsets.UTF_8)).contains(
                "[protolake] Pin failed at " + bufLock + ": " + cause
                        + " (move it aside, then run ./protolakew pin again)\n", "[protolake] Nothing was changed.");

        Files.move(bufLock, tmp.resolve("saved-directory"));
        assertThat(pin()).as(output()).isZero();
        assertThat(steps).contains("buf dep update in " + root + ", buf.lock absent");
        assertThat(bufLock).hasContent(BUF_PINNED);
    }

    @Test
    void bufLockLinkToASpecialFileIsRefusedBeforeRunningBuf() throws IOException {
        Files.createSymbolicLink(bufLock, Path.of("/dev/null"));

        assertThat(pin()).isEqualTo(1);
        assertThat(steps).isEmpty();
        assertThat(err.toString(StandardCharsets.UTF_8)).contains("Pin failed at " + bufLock
                + ": java.io.IOException: Expected a regular file or a link to one"
                + " (move it aside, then run ./protolakew pin again)\n", "Nothing was changed.");
        assertThat(bufLock).isSymbolicLink();
    }

    @Test
    void unparseableBufLock_isSetAside_soBufWritesANewOne() throws IOException {
        Files.writeString(bufLock, BUF_UNPARSEABLE);

        assertThat(pin()).as(output()).isZero();
        assertThat(steps).contains("buf dep update in " + root + ", buf.lock absent");
        assertThat(bufLock).hasContent(BUF_PINNED);
        assertThat(out.toString(StandardCharsets.UTF_8)).contains(
                "[protolake] buf.lock cannot be parsed as a v1 or v2 lock, so buf dep update starts without one.");
    }

    @ParameterizedTest
    @CsvSource({"rw-------, true", "rw-------, false", "rw-r-----, false"})
    void unparseableBufLock_setAside_isPutBackWhenALaterStepFails(String mode, boolean hasDeps) throws IOException {
        Files.writeString(bufLock, BUF_UNPARSEABLE);
        var permissions = PosixFilePermissions.fromString(mode);
        Files.setPosixFilePermissions(bufLock, permissions);
        if (!hasDeps) {
            Files.writeString(root.resolve("buf.yaml"), "version: v1\n");
            bufWrite = BufWrite.NOTHING;
        }
        write = PinWrite.PARTIAL_FAILURE;

        assertThat(pin()).isEqualTo(1);
        assertThat(bufLock).hasContent(BUF_UNPARSEABLE);
        assertThat(Files.getPosixFilePermissions(bufLock)).isEqualTo(permissions);
        assertThat(err.toString(StandardCharsets.UTF_8)).contains("[protolake] Put buf.lock back as it was before the pin.");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aReplacedBufLockLinkIsRestoredAndItsTargetIsUnchanged(boolean relative) throws IOException {
        Path target = Files.writeString(tmp.resolve("elsewhere.lock"), BUF_UNPARSEABLE);
        Path linkText = relative ? root.relativize(target) : target;
        Files.createSymbolicLink(bufLock, linkText);
        bufWrite = BufWrite.PARTIAL_FAILURE;

        assertThat(pin()).isEqualTo(1);
        assertThat(bufLock).isSymbolicLink();
        assertThat(Files.readSymbolicLink(bufLock)).isEqualTo(linkText);
        assertThat(target).hasContent(BUF_UNPARSEABLE);
        assertThat(out.toString(StandardCharsets.UTF_8)).doesNotContain("cannot be parsed");
        assertThat(err.toString(StandardCharsets.UTF_8)).contains("[protolake] If buf rejected the contents of "
                + bufLock + ", delete that file and run ./protolakew pin to regenerate it.");
    }

    @Test
    void rollbackReportsWhenTheUpdateWroteThroughTheLink() throws IOException {
        Path target = Files.writeString(tmp.resolve("elsewhere.lock"), BUF_STALE);
        Path relative = root.relativize(target);
        Files.createSymbolicLink(bufLock, relative);
        bufWrite = BufWrite.WRITE_THROUGH_LINK;
        write = PinWrite.PARTIAL_FAILURE;

        assertThat(pin()).as(output()).isEqualTo(1);
        assertThat(Files.readSymbolicLink(bufLock)).isEqualTo(relative);
        assertThat(Files.readString(target)).isEqualTo(BUF_PINNED);
        assertThat(err.toString(StandardCharsets.UTF_8)).contains("Restored buf.lock as a link to " + relative
                + ", but its target's contents have changed.");
    }

    @Test
    void failedPinRestoresModeWhenBufReplacedAFileWithIdenticalBytes() throws IOException {
        var permissions = PosixFilePermissions.fromString("rw-r-----");
        Files.writeString(bufLock, BUF_PINNED);
        Files.setPosixFilePermissions(bufLock, permissions);
        write = PinWrite.PARTIAL_FAILURE;

        assertThat(pin()).isEqualTo(1);
        assertThat(Files.readString(bufLock)).isEqualTo(BUF_PINNED);
        assertThat(Files.getPosixFilePermissions(bufLock)).isEqualTo(permissions);
        assertThat(err.toString(StandardCharsets.UTF_8)).contains("Put buf.lock back as it was before the pin.");
    }

    @Test
    void replacingAHardLinkReportsTheLostConnectionOnRollback() throws IOException {
        Path other = Files.writeString(tmp.resolve("shared.lock"), BUF_STALE);
        Files.createLink(bufLock, other);
        write = PinWrite.PARTIAL_FAILURE;

        assertThat(pin()).isEqualTo(1);
        assertThat(Files.readString(bufLock)).isEqualTo(BUF_STALE);
        assertThat(Files.readString(other)).isEqualTo(BUF_STALE);
        assertThat(Files.isSameFile(bufLock, other)).isFalse();
        assertThat(err.toString(StandardCharsets.UTF_8)).contains(
                "Restored buf.lock's contents and mode, but it no longer shares the original hard link.");
    }

    @Test
    void failedPinRestoresADanglingBufLockLink() throws IOException {
        Path missing = Path.of("missing.lock");
        Files.createSymbolicLink(bufLock, missing);
        write = PinWrite.PARTIAL_FAILURE;

        assertThat(pin()).isEqualTo(1);
        assertThat(Files.readSymbolicLink(bufLock)).isEqualTo(missing);
        assertThat(root.resolve(missing)).doesNotExist();
        assertThat(err.toString(StandardCharsets.UTF_8)).contains("Put buf.lock back as it was before the pin.");
    }

    @Test
    void keptBufLockThatBufRejects_namesTheDeleteRemedy_whichWorks() throws IOException {
        Files.writeString(bufLock, BUF_STALE);
        bufWrite = BufWrite.PARTIAL_FAILURE;

        assertThat(pin()).isEqualTo(1);
        assertThat(bufLock).hasContent(BUF_STALE);
        String stderr = err.toString(StandardCharsets.UTF_8);
        assertThat(stderr).contains("[protolake] If buf rejected the contents of " + bufLock
                + ", delete that file and run ./protolakew pin to regenerate it.");
        assertThat(stderr).doesNotContain("rules_jvm_external");

        Files.delete(bufLock);
        bufWrite = BufWrite.PINNED;
        assertThat(pin()).as(output()).isZero();
        assertThat(bufLock).hasContent(BUF_PINNED);
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "lacking", "unparseable"})
    void validationsPinAdviceRepairsTheLock(String state) throws IOException {
        BufCommand buf = mock(BufCommand.class);
        BufCommand.BufResult ok = new BufCommand.BufResult(0, List.of(), List.of());
        when(buf.lint(any(), any())).thenReturn(ok);
        when(buf.format(any(), org.mockito.ArgumentMatchers.eq(true))).thenReturn(ok);
        GitCommand git = mock(GitCommand.class);
        when(git.getCurrentCommit(root)).thenThrow(new IOException("no history"));
        var runner = BufLocks.runner(tmp, buf, git);
        Lake lake = Lake.newBuilder().setName("lakes/demo").build();
        if (!state.equals("missing")) {
            Files.writeString(bufLock, state.equals("lacking") ? "version: v1\n" : BUF_UNPARSEABLE);
            // buf 1.72.0 build, 0016 and 0046.
            String line = state.equals("lacking")
                    ? "Failure: \"buf.build/googleapis/googleapis\" declared in buf.yaml deps but not present in buf.lock;"
                            + " run \"buf dep update\" to update the lock file"
                    : "Failure: decode buf.lock: yaml: line 2: did not find expected node content";
            when(buf.build(root)).thenReturn(new BufCommand.BufResult(1, List.of(), List.of(line)));
        }
        var refused = runner.validateLake(lake, false, BuildOperationMetadata.getDefaultInstance());
        assertThat(refused.isSuccess()).isFalse();
        assertThat(refused.getErrors().getErrors()).singleElement().satisfies(error -> {
            assertThat(error.getSeverity()).isEqualTo(ValidationError.Severity.ERROR);
            assertThat(error.getMessage()).endsWith(
                    "Run ./protolakew pin in the lake and commit buf.lock and any other lock changes it lists.");
        });

        assertThat(pin()).as(output()).isZero();
        assertThat(Files.readString(bufLock)).isEqualTo(BUF_PINNED);
        assertThat(out.toString(StandardCharsets.UTF_8)).contains("[protolake] Commit maven_install.json and buf.lock.");
        when(buf.build(root)).thenReturn(ok);
        assertThat(runner.validateLake(lake, false, BuildOperationMetadata.getDefaultInstance()).isSuccess()).isTrue();
    }

    @Test
    void failedBufLockRestore_followsTheFailure_andTheMavenLockIsStillPutBack() throws IOException {
        Files.writeString(lock, STALE);
        bufWrite = BufWrite.DIRECTORY_AND_FAIL;

        assertThat(pin()).isEqualTo(1);
        String stderr = err.toString(StandardCharsets.UTF_8);
        String first = "[protolake] Pin failed at " + bufLock + ": java.io.IOException: buf dep update failed";
        String cleanup = "[protolake] Could not put buf.lock back as it was before the pin at " + bufLock
                + ": java.nio.file.DirectoryNotEmptyException";
        assertThat(stderr).startsWith(first)
                .containsSubsequence(first, "[protolake] maven_install.json is unchanged.", cleanup, RETRY);
        assertThat(lock).hasContent(STALE);
    }

    @Test
    void failedRestoreOfAnExistingBufLockNamesItsOriginalKind() throws IOException {
        Files.writeString(bufLock, BUF_STALE);
        Files.setPosixFilePermissions(bufLock, PosixFilePermissions.fromString("rw-r-----"));
        bufWrite = BufWrite.DIRECTORY_AND_FAIL;

        assertThat(pin()).as(output()).isEqualTo(1);
        assertThat(err.toString(StandardCharsets.UTF_8)).containsSubsequence(
                "buf dep update failed", "Could not put buf.lock back as it was before the pin at " + bufLock,
                "Before the pin it was a regular file with mode 0640.", RETRY);
    }

    @ParameterizedTest
    @ValueSource(strings = {HALF_WRITTEN, "{\"version\":\"2\"}", "{\"dependency_tree\":{}}"})
    void unrecognizedLockIsEmptiedSoThePinCanRun(String contents) throws IOException {
        Files.writeString(lock, contents);

        int exit = pin();

        assertThat(exit).as(output()).isZero();
        assertThat(steps).containsExactly(
                "render, lock empty",
                "buf dep update in " + root + ", buf.lock absent",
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
        assertThat(steps).hasSize(3);
        assertThat(steps.get(0)).startsWith("render, ");
        assertThat(steps.get(2)).startsWith("bazel run @maven//:pin in " + root + " with {REPIN=1}");
        String stderr = err.toString(StandardCharsets.UTF_8);
        assertThat(stderr).contains(
                "[protolake] Pin failed at " + lock + ": java.io.IOException: Bazel command failed with exit code 1",
                "Error: coursier could not resolve io.grpc:grpc-api",
                RETRY);
        if (content == null) {
            assertThat(lock).doesNotExist();
            assertThat(stderr).contains(
                    "Removed the maven_install.json the pin created; the lake has none, as before.");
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
        assertThat(steps).hasSize(3);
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

    @ParameterizedTest(name = "lock before the pin: {0}")
    @ValueSource(strings = {"none", "stale"})
    void bazelSuccessThatRemovesTheLockFailsOnReadBackAndRestoresThePriorState(String initial) throws IOException {
        if (initial.equals("stale")) {
            Files.writeString(lock, STALE);
        }
        write = PinWrite.REMOVED;

        assertThat(pin()).as(output()).isEqualTo(1);
        assertThat(steps).hasSize(3);
        assertThat(err.toString(StandardCharsets.UTF_8)).contains(
                "[protolake] Could not verify the result of bazel run @maven//:pin at " + lock
                        + ": java.nio.file.NoSuchFileException: " + lock + "\n",
                initial.equals("stale") ? "[protolake] Put maven_install.json back as it was before the pin."
                        : "[protolake] The lake has no maven_install.json, as before.");
        assertThat(out.toString(StandardCharsets.UTF_8)).doesNotContain("[protolake] Pinned", "[protolake] Commit");
        if (initial.equals("stale")) {
            assertThat(lock).hasContent(STALE);
        } else {
            assertThat(lock).doesNotExist();
        }
    }

    @Test
    void unrecognizedBazelOutputRestoresThePreviousLock() throws IOException {
        Files.writeString(lock, STALE);
        write = PinWrite.INVALID_FORMAT;

        assertThat(pin()).as(output()).isEqualTo(1);
        assertThat(steps).hasSize(3);
        assertThat(Files.readString(lock)).isEqualTo(STALE);
        assertThat(err.toString(StandardCharsets.UTF_8)).contains("Could not verify the result of bazel run @maven//:pin",
                "Put maven_install.json back as it was before the pin.");
    }

    @Test
    void directoryAtLockPathIsRefusedAndCanBeMovedAside() throws IOException {
        Files.createDirectory(lock);
        Path child = Files.writeString(lock.resolve("child"), "keep");

        assertMavenLockRefused("a directory");
        assertThat(child).hasContent("keep");
        Files.move(lock, tmp.resolve("saved-directory"));
        assertThat(pin()).as(output()).isZero();
        assertThat(lock).hasContent(PINNED);
    }

    @Test
    void danglingMavenLockIsRefusedBeforeCreatingItsTarget() throws IOException {
        Files.createDirectory(root.resolve("pins"));
        Path target = Path.of("pins", "current.json");
        Files.createSymbolicLink(lock, target);

        assertMavenLockRefused("a dangling symbolic link");
        assertThat(Files.readSymbolicLink(lock)).isEqualTo(target);
        assertThat(Files.notExists(root.resolve(target), LinkOption.NOFOLLOW_LINKS)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"self-link", "two-link loop", "unsearchable parent"})
    void movingAnUnresolvableBufLockLinkAsideLetsPinSucceed(String kind) throws IOException {
        Path target = switch (kind) {
            case "self-link" -> bufLock.getFileName();
            case "two-link loop" -> Files.createSymbolicLink(root.resolve("other"), bufLock.getFileName()).getFileName();
            case "unsearchable parent" -> Files.createFile(Files.createDirectory(tmp.resolve("closed")).resolve("lock"));
            default -> throw new AssertionError(kind);
        };
        Files.createSymbolicLink(bufLock, target);
        try {
            if (kind.equals("unsearchable parent")) {
                var noSearch = PosixFilePermissions.fromString("rw-------");
                Files.setPosixFilePermissions(target.getParent(), noSearch);
                assertThat(Files.getPosixFilePermissions(target.getParent())).isEqualTo(noSearch);
                if (Files.isExecutable(target.getParent())) {
                    String reason = "This account can search a directory with all search bits cleared.";
                    originalErr.println(reason);
                    org.junit.jupiter.api.Assumptions.abort(reason);
                }
            }
            IOException cause = assertThrows(IOException.class, () -> Files.readAttributes(bufLock, BasicFileAttributes.class));
            assertThat(pin()).as(output()).isEqualTo(1);
            assertThat(steps).isEmpty();
            assertThat(err.toString(StandardCharsets.UTF_8)).contains("Pin failed at " + bufLock
                    + ": java.io.IOException: Is a symbolic link whose target could not be resolved (" + cause
                    + ") (move it aside, then run ./protolakew pin again)\n", "Nothing was changed.");
            assertThat(Files.readSymbolicLink(bufLock)).isEqualTo(target);
            assertThat(lock).doesNotExist();

            Files.move(bufLock, tmp.resolve("saved-link"));
            assertThat(pin()).as(output()).isZero();
            assertThat(steps).contains("buf dep update in " + root + ", buf.lock absent");
            assertThat(bufLock).hasContent(BUF_PINNED);
            assertThat(lock).hasContent(PINNED);
        } finally {
            if (kind.equals("unsearchable parent")) {
                Files.setPosixFilePermissions(target.getParent(), PosixFilePermissions.fromString("rwx------"));
            }
        }
    }

    @Test
    void unresolvableMavenLockLinkReportsTheFilesystemError() throws IOException {
        Files.createSymbolicLink(lock, lock.getFileName());
        IOException cause = assertThrows(IOException.class, () -> Files.readAttributes(lock, BasicFileAttributes.class));

        assertMavenLockRefused("a symbolic link whose target could not be resolved (" + cause + ")");
        assertThat(Files.readSymbolicLink(lock)).isEqualTo(lock.getFileName());
    }

    @Test
    void fifoAtMavenLockPathIsRefusedBeforeReading() throws Exception {
        assertThat(new ProcessBuilder("mkfifo", lock.toString()).start().waitFor()).isZero();
        try (var bothEnds = FileChannel.open(lock, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            try {
                assertTimeoutPreemptively(Duration.ofSeconds(3), () -> assertMavenLockRefused("a FIFO"));
            } finally {
                // Closing the last writer lets a timed-out read finish. Move the FIFO first to prevent a second open.
                Files.move(lock, tmp.resolve("saved-fifo"));
            }
        }
    }

    @ParameterizedTest(name = "a link to {0}")
    @ValueSource(strings = {"a directory", "a FIFO", "a character device"})
    void mavenLockLinkToAnythingButARegularFileIsRefusedNamingItsKind(String kind) throws Exception {
        Path text = switch (kind) {
            case "a directory" -> Path.of("pins");
            case "a FIFO" -> tmp.resolve("pipe");
            default -> Path.of("/dev/null");
        };
        Path target = root.resolve(text);
        switch (kind) {
            case "a directory" -> Files.writeString(Files.createDirectory(target).resolve("child"), "keep");
            case "a FIFO" -> assertThat(new ProcessBuilder("mkfifo", target.toString()).start().waitFor()).isZero();
            // A test cannot make a device, so this row stands on the one every host has.
            default -> assertThat((int) Files.getAttribute(target, "unix:mode") & 0170000)
                    .as("/dev/null is a character device").isEqualTo(0020000);
        }
        Files.createSymbolicLink(lock, text);
        Path aside = tmp.resolve("saved-link");

        try (var bothEnds = kind.equals("a FIFO")
                ? FileChannel.open(target, StandardOpenOption.READ, StandardOpenOption.WRITE) : null) {
            try {
                assertTimeoutPreemptively(Duration.ofSeconds(3), () -> assertMavenLockRefused("a link to " + kind));
            } finally {
                // As for the FIFO itself: the link moves aside before the last writer closes.
                Files.move(lock, aside);
            }
        }
        assertThat(Files.readSymbolicLink(aside)).isEqualTo(text);
        if (kind.equals("a directory")) {
            assertThat(target.resolve("child")).hasContent("keep");
        }
        assertThat(pin()).as(output()).isZero();
        assertThat(lock).hasContent(PINNED);
    }

    @Test
    void blockDeviceModeHasItsOwnRefusalLabel() throws Exception {
        // Supply the device's metadata without pointing the test at a real disk.
        Path path = mock(Path.class);
        FileSystem fileSystem = mock(FileSystem.class);
        FileSystemProvider provider = mock(FileSystemProvider.class);
        when(path.getFileSystem()).thenReturn(fileSystem);
        when(fileSystem.supportedFileAttributeViews()).thenReturn(Set.of("unix"));
        when(fileSystem.provider()).thenReturn(provider);
        when(provider.readAttributes(path, "unix:mode")).thenReturn(Map.of("mode", 0060000));

        var specialFileKind = PinCommand.class.getDeclaredMethod("specialFileKind", Path.class);
        specialFileKind.setAccessible(true);
        assertThat(specialFileKind.invoke(null, path)).isEqualTo("a block device");
    }

    @Test
    void socketAtMavenLockPathIsRefusedNamingItsKind() throws IOException {
        bindSocketAt(lock);

        assertMavenLockRefused("a socket");
        Files.move(lock, tmp.resolve("saved-socket"));
        assertThat(pin()).as(output()).isZero();
        assertThat(lock).hasContent(PINNED);
    }

    /**
     * Leaves a Unix-domain socket's file at {@code target}. A socket's address holds about a hundred bytes, fewer
     * than the temporary folder's path can take, so the bind tries that folder by its absolute path, then by its
     * path from the working directory, and last a name in the working directory, which moves into place at once.
     */
    private void bindSocketAt(Path target) throws IOException {
        Path inTmp = tmp.toRealPath().resolve("s");
        List<Path> addresses = List.of(inTmp, Path.of("").toRealPath().relativize(inTmp),
                Path.of("pin-test-" + ProcessHandle.current().pid() + ".sock"));
        IOException refused = new IOException("no Unix-domain socket could be bound at any of " + addresses);
        for (Path address : addresses) {
            try (ServerSocketChannel channel = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
                channel.bind(UnixDomainSocketAddress.of(address));
            } catch (IOException e) {
                refused.addSuppressed(e);
                continue;
            }
            try {
                Files.move(address, target);
            } finally {
                Files.deleteIfExists(address);
            }
            return;
        }
        throw refused;
    }

    static Stream<Arguments> linkedLocks() {
        List<Arguments> cases = new ArrayList<>();
        for (String link : List.of("a link into the lake", "a link out of the lake", "a hard link")) {
            cases.add(Arguments.of(link, "stale", false));
            cases.add(Arguments.of(link, "half-written", false));
            cases.add(Arguments.of(link, "stale", true));
        }
        return cases.stream();
    }

    @ParameterizedTest(name = "{0}, lock before the pin: {1}, pin fails: {2}")
    @MethodSource("linkedLocks")
    void linkedMavenLockIsWrittenThroughItsLinkAndStaysLinked(String link, String state, boolean fails)
            throws IOException {
        String before = state.equals("stale") ? STALE : HALF_WRITTEN;
        Path target = link.equals("a link into the lake")
                ? Files.createDirectory(root.resolve("pins")).resolve("current.json") : tmp.resolve("elsewhere.json");
        Files.writeString(target, before);
        Path text = link.equals("a link into the lake") ? root.relativize(target) : target;
        if (link.equals("a hard link")) {
            Files.createLink(lock, target);
        } else {
            Files.createSymbolicLink(lock, text);
        }
        write = fails ? PinWrite.PARTIAL_FAILURE : PinWrite.COMPLETE;

        assertThat(pin()).as(output()).isEqualTo(fails ? 1 : 0);

        // A lock pin does not recognize is emptied through the link before the first render.
        assertThat(steps).startsWith("render, lock " + (before.equals(STALE) ? STALE : "empty"));
        if (link.equals("a hard link")) {
            assertThat(Files.isSymbolicLink(lock)).isFalse();
        } else {
            assertThat(lock).isSymbolicLink();
            assertThat(Files.readSymbolicLink(lock)).isEqualTo(text);
        }
        assertThat(Files.isSameFile(lock, target)).as("one file under both names").isTrue();
        if (fails) {
            assertThat(target).hasContent(before);
            assertThat(err.toString(StandardCharsets.UTF_8)).contains(
                    "[protolake] Put maven_install.json back as it was before the pin.");
        } else {
            assertThat(target).hasContent(PINNED);
            assertThat(steps).endsWith("render, lock " + PINNED);
        }
    }

    private void assertMavenLockRefused(String kind) throws IOException {
        Object original = Files.readAttributes(lock, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).fileKey();
        assertThat(pin()).as(output()).isEqualTo(1);
        assertThat(steps).isEmpty();
        assertThat(err.toString(StandardCharsets.UTF_8)).contains("[protolake] Pin failed at " + lock
                + ": java.io.IOException: Is " + kind + " (move it aside, then run ./protolakew pin again)\n"
                + "[protolake] Nothing was changed.");
        assertThat(Files.readAttributes(lock, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).fileKey())
                .isEqualTo(original);
        assertThat(bufLock).doesNotExist();
    }

    @Test
    void danglingMavenLockFromBazelIsRefusedOnReadBackAndRestore() throws IOException {
        Files.writeString(lock, STALE);
        write = PinWrite.DANGLING_LINK;

        assertThat(pin()).isEqualTo(1);
        String cause = lock + ": java.io.IOException: Is a dangling symbolic link (move it aside,"
                + " then run ./protolakew pin again)";
        assertThat(err.toString(StandardCharsets.UTF_8)).containsSubsequence(
                "Could not verify the result of bazel run @maven//:pin at " + cause,
                "Could not put maven_install.json back as it was before the pin at " + cause);
        assertThat(Files.readSymbolicLink(lock)).isEqualTo(Path.of("missing.json"));
        assertThat(Files.notExists(root.resolve("missing.json"), LinkOption.NOFOLLOW_LINKS)).isTrue();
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
        assertThat(stderr).as("the buf.lock restore still runs").contains(
                "[protolake] Removed the buf.lock the pin created; the lake has none, as before.");
        assertThat(bufLock).doesNotExist();
        assertThat(steps).hasSize(3);
    }

    @Test
    void secondRenderFailure_exitsNonZero_andKeepsTheNewLocks() throws IOException {
        secondRenderFails = true;

        int exit = pin();

        assertThat(exit).as(output()).isNotZero();
        assertThat(steps).hasSize(4);
        assertThat(lock).hasContent(PINNED);
        assertThat(bufLock).hasContent(BUF_PINNED);
        assertThat(err.toString(StandardCharsets.UTF_8)).contains(
                "[protolake] The pin wrote maven_install.json and buf.lock, but rendering the workspace again failed at "
                        + root + ": java.io.IOException: disk full\n",
                "[protolake] The next build renders MODULE.bazel with the lock; commit maven_install.json and buf.lock.");
    }

    @Test
    void secondRenderFailureNamesTheRemovedBufLockToCommit() throws IOException {
        Files.writeString(root.resolve("buf.yaml"), "version: v1\n");
        Files.writeString(bufLock, BUF_UNPARSEABLE);
        bufWrite = BufWrite.NOTHING;
        secondRenderFails = true;

        assertThat(pin()).as(output()).isEqualTo(1);
        assertThat(bufLock).doesNotExist();
        assertThat(out.toString(StandardCharsets.UTF_8)).contains("[protolake] Removed buf.lock.");
        assertThat(err.toString(StandardCharsets.UTF_8)).contains("The pin wrote maven_install.json, but rendering",
                "commit maven_install.json and buf.lock.");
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
                if (firstRenderFails) {
                    throw new IOException("render failed");
                }
                if (secondRenderFails && steps.size() == 4) {
                    throw new IOException("disk full");
                }
            }
        };
        command.bufLock = BufLocks.with(new BufCommand() {
            @Override
            public void depUpdate(Path directory) throws IOException {
                Path written = directory.resolve("buf.lock");
                steps.add("buf dep update in " + directory + ", buf.lock "
                        + (Files.isRegularFile(written) ? Files.readString(written) : "absent"));
                BufLocks.requireProto(directory);
                switch (bufWrite) {
                    case WRITE_THROUGH_LINK -> Files.writeString(written, BUF_PINNED);
                    case PINNED -> replaceBufLock(written, BUF_PINNED);
                    case PORT -> replaceBufLock(written, PORT_LOCK);
                    case EMPTY_LOCK -> replaceBufLock(written, "# Generated by buf. DO NOT EDIT.\nversion: v1\n");
                    case NOTHING -> { }
                    case PARTIAL_FAILURE -> {
                        replaceBufLock(written, "version: v1\n");
                        throw new IOException("buf dep update failed with exit code 1: Failure: no route to buf.build");
                    }
                    case DIRECTORY_AND_FAIL -> {
                        Files.deleteIfExists(written);
                        Files.createDirectory(written);
                        Files.createFile(written.resolve("child"));
                        throw new IOException("buf dep update failed with exit code 1: Failure: no route to buf.build");
                    }
                }
            }
        }, tmp.resolve("module").toString());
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
                    case DANGLING_LINK -> {
                        Files.delete(lock);
                        Files.createSymbolicLink(lock, Path.of("missing.json"));
                    }
                    case REMOVED -> Files.delete(lock);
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

    private static void replaceBufLock(Path path, String content) throws IOException {
        Path temp = Files.createTempFile(path.getParent(), "buf", ".tmp");
        Files.writeString(temp, content);
        Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING);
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
