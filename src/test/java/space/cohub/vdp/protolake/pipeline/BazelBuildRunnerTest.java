package space.cohub.vdp.protolake.pipeline;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import protolake.v1.BuildOperationMetadata;
import protolake.v1.InstallLocalConfig;
import space.cohub.vdp.protolake.util.bazel.BazelCommand;
import space.cohub.vdp.protolake.util.bazel.ForwardedRegistryTokens;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;
import static space.cohub.vdp.protolake.pipeline.BazelConfigSelection.READ;
import static space.cohub.vdp.protolake.pipeline.BazelConfigSelection.WRITE;
import static space.cohub.vdp.protolake.pipeline.BazelConfigSelectionTest.DIFFER;
import static space.cohub.vdp.protolake.pipeline.BazelConfigSelectionTest.MATCH;
import static space.cohub.vdp.protolake.pipeline.BazelConfigSelectionTest.UNCHECKED;
import static space.cohub.vdp.protolake.pipeline.BazelConfigSelectionTest.line;

/**
 * Maven publish-target selection by mode: local installs run the {@code _local}
 * twin ({@code <version>-local} coordinates) so they can never squat the
 * release coordinates; remote registries run the plain target. And what a
 * build passes Bazel for PROTOLAKE_BAZEL_CONFIG, with the lines it logs: the
 * selection line for a project-cache configuration, and, on every invocation
 * that can build while a registry token is forwarded, the no-upload option
 * last and the report that names the variables (RF6).
 */
class BazelBuildRunnerTest {

    private static final String MARKER = "MARKER-2b81d6f0-registry-token";

    @TempDir
    Path dir;

    /**
     * Records each command instead of running Bazel, as BazelCommand would pass it (its arguments,
     * with the no-upload option where a registry token reaches Bazel), and answers as a build that
     * succeeded: a query with {@link #queryOutput}, info with a bazel-bin path.
     */
    static final class RecordingBazel extends BazelCommand {
        final List<List<String>> commands = new ArrayList<>();
        String queryOutput = "";
        String failingTarget; // a run of this target fails, after it is recorded

        /** The environment Bazel would inherit; the runner's own in these tests. */
        void inherit(Map<String, String> environment) {
            this.environment = environment;
        }

        @Override
        public CommandResult runWithResult(Path workingDir, String... args) {
            commands.add(arguments(null, args));
            return new CommandResult("INFO: Build completed successfully", 0);
        }

        @Override
        public String runWithOutput(Path workingDir, String... args) throws IOException {
            return runWithOutput(workingDir, (Map<String, String>) null, args);
        }

        @Override
        public String runWithOutput(Path workingDir, Map<String, String> env, String... args) throws IOException {
            List<String> command = arguments(env, args);
            commands.add(command);
            if (failingTarget != null && command.contains(failingTarget)) {
                throw new IOException("Bazel command failed with exit code 1");
            }
            if (command.get(0).equals("query")) {
                return queryOutput;
            }
            return command.get(0).equals("info")
                    ? "/home/protolake/.cache/bazel/execroot/_main/bazel-out/k8-fastbuild/bin\n" : "";
        }

        @Override
        public void run(Path workingDir, String... args) {
            commands.add(arguments(null, args));
        }
    }

    /** Every line logged under ProtoLake's loggers while it runs, with its parameters. */
    static final class Capture extends Handler {
        final List<String> lines = new CopyOnWriteArrayList<>();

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
    }

    interface Build {
        void run() throws IOException;
    }

    static List<String> logged(Build build) throws IOException {
        Logger logger = Logger.getLogger("space.cohub.vdp.protolake");
        Level before = logger.getLevel();
        Capture capture = new Capture();
        capture.setLevel(Level.ALL);
        logger.setLevel(Level.ALL);
        logger.addHandler(capture);
        try {
            build.run();
        } finally {
            logger.removeHandler(capture);
            logger.setLevel(before);
        }
        return capture.lines;
    }

    private Path lake(String bucket) throws IOException {
        Path lake = Files.createTempDirectory(dir, "lake");
        Files.writeString(lake.resolve(".bazelrc"), BazelConfigSelectionTest.BAZELRC);
        Files.writeString(lake.resolve(".bazelrc.cohub-cache"), BazelConfigSelectionTest.rendered(bucket));
        return lake;
    }

