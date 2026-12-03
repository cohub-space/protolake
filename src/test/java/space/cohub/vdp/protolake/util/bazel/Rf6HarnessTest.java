package space.cohub.vdp.protolake.util.bazel;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.opentest4j.TestAbortedException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The E11 case-5 harness's own logic, offline ({@code test/rf6/selftest.py}; the case itself
 * needs Docker and runs by hand, test/README.md). The recorder counts every PUT as an attempt
 * and a successful upload only once it stored the whole body and answered; the driver checks a
 * Bazel that a process ProtoLake started found on its PATH like ProtoLake's own invocations,
 * counts reports for ProtoLake's own invocations, and rejects orphan request tags. It also
 * checks the complete selection lines. The marker controls exercise the build and publish
 * echo forms, the byte and base64 searches, the cache verdicts and build event deletion.
 * The shim records how both invocations reach a stub for the real Bazel.
 *
 * <p>Skipped only when {@code python3} cannot be started (the harness is stdlib-only). A
 * {@code python3} that starts and then exits non-zero, or runs past the time limit, fails the
 * test: a version manager's shim that refuses to run is not a machine without Python. The shim
 * part also runs {@code /bin/bash}, and the launcher's own tests run {@code /bin/sh} stubs.
 */
class Rf6HarnessTest {

    private static final Path SELFTEST = Path.of("test", "rf6", "selftest.py");

    private static final long TIME_LIMIT_SECONDS = 120;

    @TempDir
    Path dir;

    @Test
    void theRecorder_countsAnUploadAsSuccessful_onlyOnceItIsStoredAndAnswered() throws Exception {
        assertSelftestPasses("python3", "recorder", TIME_LIMIT_SECONDS);
    }

    @Test
    void theDriver_checksInvocationsReportsAndTags_selectionLines_andTheMarkerSearch() throws Exception {
        assertSelftestPasses("python3", "checks", TIME_LIMIT_SECONDS);
    }

    @Test
    void theShim_recordsHowEachInvocationWasReached_andKeepsTheCallersLastOption() throws Exception {
        assertSelftestPasses("python3", "shim", TIME_LIMIT_SECONDS);
    }

    // --- the launcher: only a python3 that cannot be started skips ---

    @Test
    void aPython3ThatStartsAndExitsNonZero_failsTheTest_withItsExitCodeAndOutput() throws Exception {
        Path refusing = stub("echo 'shim: no version is set for python3'\nexit 7\n");
        assertThatThrownBy(() -> assertSelftestPasses(refusing.toString(), "recorder", TIME_LIMIT_SECONDS))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("exited 7")
                .hasMessageContaining("shim: no version is set for python3");
    }

    @Test
    void aPython3ThatRunsPastTheTimeLimit_failsTheTest_andIsStopped() throws Exception {
        Path hanging = stub("echo started\nexec sleep 60\n");
        assertThatThrownBy(() -> assertSelftestPasses(hanging.toString(), "recorder", 2))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("did not end within 2 seconds");
    }

    @Test
    void aPython3ThatCannotBeStarted_skipsTheTest_andSaysWhy() {
        Path absent = dir.resolve("absent").resolve("python3");
        assertThatThrownBy(() -> assertSelftestPasses(absent.toString(), "recorder", TIME_LIMIT_SECONDS))
                .isInstanceOf(TestAbortedException.class)
                .hasMessageContaining("python3 cannot be started");
    }

    /** An executable {@code python3} that is a {@code /bin/sh} script with this body. */
    private Path stub(String body) throws IOException {
        Path stub = Files.createDirectories(dir.resolve("stub")).resolve("python3");
        Files.writeString(stub, "#!/bin/sh\n" + body);
        Files.setPosixFilePermissions(stub, PosixFilePermissions.fromString("rwxr-xr-x"));
        return stub;
    }

    /**
     * Runs one part of the self-test with {@code python} and requires it to pass. A
     * {@code python} that cannot be started skips the test; one that starts must end within the
     * limit and exit 0 with the part's last line.
     */
    private void assertSelftestPasses(String python, String part, long limitSeconds) throws Exception {
        assertThat(SELFTEST).as("the tests run from the repository root").isRegularFile();
        Path output = dir.resolve(part + ".txt");
        Process process;
        try {
            process = new ProcessBuilder(python, "-I", "-B", SELFTEST.toString(), part)
                    .redirectErrorStream(true)
                    .redirectOutput(output.toFile())
                    .start();
        } catch (IOException cannotStart) {
            throw new TestAbortedException("python3 cannot be started, so the harness's self-test did not run: "
                    + cannotStart.getMessage(), cannotStart);
        }
        boolean ended;
        try {
            ended = process.waitFor(limitSeconds, TimeUnit.SECONDS);
        } finally {
            // Past the limit, or interrupted while waiting: nothing is left running behind the test.
            process.destroyForcibly();
        }
        String text = Files.readString(output, StandardCharsets.UTF_8);
        assertThat(ended).as("selftest %s did not end within %d seconds; output:%n%s", part, limitSeconds, text)
                .isTrue();
        int exit = process.exitValue();
        assertThat(exit).as("python3 started and exited %d on selftest %s; output:%n%s", exit, part, text).isZero();
        assertThat(text).contains("RF6-SELFTEST-OK " + part);
    }
}
