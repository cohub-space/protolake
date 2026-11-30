package space.cohub.vdp.protolake.util.bazel;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;
import static space.cohub.vdp.protolake.util.bazel.ForwardedRegistryTokens.NO_UPLOAD;

/**
 * RF6 at the one place every Bazel invocation passes: while REGISTRY_TOKEN or NPM_REGISTRY_TOKEN
 * reaches Bazel, an invocation that can build ends its options with
 * {@code --remote_upload_local_results=false} and the log names the variables, never a value; a
 * command that runs no action, and a build with neither token, pass exactly as given.
 */
class BazelCommandTest {

    private static final String MARKER = "MARKER-5d0c41e7-registry-token";
    private static final Map<String, String> REGISTRY = Map.of("REGISTRY_TOKEN", MARKER);
    private static final Map<String, String> NPM = Map.of("NPM_REGISTRY_TOKEN", MARKER);
    private static final Map<String, String> BOTH = Map.of("REGISTRY_TOKEN", MARKER, "NPM_REGISTRY_TOKEN", MARKER);

    @TempDir
    Path dir;

    private static BazelCommand bazel(Map<String, String> environment) {
        BazelCommand bazel = new BazelCommand();
        bazel.environment = environment;
        bazel.startupOptions = Optional.empty();
        bazel.timeoutSeconds = 30;
        return bazel;
    }