    static BazelBuildRunner runner(RecordingBazel bazel, Map<String, String> environment) {
        BazelBuildRunner runner = new BazelBuildRunner();
        runner.bazelCommand = bazel;
        runner.defaultBazelOptions = "--jobs=4";
        runner.environment = environment;
        bazel.inherit(environment);
        return runner;
    }

    @Test
    void aBuildThatCarriesARegistryToken_neverWrites_andNoLogLineOrArgumentHoldsTheToken() throws IOException {
        Path lake = lake("b-cache");
        RecordingBazel bazel = new RecordingBazel();
        BazelBuildRunner runner = runner(bazel, Map.of("PROTOLAKE_BAZEL_CONFIG", "cohub-cache-write@b-cache",
                "REGISTRY_TOKEN", MARKER, "NPM_REGISTRY_TOKEN", MARKER));

        List<String> lines = logged(() -> {
            runner.buildTarget(lake, ".", BuildOperationMetadata.getDefaultInstance());
            runner.bazelBin(lake, BuildOperationMetadata.getDefaultInstance());
            runner.buildAspect(lake, "//tools:aspect.bzl%api", "api", List.of("//b:b"),
                    BuildOperationMetadata.getDefaultInstance());
        });

        assertThat(bazel.commands).hasSize(3).allSatisfy(command -> assertThat(command)
                .contains("--config=cohub-cache", "--remote_cache=https://storage.googleapis.com/b-cache")
                .doesNotContain("--config=cohub-cache-write"));
        assertThat(lines).anyMatch(line -> line.startsWith("WARN")
                && line.contains("REGISTRY_TOKEN and NPM_REGISTRY_TOKEN are set")
                && line.contains("passing cohub-cache, which only reads"));
        assertThat(lines).isNotEmpty().noneMatch(line -> line.contains(MARKER));
        assertThat(bazel.commands).allSatisfy(command -> assertThat(String.join(" ", command)).doesNotContain(MARKER));
    }

    @Test
    void aNamedSelection_isPassedWithItsAddressRightAfterIt_beforeTheTargets() throws IOException {
        Path lake = lake("b-cache");
        RecordingBazel bazel = new RecordingBazel();
        BazelBuildRunner runner = runner(bazel, Map.of("PROTOLAKE_BAZEL_CONFIG", "cohub-cache-write@b-cache"));

        List<String> lines = logged(() -> runner.buildTarget(lake, ".", BuildOperationMetadata.getDefaultInstance()));

        List<String> command = bazel.commands.get(0);
        int config = command.indexOf("--config=cohub-cache-write");
        assertThat(config).isPositive();
        assertThat(command.get(config + 1)).isEqualTo("--remote_cache=https://storage.googleapis.com/b-cache");
        assertThat(command.indexOf("--")).isGreaterThan(config + 1);
        assertThat(lines).noneMatch(line -> line.startsWith("WARN"));
    }

    @Test
    void aConfigurationTheLakeDoesNotDefine_isLeftOut_andTheBuildGoesOnWithItsWarning() throws IOException {
        Path lake = lake("b-cache");
        Files.writeString(lake.resolve(".bazelrc.remote-cache"), "# Remote cache is not configured.\n");
        for (String selection : List.of("ci", "cohub-cache-write@other-cache")) {
            RecordingBazel bazel = new RecordingBazel();
            BazelBuildRunner runner = runner(bazel, Map.of("PROTOLAKE_BAZEL_CONFIG", selection));

            List<String> lines = logged(() -> assertThat(runner.buildTarget(lake, ".",
                    BuildOperationMetadata.getDefaultInstance()).getPhaseStatuses().getBuild().getStatus())
                    .hasToString("SUCCEEDED"));

            assertThat(bazel.commands.get(0)).as(selection).noneMatch(arg -> arg.startsWith("--config")
                    || arg.startsWith("--remote_cache"));
            String source = selection.equals("ci") ? "PROTOLAKE_BAZEL_CONFIG=ci" : "PROTOLAKE_BAZEL_CONFIG requested " + WRITE;
            assertThat(lines).as(selection).anyMatch(line -> line.startsWith("WARN")
                    && line.contains(source + ": building without"));
        }
    }

    // --- RF6: the no-upload option on every invocation that can build, for every selection ---

    private static final List<String> SELECTIONS = Arrays.asList(null, "ci", "remote", "local", "cohub-cache",
            "cohub-cache@b-cache", "cohub-cache-write", "cohub-cache-write@b-cache");

