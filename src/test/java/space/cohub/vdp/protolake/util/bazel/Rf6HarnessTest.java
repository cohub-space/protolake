package space.cohub.vdp.protolake.util.bazel;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The E11 case-5 harness's own logic, offline ({@code test/rf6/selftest.py}; the case itself
 * needs Docker and runs by hand, test/README.md). The recorder counts every PUT as an attempt
 * and a successful upload only once it stored the whole body and answered; the driver checks a
 * Bazel that a process ProtoLake started found on its PATH like ProtoLake's own invocations,
 * counts ProtoLake's report against its own invocations only, and fails a tagged request that
 * belongs to no invocation the shim recorded; and the shim, run in front of a
 * stub for the real bazel, records an invocation ProtoLake starts and one a process under it
 * starts by name, each with how it was reached.
 *
 * <p>Skipped when {@code python3} is not on the PATH (the harness is stdlib-only). The shim
 * part also runs {@code /bin/bash}.
 */
class Rf6HarnessTest {

    private static final Path SELFTEST = Path.of("test", "rf6", "selftest.py");

    @TempDir
    Path dir;

    @Test
    void theRecorder_countsAnUploadAsSuccessful_onlyOnceItIsStoredAndAnswered() throws Exception {
        assertSelftestPasses("recorder");
    }

    @Test
    void theDriver_checksANestedBazelLikeProtoLakesOwn_andCountsReportsForProtoLakesOwn() throws Exception {
        assertSelftestPasses("checks");
    }

    @Test
    void theShim_recordsHowEachInvocationWasReached_andKeepsTheCallersLastOption() throws Exception {
        assertSelftestPasses("shim");
    }

    private void assertSelftestPasses(String part) throws Exception {
        assumeTrue(pythonAvailable(), "python3 not available on PATH");
        assertThat(SELFTEST).as("the tests run from the repository root").isRegularFile();
        Path output = dir.resolve(part + ".txt");
        Process process = new ProcessBuilder("python3", "-I", "-B", SELFTEST.toString(), part)
                .redirectErrorStream(true)
                .redirectOutput(output.toFile())
                .start();
        boolean finished = process.waitFor(120, TimeUnit.SECONDS);
        if (!finished) {
            process.destroyForcibly();
        }
        String text = Files.readString(output, StandardCharsets.UTF_8);
        assertThat(finished).as("selftest %s timed out; output:%n%s", part, text).isTrue();
        assertThat(process.exitValue()).as("selftest %s output:%n%s", part, text).isZero();
        assertThat(text).contains("RF6-SELFTEST-OK " + part);
    }

    private static boolean pythonAvailable() {
        try {
            Process process = new ProcessBuilder("python3", "--version").start();
            return process.waitFor(10, TimeUnit.SECONDS) && process.exitValue() == 0;
        } catch (IOException | InterruptedException e) {
            return false;
        }
    }
}
