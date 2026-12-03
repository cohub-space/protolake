package space.cohub.vdp.protolake.util.buf;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * buf dep update, run by pin and lake creation, succeeds only on exit 0: a
 * failed update never reads as success, whatever code buf exits with. A
 * shell script stands in for buf, so no buf or network is needed.
 */
class BufCommandDepUpdateTest {

    @TempDir
    Path tmp;

    private Path lake;
    private Path record;

    @BeforeEach
    void setUp() throws IOException {
        assumeTrue(Files.isExecutable(Path.of("/bin/sh")), "no /bin/sh to stand in for buf");
        lake = Files.createDirectories(tmp.resolve("lake"));
        record = tmp.resolve("invocation");
    }

    @Test
    void exitZero_succeeds_inTheDirectoryItWasGiven() throws IOException {
        BufCommand buf = fakeBuf(0);

        buf.depUpdate(lake);

        assertThat(Files.readAllLines(record)).containsExactly(lake.toRealPath().toString(), "dep update");
    }

    @ParameterizedTest(name = "exit {0}")
    @ValueSource(ints = {1, 2, 100})
    void anyOtherExit_fails_withBufsStderr(int code) throws IOException {
        BufCommand buf = fakeBuf(code);

        assertThatThrownBy(() -> buf.depUpdate(lake))
                .isInstanceOf(IOException.class)
                .hasMessageStartingWith("buf dep update failed")
                .hasMessageContaining("exit code " + code)
                .hasMessageContaining("Failure: could not resolve buf.build/acme/missing");
        assertThat(Files.readAllLines(record)).containsExactly(lake.toRealPath().toString(), "dep update");
    }

    @Test
    void aFailureThatPrintsOnlyToStdout_carriesStdout() throws IOException {
        BufCommand buf = fakeBuf(1, "printf 'Failure: on stdout\\n'");

        assertThatThrownBy(() -> buf.depUpdate(lake))
                .isInstanceOf(IOException.class)
                .hasMessage("buf dep update failed with exit code 1: Failure: on stdout");
    }

    @Test
    void aFailureThatPrintsNothing_saysSo() throws IOException {
        BufCommand buf = fakeBuf(1, ":");

        assertThatThrownBy(() -> buf.depUpdate(lake))
                .isInstanceOf(IOException.class)
                .hasMessage("buf dep update failed with exit code 1 and printed nothing");
    }

    @Test
    void aBufThatCannotRun_fails_namingTheCause() {
        BufCommand buf = new BufCommand();
        buf.bufCommand = tmp.resolve("no-such-buf").toString();
        buf.timeoutSeconds = 30;

        assertThatThrownBy(() -> buf.depUpdate(lake))
                .isInstanceOf(IOException.class)
                .hasMessageStartingWith("buf dep update failed: Cannot run program \"" + buf.bufCommand + "\"");
    }

    @Test
    void validationReceivesBufsExitAndOriginalStreams() throws IOException {
        // buf 1.56.0 returned the same import error on opposite streams in 0007 and 0008.
        String diagnostic = "demo/v1/thing.proto:3:8:import \"google/api/annotations.proto\": file does not exist";
        BufCommand buf = fakeBuf(100, "printf '%s\\n' '" + diagnostic + "' >&2");
        assertThat(buf.build(lake)).isEqualTo(new BufCommand.BufResult(100, List.of(), List.of(diagnostic)));
        assertThat(Files.readAllLines(record)).containsExactly(lake.toRealPath().toString(), "build");

        buf = fakeBuf(100, "printf '%s\\n' '" + diagnostic + "'");
        assertThat(buf.lint(lake, List.of("provided.proto")))
                .isEqualTo(new BufCommand.BufResult(100, List.of(diagnostic), List.of()));
        assertThat(Files.readAllLines(record)).containsExactly(lake.toRealPath().toString(),
                "lint --exclude-path provided.proto");
    }

    @Test
    void drainsStderrWhileStdoutIsStillOpen() throws IOException {
        BufCommand buf = fakeBuf(100, """
                i=0
                while [ "$i" -lt 40000 ]; do
                    echo "stderr line $i ............................................" >&2
                    i=$((i + 1))
                done
                i=0
                while [ "$i" -lt 40000 ]; do
                    echo "stdout line $i ............................................"
                    i=$((i + 1))
                done
                """);

        BufCommand.BufResult result = assertTimeoutPreemptively(Duration.ofSeconds(45), () -> buf.build(lake));
        assertThat(result.exitCode()).isEqualTo(100);
        assertThat(result.stderr()).hasSize(40000);
        assertThat(result.stdout()).hasSize(40000);
        for (int i = 0; i < 40000; i++) {
            assertThat(result.stderr().get(i)).isEqualTo("stderr line " + i + " ............................................");
            assertThat(result.stdout().get(i)).isEqualTo("stdout line " + i + " ............................................");
        }
    }

    @Test
    void terminatesACommandThatExceedsItsTimeout() throws IOException {
        BufCommand buf = fakeBuf(0, "exec sleep 12");
        buf.timeoutSeconds = 1;

        assertTimeoutPreemptively(Duration.ofSeconds(8), () ->
                assertThatThrownBy(() -> buf.format(lake, true)).isInstanceOf(IOException.class)
                        .hasMessage("Buf command timed out after 1 seconds"));
        assertThat(Files.readAllLines(record)).containsExactly(lake.toRealPath().toString(), "format --diff");
    }

    private BufCommand fakeBuf(int code) throws IOException {
        return fakeBuf(code, "printf 'Failure: could not resolve buf.build/acme/missing\\n' >&2");
    }

    private BufCommand fakeBuf(int code, String output) throws IOException {
        Path script = tmp.resolve("buf");
        Files.writeString(script, String.join("\n", List.of(
                "#!/bin/sh",
                "printf '%s\\n%s\\n' \"$(pwd -P)\" \"$*\" > '" + record + "'",
                output,
                "exit " + code,
                "")));
        assertThat(script.toFile().setExecutable(true)).isTrue();
        BufCommand buf = new BufCommand();
        buf.bufCommand = script.toString();
        buf.timeoutSeconds = 30;
        return buf;
    }
}