    private static final List<Map<String, String>> TOKEN_STATES = List.of(
            Map.of("REGISTRY_TOKEN", MARKER),
            Map.of("NPM_REGISTRY_TOKEN", MARKER),
            Map.of("REGISTRY_TOKEN", MARKER, "NPM_REGISTRY_TOKEN", MARKER));

    private static final String REPORT = "Remote cache upload of locally run results is off for this bazel ";

    /** A lake that defines every selection: the engine's file for b-cache, and ci from lake.yaml. */
    private Path definedLake() throws IOException {
        Path lake = lake("b-cache");
        Files.writeString(lake.resolve(".bazelrc.remote-cache"), "build:ci --remote_cache=https://cache.example.com\n"
                + "build:ci --remote_upload_local_results=true\n");
        return lake;
    }

    private static Map<String, String> environment(String selection, Map<String, String> tokens) {
        Map<String, String> environment = new java.util.HashMap<>(tokens);
        if (selection != null) {
            environment.put("PROTOLAKE_BAZEL_CONFIG", selection);
        }
        return environment;
    }

    /** Every invocation of one publish: the build, info, the aspect build, the publish query and its runs. */
    private static List<String> publishAll(BazelBuildRunner runner, RecordingBazel bazel, Path lake) throws IOException {
        bazel.queryOutput = "Loading: 0 packages loaded\n" + MAVEN + "\n" + MAVEN_LOCAL + "\n" + PYPI + "\n"
                + "//tools:publish_to_pypi\n";
        return logged(() -> {
            runner.buildTarget(lake, ".", BuildOperationMetadata.getDefaultInstance());
            runner.bazelBin(lake, BuildOperationMetadata.getDefaultInstance());
            runner.buildAspect(lake, "//tools:api_specs.bzl%api_specs", "api_specs", List.of("//cohub/vdp:vdp"),
                    BuildOperationMetadata.getDefaultInstance());
            runner.publishLocal(lake, ".", BuildOperationMetadata.getDefaultInstance(),
                    InstallLocalConfig.getDefaultInstance());
        });
    }

    private static boolean builds(List<String> command) {
        return command.get(0).equals("build") || command.get(0).equals("run");
    }

    /** Where Bazel's options end: the first "--", or the end of the command. */
    private static int optionsEnd(List<String> command) {
        int end = command.indexOf("--");
        return end < 0 ? command.size() : end;
    }

    /** The --config and --remote_cache options a command passes. */
    private static List<String> selected(List<String> command) {
        return command.stream().filter(arg -> arg.startsWith("--config=") || arg.startsWith("--remote_cache=")).toList();
    }

    /** What the build and the aspect build pass for {@code selection} over {@link #definedLake()}. */
    private static List<String> expectedSelection(String selection, boolean tokenForwarded) {
        String pin = "--remote_cache=https://storage.googleapis.com/b-cache";
        if (selection == null || selection.equals("cohub-cache-write")) {
            return List.of(); // none; the bare write name is RF8's omission
        }
        if (selection.equals("cohub-cache-write@b-cache")) {
            return List.of(tokenForwarded ? "--config=cohub-cache" : "--config=cohub-cache-write", pin);
        }
        if (selection.equals("cohub-cache@b-cache")) {
            return List.of("--config=cohub-cache", pin);
        }
        return List.of("--config=" + selection);
    }

