package space.cohub.vdp.protolake.util.gazelle;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import space.cohub.vdp.protolake.util.bazel.BazelCommand;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static space.cohub.vdp.protolake.util.bazel.ForwardedRegistryTokens.NO_UPLOAD;

/**
 * The standard gazelle's {@code bazel run //:gazelle} builds gazelle, so while a registry token is
 * forwarded it ends Bazel's options with the no-upload option, before the {@code --} that starts
 * gazelle's own arguments (RF6); with neither token it passes as before.
 */
class GazelleCommandTest {

    private static final String MARKER = "MARKER-31f8b6d4-registry-token";

    @TempDir
    Path dir;

    /** Records what BazelCommand would pass instead of running Bazel. */
    static final class RecordingBazel extends BazelCommand {
        final List<List<String>> commands = new ArrayList<>();

        RecordingBazel(Map<String, String> environment) {
            this.environment = environment;
        }

        @Override
        public void run(Path workingDir, String... args) {
            commands.add(arguments(null, args));
        }

        @Override
        public String runWithOutput(Path workingDir, String... args) {
            commands.add(arguments(null, args));
            return "";
        }
    }

    private static GazelleCommand gazelle(RecordingBazel bazel) {
        GazelleCommand gazelle = new GazelleCommand();
        gazelle.bazelCommand = bazel;
        return gazelle;
    }

    @Test
    void eachGazelleRun_endsBazelsOptionsWithTheNoUploadOption_whileATokenIsForwarded() throws IOException {
        RecordingBazel bazel = new RecordingBazel(Map.of("REGISTRY_TOKEN", MARKER));
        GazelleCommand gazelle = gazelle(bazel);
        gazelle.run(dir);
        gazelle.update(dir);
        gazelle.diff(dir);
        assertThat(bazel.commands).containsExactly(
                List.of("run", "//:gazelle", NO_UPLOAD, "--"),
                List.of("run", "//:gazelle", NO_UPLOAD, "--", "-mode=update"),
                List.of("run", "//:gazelle", NO_UPLOAD, "--", "-mode=diff"));
        assertThat(bazel.commands.toString()).doesNotContain(MARKER);
    }

    @Test
    void withNeitherToken_eachGazelleRunPassesAsBefore() throws IOException {
        RecordingBazel bazel = new RecordingBazel(Map.of());
        GazelleCommand gazelle = gazelle(bazel);
        gazelle.run(dir);
        gazelle.diff(dir);
        assertThat(bazel.commands).containsExactly(
                List.of("run", "//:gazelle", "--"),
                List.of("run", "//:gazelle", "--", "-mode=diff"));
    }
}