    /** Every line logged under ProtoLake's loggers while {@code body} runs. */
    private static List<String> logged(Body body) throws IOException {
        Logger logger = Logger.getLogger("space.cohub.vdp.protolake");
        Level before = logger.getLevel();
        List<String> lines = new CopyOnWriteArrayList<>();
        Handler capture = new Handler() {
            @Override
            public void publish(LogRecord record) {
                lines.add(record.getLevel() + " " + record.getMessage()
                        + (record.getParameters() == null ? "" : " " + Arrays.toString(record.getParameters())));
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        capture.setLevel(Level.ALL);
        logger.setLevel(Level.ALL);
        logger.addHandler(capture);
        try {
            body.run();
        } finally {
            logger.removeHandler(capture);
            logger.setLevel(before);
        }
        return lines;
    }

    interface Body {
        void run() throws IOException;
    }

    /** The flag is the last option: right before the first "--" after the command, or the last argument. */
    private static void assertLastOption(List<String> args) {
        int command = args.indexOf(ForwardedRegistryTokens.command(args));
        int end = args.size();
        for (int i = command + 1; i < args.size(); i++) {
            if (args.get(i).equals("--")) {
                end = i;
                break;
            }
        }
        assertThat(args.indexOf(NO_UPLOAD)).as(args.toString()).isEqualTo(end - 1);
        assertThat(args.lastIndexOf(NO_UPLOAD)).as(args.toString()).isEqualTo(end - 1);
    }

    @Test
    void eachCommandThatCanBuild_endsItsOptionsWithTheFlag_forEitherTokenAndBoth() {
        for (Map<String, String> environment : List.of(REGISTRY, NPM, BOTH)) {
            for (String command : List.of("build", "run", "test", "coverage")) {
                List<String> args = bazel(environment).arguments(null, command,
                        "--config=cohub-cache-write", "--remote_cache=https://storage.googleapis.com/b", "--", "//...");
                assertThat(args).as(command + " " + environment.keySet()).containsExactly(command,
                        "--config=cohub-cache-write", "--remote_cache=https://storage.googleapis.com/b", NO_UPLOAD,
                        "--", "//...");
            }
        }
    }

    @Test
    void commandsThatRunNoAction_passAsGiven_evenWithBothTokens() throws IOException {
        for (String command : List.of("info", "query", "cquery", "aquery", "fetch", "clean", "version", "shutdown")) {
            List<String> lines = logged(() -> assertThat(bazel(BOTH).arguments(null, command, "--config=ci", "x"))
                    .as(command).containsExactly(command, "--config=ci", "x"));
            assertThat(lines).as(command).noneMatch(line -> line.contains("upload of locally run results"));
        }
    }

    @Test
    void withNeitherToken_nothingIsAdded_andTheSelectionKeepsItsUploadSetting() throws IOException {
        Map<String, String> other = Map.of("MAVEN_USER", "oauth2accesstoken", "MAVEN_PASSWORD", MARKER,
                "PROTOLAKE_BAZEL_CONFIG", "cohub-cache-write@b");
        for (Map<String, String> environment : List.of(Map.<String, String>of(), other)) {
            List<String> lines = logged(() -> {
                for (String command : List.of("build", "run")) {
                    assertThat(bazel(environment).arguments(Map.of("JS_TARGETS", "x"), command,
                            "--config=cohub-cache-write", "--", "//..."))
                            .containsExactly(command, "--config=cohub-cache-write", "--", "//...");
                }
            });
            assertThat(lines).noneMatch(line -> line.contains("upload of locally run results"));
        }
    }

    @Test
    void anEmptyToken_andATokenOnlyInTheCallersVariables_areForwarded() {
        // Bazel forwards a variable set to the empty string as set, so it counts.
        assertThat(bazel(Map.of("REGISTRY_TOKEN", "")).arguments(null, "build", "--", "//..."))
                .containsExactly("build", NO_UPLOAD, "--", "//...");
        // The variables a caller adds reach Bazel too (the publish phase's environment).
        assertThat(bazel(Map.of()).arguments(NPM, "run", "--nokeep_going", "//b:publish_b_to_npm"))
                .containsExactly("run", "--nokeep_going", "//b:publish_b_to_npm", NO_UPLOAD);
        // A variable the template does not forward to the actions is not a forwarded token.
        assertThat(bazel(Map.of("MAVEN_PASSWORD", MARKER)).arguments(Map.of("MAVEN_PASSWORD", MARKER), "build", "//..."))
                .containsExactly("build", "//...");
    }

    @Test
    void theFlagIsTheLastOption_whereverTheOptionsEnd() {
        List<List<String>> calls = List.of(
                List.of("run", "--nokeep_going", "//b:publish_b_to_maven_local"),
                List.of("run", "//tools:gazelle_wrapper"),
                List.of("run", "//:gazelle", "--", "-mode=diff"),
                List.of("run", "//:gazelle", "--"),
                List.of("build", "--jobs=4", "--config=ci", "--keep_going", "--", "//...", "-//.aspect_rules_js/..."),
                List.of("build", "//a", "--config=cohub-cache-write"),
                List.of("--batch", "build", "--config=x", "--", "//a", "--", "b"),
                List.of("build", "--remote_upload_local_results=true"));
        for (List<String> call : calls) {
            List<String> args = bazel(REGISTRY).arguments(null, call.toArray(new String[0]));
            assertThat(args).as(call.toString()).hasSize(call.size() + 1);
            assertLastOption(args);
            List<String> withoutFlag = new ArrayList<>(args);
            withoutFlag.remove(NO_UPLOAD);
            assertThat(withoutFlag).as(call.toString()).isEqualTo(call);
        }
    }

    @Test
    void theReport_namesOnlyTheForwardedVariables_neverAValue() throws IOException {
        List<String> one = logged(() -> bazel(NPM).arguments(null, "run", "//tools:gazelle_wrapper"));
        assertThat(one).singleElement().asString().startsWith("WARN")
                .contains("Remote cache upload of locally run results is off for this bazel run: "
                        + "NPM_REGISTRY_TOKEN is forwarded to Bazel's actions")
                .contains("ProtoLake passes " + NO_UPLOAD + " last")
                .doesNotContain(" REGISTRY_TOKEN").doesNotContain(MARKER);

        List<String> both = logged(() -> bazel(REGISTRY).arguments(NPM, "build", "--", "//..."));
        assertThat(both).singleElement().asString()
                .contains("off for this bazel build: REGISTRY_TOKEN and NPM_REGISTRY_TOKEN are forwarded")
                .doesNotContain(MARKER);
    }

    @Test
    void everyCommandTraceOmitsTheCacheAddress() throws IOException {
        BazelCommand bazel = bazel(Map.of());
        bazel.bazelCommand = "/usr/bin/true";
        String address = "--remote_cache=https://storage.googleapis.com/" + MARKER;
        List<String> lines = logged(() -> {
            bazel.run(dir, "build", address);
            bazel.runWithOutput(dir, "info", address);
            bazel.runWithResult(dir, "build", address);
        });
        assertThat(lines).filteredOn(line -> line.contains("Executing:")).hasSize(3)
                .allSatisfy(line -> assertThat(line).contains("--remote_cache=<not shown>"));
        assertThat(lines).noneMatch(line -> line.contains(MARKER));
    }

    @Test
    void everyWayOfRunningBazel_passesTheGuardedArguments() throws IOException {
        Path record = dir.resolve("args.txt");
        Path script = dir.resolve("bazel.sh");
        Files.writeString(script, "#!/bin/sh\nfor a in \"$@\"; do printf '%s\\n' \"$a\"; done >> '" + record
                + "'\necho '--end--' >> '" + record + "'\n");
        assertThat(script.toFile().setExecutable(true)).isTrue();
        BazelCommand bazel = bazel(REGISTRY);
        bazel.bazelCommand = script.toString();

        bazel.run(dir, "run", "//:gazelle-protolake");
        bazel.runWithOutput(dir, "build", "--", "//...");
        bazel.runWithOutput(dir, new HashMap<>(Map.of("MAVEN_USER", "oauth2accesstoken")), "run", "--nokeep_going",
                "//b:publish_b_to_pypi");
        bazel.runWithResult(dir, "build", "--aspects=//tools:a.bzl%a", "--", "//b:b");
        bazel.runWithOutput(dir, "info", "bazel-bin");
        bazel.runWithOutput(dir, "query", "//...");
        // A token only in the caller's variables (the publish phase's environment) reaches Bazel too.
        BazelCommand callerOnly = bazel(Map.of());
        callerOnly.bazelCommand = script.toString();
        callerOnly.runWithOutput(dir, new HashMap<>(Map.of("NPM_REGISTRY_TOKEN", MARKER)), "run", "//b:publish_b_to_npm");
        callerOnly.runWithOutput(dir, new HashMap<>(Map.of("MAVEN_USER", "oauth2accesstoken")), "run",
                "//b:publish_b_to_npm");

        List<List<String>> calls = new ArrayList<>();
        List<String> current = new ArrayList<>();
        for (String line : Files.readAllLines(record)) {
            if (line.equals("--end--")) {
                calls.add(current);
                current = new ArrayList<>();
            } else {
                current.add(line);
            }
        }
        assertThat(calls).containsExactly(
                List.of("run", "//:gazelle-protolake", NO_UPLOAD),
                List.of("build", NO_UPLOAD, "--", "//..."),
                List.of("run", "--nokeep_going", "//b:publish_b_to_pypi", NO_UPLOAD),
                List.of("build", "--aspects=//tools:a.bzl%a", NO_UPLOAD, "--", "//b:b"),
                List.of("info", "bazel-bin"),
                List.of("query", "//..."),
                List.of("run", "//b:publish_b_to_npm", NO_UPLOAD),
                List.of("run", "//b:publish_b_to_npm"));
    }
}