    @Test
    void everyInvocationThatCanBuild_endsWithTheNoUploadOption_whileATokenIsForwarded_forEverySelection()
            throws IOException {
        for (Map<String, String> tokens : TOKEN_STATES) {
            for (String selection : SELECTIONS) {
                String why = selection + " with " + tokens.keySet();
                Path lake = definedLake();
                RecordingBazel bazel = new RecordingBazel();
                BazelBuildRunner runner = runner(bazel, environment(selection, tokens));

                List<String> lines = publishAll(runner, bazel, lake);

                // build, info, the aspect build, the query and the two runs (the Maven local twin and PyPI)
                assertThat(bazel.commands).as(why).hasSize(6);
                for (List<String> command : bazel.commands) {
                    if (builds(command)) {
                        assertThat(command.indexOf(ForwardedRegistryTokens.NO_UPLOAD)).as(why + ": " + command)
                                .isEqualTo(optionsEnd(command) - 1);
                    } else {
                        assertThat(command).as(why + ": " + command).doesNotContain(ForwardedRegistryTokens.NO_UPLOAD);
                    }
                    assertThat(String.join(" ", command)).as(why).doesNotContain(MARKER);
                }
                List<List<String>> builds = bazel.commands.stream().filter(c -> c.get(0).equals("build")).toList();
                assertThat(builds).as(why).hasSize(2).allSatisfy(command -> assertThat(selected(command)).as(why)
                        .isEqualTo(expectedSelection(selection, true)));
                List<List<String>> runs = bazel.commands.stream().filter(c -> c.get(0).equals("run")).toList();
                assertThat(runs).as(why).hasSize(2).allSatisfy(command -> assertThat(selected(command)).as(why).isEmpty());

                // The report: once per invocation that can build, naming the forwarded variables only.
                String names = tokens.size() == 2 ? "REGISTRY_TOKEN and NPM_REGISTRY_TOKEN are forwarded"
                        : tokens.keySet().iterator().next() + " is forwarded";
                List<String> reports = lines.stream().filter(line -> line.contains(REPORT)).toList();
                assertThat(reports).as(why).hasSize(4).allSatisfy(line -> assertThat(line).startsWith("WARN")
                        .contains(": " + names + " to Bazel's actions"));
                if (tokens.size() == 1) {
                    String other = tokens.containsKey("REGISTRY_TOKEN") ? "NPM_REGISTRY_TOKEN" : " REGISTRY_TOKEN";
                    assertThat(reports).as(why).noneMatch(line -> line.contains(other));
                }
                assertThat(lines).as(why).noneMatch(line -> line.contains(MARKER));
            }
        }
    }

    @Test
    void withNeitherToken_noInvocationGetsTheOption_andEachSelectionKeepsItsUploadSetting() throws IOException {
        for (String selection : SELECTIONS) {
            Path lake = definedLake();
            RecordingBazel bazel = new RecordingBazel();
            BazelBuildRunner runner = runner(bazel, environment(selection, Map.of("MAVEN_REPO",
                    "file:///home/protolake/.m2/repository")));

            List<String> lines = publishAll(runner, bazel, lake);

            assertThat(bazel.commands).as(selection).hasSize(6)
                    .allSatisfy(command -> assertThat(command).doesNotContain(ForwardedRegistryTokens.NO_UPLOAD));
            assertThat(bazel.commands.stream().filter(c -> c.get(0).equals("build")).toList()).as(selection)
                    .allSatisfy(command -> assertThat(selected(command)).isEqualTo(expectedSelection(selection, false)));
            assertThat(lines).as(selection).noneMatch(line -> line.contains(REPORT));
        }
    }

    // --- the selection line (R10-F1, option (B)): one per build that passes a project-cache configuration ---

    private static final String LINE = "project cache config=";

    private static List<String> selectionLines(List<String> lines) {
        return lines.stream().filter(line -> line.contains(LINE)).toList();
    }

    @Test
    void theSelectionLine_isLoggedByEachBuild_andNotByInfo_forEachPassedForm() throws IOException {
        Map<String, String> forms = new java.util.LinkedHashMap<>();
        forms.put("cohub-cache@b-cache", line(READ, READ, MATCH));
        forms.put("cohub-cache-write@b-cache", line(WRITE, WRITE, MATCH));
        forms.put("cohub-cache", line(READ, READ, UNCHECKED));
        for (Map.Entry<String, String> form : forms.entrySet()) {
            RecordingBazel bazel = new RecordingBazel();
            BazelBuildRunner runner = runner(bazel, Map.of("PROTOLAKE_BAZEL_CONFIG", form.getKey()));
            List<String> lines = publishAll(runner, bazel, definedLake());
            // The build and aspect build each log the selection. Info passes its options silently.
            // The query and the runs pass no selection.
            assertThat(selectionLines(lines)).as(form.getKey()).hasSize(2)
                    .allSatisfy(line -> assertThat(line).isEqualTo("INFO " + form.getValue()));
        }

        // The write selection with a token forwarded: the line names the configuration actually passed.
        RecordingBazel bazel = new RecordingBazel();
        BazelBuildRunner runner = runner(bazel, Map.of("PROTOLAKE_BAZEL_CONFIG", "cohub-cache-write@b-cache",
                "NPM_REGISTRY_TOKEN", MARKER));
        List<String> lines = publishAll(runner, bazel, definedLake());
        assertThat(selectionLines(lines)).hasSize(2).allSatisfy(line -> assertThat(line)
                .isEqualTo("INFO " + line(WRITE, READ, MATCH)).doesNotContain(MARKER));
    }

    @Test
    void noSelectionLine_forASelectionThatPassesNoProjectCacheConfiguration() throws IOException {
        for (String selection : List.of("ci", "remote", "local", "nightly")) {
            RecordingBazel bazel = new RecordingBazel();
            List<String> lines = publishAll(runner(bazel, Map.of("PROTOLAKE_BAZEL_CONFIG", selection)), bazel,
                    definedLake());
            assertThat(selectionLines(lines)).as(selection).isEmpty();
        }
        RecordingBazel bazel = new RecordingBazel();
        assertThat(selectionLines(publishAll(runner(bazel, Map.of()), bazel, definedLake()))).isEmpty();
    }

    // Not a bucket name, so a selection that holds it after a project-cache name may not show it either.
    private static final String SELECTION_MARKER = "MARKER:5c0e77a4/selection";

    @Test
    void aValueThatIsNoAllowedSelection_reachesNoLogLineAndNoArgument_whereverACredentialSitsInIt()
            throws IOException {
        // selection -> the warning its builds log: an unknown value with the marker alone, before
        // an '@', after one and behind a space; then a project-cache name with no bucket name after it.
        Map<String, String> selections = new java.util.LinkedHashMap<>();
        String unknown = "Ignoring unknown PROTOLAKE_BAZEL_CONFIG value";
        selections.put(SELECTION_MARKER, unknown);
        selections.put("https://reader:" + SELECTION_MARKER + "@cache.example/bucket", unknown);
        selections.put("cohub-cach@" + SELECTION_MARKER, unknown);
        selections.put(" cohub-cache@" + SELECTION_MARKER, unknown);
        selections.put("cohub-cache@" + SELECTION_MARKER, "building without the project's Bazel cache");
        selections.put("cohub-cache-write@https://reader:" + SELECTION_MARKER + "@storage.googleapis.com/b-cache",
                "building without the project's Bazel cache");
        for (Map.Entry<String, String> selection : selections.entrySet()) {
            for (Map<String, String> tokens : List.of(Map.<String, String>of(), Map.of("REGISTRY_TOKEN", MARKER))) {
                String why = selection.getKey() + " with " + tokens.keySet();
                RecordingBazel bazel = new RecordingBazel();
                List<String> lines = publishAll(runner(bazel, environment(selection.getKey(), tokens)), bazel,
                        definedLake());

                assertThat(lines).as(why).anyMatch(line -> line.startsWith("WARN")
                        && line.contains(selection.getValue()));
                assertThat(lines).as(why).noneMatch(line -> line.contains(SELECTION_MARKER));
                assertThat(selectionLines(lines)).as(why).isEmpty();
                assertThat(bazel.commands).as(why).isNotEmpty().allSatisfy(command -> {
                    assertThat(selected(command)).as(why).isEmpty();
                    assertThat(String.join(" ", command)).as(why).doesNotContain(SELECTION_MARKER);
                });
            }
        }
    }

    @Test
    void eachChangedNameState_logsTheOmissionWarning_andNoSelectionLine_andTheMatchingFileLogsTheLine()
            throws IOException {
        Map<String, String> states = new java.util.LinkedHashMap<>();
        // state -> selection, each over a lake set up for it below
        states.put("changed name, apply first", "cohub-cache-write@new-cache");
        states.put("changed name, merge first", "cohub-cache@old-cache");
        states.put("empty bucket", "cohub-cache-write@");
        states.put("write name with no bucket", "cohub-cache-write");
        states.put("file missing", "cohub-cache@b-cache");
        states.put("address unreadable", "cohub-cache-write@b-cache");
        for (Map.Entry<String, String> state : states.entrySet()) {
            Path lake = switch (state.getKey()) {
                case "changed name, apply first" -> lake("old-cache");
                case "changed name, merge first" -> lake("new-cache");
                case "file missing" -> {
                    Path missing = lake("b-cache");
                    Files.delete(missing.resolve(".bazelrc.cohub-cache"));
                    yield missing;
                }
                case "address unreadable" -> {
                    Path unread = lake("b-cache");
                    Files.writeString(unread.resolve(".bazelrc.cohub-cache"),
                            BazelConfigSelectionTest.rendered("b-cache") + BazelConfigSelectionTest.rendered("b-cache"));
                    yield unread;
                }
                default -> lake("b-cache");
            };
            RecordingBazel bazel = new RecordingBazel();
            List<String> lines = publishAll(runner(bazel, Map.of("PROTOLAKE_BAZEL_CONFIG", state.getValue())), bazel,
                    lake);
            assertThat(selectionLines(lines)).as(state.getKey()).isEmpty();
            assertThat(lines).as(state.getKey()).anyMatch(line -> line.startsWith("WARN")
                    && line.contains("building without the project's Bazel cache"));
            assertThat(bazel.commands).as(state.getKey()).allSatisfy(command -> assertThat(selected(command)).isEmpty());
        }

        // The same selections over a file for the bucket they name are passed, and log the line.
        for (String selection : List.of("cohub-cache-write@new-cache", "cohub-cache@old-cache")) {
            String bucket = selection.substring(selection.indexOf('@') + 1);
            RecordingBazel bazel = new RecordingBazel();
            List<String> lines = publishAll(runner(bazel, Map.of("PROTOLAKE_BAZEL_CONFIG", selection)), bazel,
                    lake(bucket));
            String name = selection.substring(0, selection.indexOf('@'));
            assertThat(selectionLines(lines)).as(selection).containsExactly(
                    "INFO " + line(name, name, MATCH), "INFO " + line(name, name, MATCH));
        }
    }

    private static final String TYPED_BUCKET = "marker-51b7-selection";
    private static final String FILE_BUCKET = "marker-93ac-render";
    private static final String OMIT_READ =
            "PROTOLAKE_BAZEL_CONFIG requested cohub-cache: building without the project's Bazel cache: ";
    private static final String OMIT_WRITE =
            "PROTOLAKE_BAZEL_CONFIG requested cohub-cache-write: building without the project's Bazel cache: ";
    private static final String SELECT_WRITE =
            " Select cohub-cache-write@<bucket> with the bucket the repository's BAZEL_CACHE_BUCKET variable holds.";
    private static final String MERGE =
            " They agree once both base-deploy's apply and the lake's merge of the project's cache entry have landed.";
    private static final String GENERATE = " Render the lake again with the cohub engine's Generate and merge it.";

    /** Check the exact messages returned by the selector and emitted by a build. */
    private void assertMessages(Path lake, String selection, Map<String, String> tokens, String success,
                                String... warnings) throws IOException {
        Map<String, String> env = environment(selection, tokens);
        BazelConfigSelection.Result result = BazelConfigSelection.select(selection, lake, env);
        assertThat(result.warnings()).containsExactly(warnings);
        assertThat(result.line()).isEqualTo(success);

        BazelBuildRunner runner = runner(new RecordingBazel(), env);
        List<String> lines = logged(() -> runner.buildTarget(lake, ".", BuildOperationMetadata.getDefaultInstance()));
        assertThat(lines).noneMatch(log -> log.contains(TYPED_BUCKET) || log.contains(FILE_BUCKET) || log.contains(MARKER));
        assertThat(lines.stream().filter(log -> log.startsWith("WARN") && !log.contains(REPORT))
                .map(log -> log.substring(log.indexOf(' ') + 1)).toList()).containsExactly(warnings);
        assertThat(selectionLines(lines)).isEqualTo(success == null ? List.of() : List.of("INFO " + success));
    }

    @Test
    void bucketComparisonsAndTokenDowngradesLogOnlyTheSourcesAndTheirStatus() throws IOException {
        Path lake = lake(FILE_BUCKET);
        String bareWrite = OMIT_WRITE + "cohub-cache-write is passed only in a selection that names a bucket. ";
        assertMessages(lake, READ, Map.of(), line(READ, READ, UNCHECKED));
        assertMessages(lake, WRITE, Map.of(), null, bareWrite + BazelConfigSelectionTest.MISSING + SELECT_WRITE);
        assertMessages(lake, WRITE + "@", Map.of(), null, OMIT_WRITE + BazelConfigSelectionTest.EMPTY + SELECT_WRITE);
        assertMessages(lake, WRITE + "@" + TYPED_BUCKET + "/", Map.of(), null,
                OMIT_WRITE + BazelConfigSelectionTest.INVALID + " .bazelrc.cohub-cache names a bucket." + SELECT_WRITE);
        assertMessages(lake, READ + "@" + TYPED_BUCKET, Map.of(), null, OMIT_READ + DIFFER + MERGE);
        assertMessages(lake, WRITE + "@" + FILE_BUCKET, Map.of(), line(WRITE, WRITE, MATCH));
        String downgrade = "PROTOLAKE_BAZEL_CONFIG requested cohub-cache-write: REGISTRY_TOKEN is set, and a lake's .bazelrc"
                + " forwards it to every Bazel action (--action_env), so entries written now could hold it:"
                + " passing cohub-cache, which only reads, if the cache checks pass. ";
        String noToken = " A job that writes the cache sets no registry token.";
        assertMessages(lake, WRITE + "@" + FILE_BUCKET, Map.of("REGISTRY_TOKEN", MARKER), line(WRITE, READ, MATCH),
                downgrade + MATCH + noToken);
        assertMessages(lake, WRITE + "@" + FILE_BUCKET, Map.of("NPM_REGISTRY_TOKEN", MARKER), line(WRITE, READ, MATCH),
                downgrade.replace("REGISTRY_TOKEN", "NPM_REGISTRY_TOKEN") + MATCH + noToken);
        assertMessages(lake, WRITE + "@" + TYPED_BUCKET, Map.of("REGISTRY_TOKEN", MARKER), null,
                downgrade + DIFFER + noToken, OMIT_WRITE + DIFFER + MERGE);
        assertMessages(lake, WRITE + "@" + FILE_BUCKET, Map.of("REGISTRY_TOKEN", MARKER, "NPM_REGISTRY_TOKEN", MARKER),
                line(WRITE, READ, MATCH), "PROTOLAKE_BAZEL_CONFIG requested cohub-cache-write: REGISTRY_TOKEN and"
                        + " NPM_REGISTRY_TOKEN are set, and a lake's .bazelrc forwards them to every Bazel action (--action_env),"
                        + " so entries written now could hold them: passing cohub-cache, which only reads, if the cache checks pass. "
                        + MATCH + noToken);
    }

    @Test
    void undefinedConfigurationsAndUnreadableAddressesLogTheCauseAndRemedy() throws IOException {
        Path lake = lake(FILE_BUCKET);
        Path rc = lake.resolve(".bazelrc");
        Path file = lake.resolve(".bazelrc.cohub-cache");
        String selection = READ + "@" + TYPED_BUCKET;
        String undefined = OMIT_READ + "the lake does not define cohub-cache: ";
        Files.writeString(rc, "");
        assertMessages(lake, selection, Map.of(), null, undefined + ".bazelrc does not import .bazelrc.cohub-cache."
                + " Add the line `try-import %workspace%/.bazelrc.cohub-cache` to .bazelrc. " + DIFFER);
        Files.delete(rc);
        assertMessages(lake, selection, Map.of(), null, undefined + ".bazelrc is not in the lake."
                + " Restore it with the line `try-import %workspace%/.bazelrc.cohub-cache`. " + DIFFER);
        Files.createDirectory(rc);
        assertMessages(lake, selection, Map.of(), null, undefined + ".bazelrc is not a regular file."
                + " Restore it with the line `try-import %workspace%/.bazelrc.cohub-cache`. " + DIFFER);
        Files.delete(rc);
        Files.writeString(rc, BazelConfigSelectionTest.BAZELRC);

        String addressProblem = "PROTOLAKE_BAZEL_CONFIG names a bucket. .bazelrc.cohub-cache names no bucket the runner can read: ";
        String noAddress = addressProblem + "it holds no --remote_cache address.";
        Files.writeString(file, "");
        assertMessages(lake, selection, Map.of(), null, undefined + ".bazelrc.cohub-cache defines no cohub-cache configuration."
                + GENERATE + " " + noAddress);
        Files.writeString(file, "build:cohub-cache --google_default_credentials\n");
        assertMessages(lake, selection, Map.of(), null, OMIT_READ + noAddress + GENERATE);
        Files.writeString(file, BazelConfigSelectionTest.rendered(FILE_BUCKET).repeat(2));
        assertMessages(lake, selection, Map.of(), null,
                OMIT_READ + addressProblem + "it holds 2 --remote_cache addresses." + GENERATE);
        Files.writeString(file, BazelConfigSelectionTest.rendered(FILE_BUCKET + "/path"));
        assertMessages(lake, selection, Map.of(), null, OMIT_READ + addressProblem
                + "its address is not the line build:cohub-cache --remote_cache=https://storage.googleapis.com/<bucket>." + GENERATE);
        Files.delete(file);
        assertMessages(lake, selection, Map.of(), null, undefined + ".bazelrc.cohub-cache is not in the lake."
                + " The cohub engine renders it while the project's Bazel cache entry names a bucket:"
                + " merge the lake's render of that entry, or leave PROTOLAKE_BAZEL_CONFIG unset. " + BazelConfigSelectionTest.ABSENT);
        Files.write(file, new byte[] {(byte) 0xc3, 0x28});
        assertMessages(lake, selection, Map.of(), null, undefined + ".bazelrc.cohub-cache cannot be read (MalformedInputException)."
                + " Replace it with the file the cohub engine renders: run its Generate and merge it."
                + " PROTOLAKE_BAZEL_CONFIG names a bucket. .bazelrc.cohub-cache cannot be read (MalformedInputException).");
        Files.delete(file);
        Files.createDirectory(file);
        assertMessages(lake, selection, Map.of(), null, undefined + ".bazelrc.cohub-cache is not a regular file."
                + " Replace it with the file the cohub engine renders: run its Generate and merge it."
                + " PROTOLAKE_BAZEL_CONFIG names a bucket. .bazelrc.cohub-cache is not a regular file.");
    }

    private static final String MAVEN = "//cohub/vdp:publish_vdp_to_maven";
    private static final String MAVEN_LOCAL = "//cohub/vdp:publish_vdp_to_maven_local";
    private static final String PYPI = "//cohub/vdp:publish_vdp_to_pypi";
    private static final String NPM = "//cohub/vdp:publish_vdp_to_npm";

    @Test
    void localMode_picksLocalTwin_dropsReleaseTarget() {
        List<String> selected = BazelBuildRunner.selectMavenTargetsForMode(
                List.of(MAVEN, MAVEN_LOCAL, PYPI, NPM), "/home/protolake/.m2/repository");

        assertThat(selected).containsExactly(MAVEN_LOCAL, PYPI, NPM);
    }

    @Test
    void localMode_fileScheme_picksLocalTwin() {
        List<String> selected = BazelBuildRunner.selectMavenTargetsForMode(
                List.of(MAVEN, MAVEN_LOCAL), "file:///home/protolake/.m2/repository");

        assertThat(selected).containsExactly(MAVEN_LOCAL);
    }

    @Test
    void remoteMode_picksReleaseTarget_dropsLocalTwin() {
        List<String> selected = BazelBuildRunner.selectMavenTargetsForMode(
                List.of(MAVEN, MAVEN_LOCAL, PYPI), "https://us-maven.pkg.dev/x/y");

        assertThat(selected).containsExactly(MAVEN, PYPI);
    }

    @Test
    void localMode_lakeWithoutLocalTwin_fallsBackToReleaseTarget() {
        // Lakes generated before the _local twin existed: publish something
        // (with a warning) rather than nothing.
        List<String> selected = BazelBuildRunner.selectMavenTargetsForMode(
                List.of(MAVEN, PYPI), null);

        assertThat(selected).containsExactly(MAVEN, PYPI);
    }

    @Test
    void bazelBinFrom_takesThePathAfterWarningsThatQuotePaths() {
        String output = """
                (02:01:15) WARNING: /proto-lake/lake/BUILD.bazel:94:19: target is deprecated
                Starting local Bazel server and connecting to it...
                /home/protolake/.cache/bazel/execroot/_main/bazel-out/aarch64-fastbuild/bin
                """;

        assertThat(BazelBuildRunner.bazelBinFrom(output))
                .contains(Path.of("/home/protolake/.cache/bazel/execroot/_main/bazel-out/aarch64-fastbuild/bin"));
        assertThat(BazelBuildRunner.bazelBinFrom("ERROR: no MODULE.bazel\n")).isEmpty();
    }

    @Test
    void nonMavenTargets_passThroughUnchanged_bothModes() {
        assertThat(BazelBuildRunner.selectMavenTargetsForMode(List.of(PYPI, NPM), null))
                .containsExactly(PYPI, NPM);
        assertThat(BazelBuildRunner.selectMavenTargetsForMode(List.of(PYPI, NPM), "https://r"))
                .containsExactly(PYPI, NPM);
    }
}
