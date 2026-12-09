package space.cohub.vdp.protolake.pipeline;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.opentest4j.TestAbortedException;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import java.util.zip.ZipFile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The wheel builder reads no package index: pip runs with
 * {@code --no-build-isolation} and {@code --no-index}, and only when the
 * interpreter has pip, setuptools and a bdist_wheel provider. The builder
 * names each missing requirement or reports why it could not check, then
 * exits 1 before pip. Runs the builder template through python3, as
 * ApiSpecPackagingTest does.
 *
 * <p>A stub package on PYTHONPATH stands for a present module, and a
 * sitecustomize there hides a missing one, in the builder and in the children
 * it starts. One case installs a finder whose pip lookup disables local
 * distutils for subsequent setuptools imports. The stub pip records its arguments
 * and writes a wheel. The stubs refuse by raising, never with {@code assert}:
 * the caller's PYTHONOPTIMIZE reaches the builder and its children and would
 * remove it. Skipped when python3 is not on the PATH.
 */
class WheelBuilderOfflineTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final String PROVIDER = "a bdist_wheel provider (setuptools.command.bdist_wheel or wheel)";

    private static final String SITECUSTOMIZE = """
            import os, sys
            for name in os.environ.get("PROTOLAKE_TEST_HIDE_MODULES", "").split(","):
                if name:
                    sys.modules[name] = None
            """;

    private static final String PIP_MAIN = """
            import json, os, sys, zipfile
            with open(os.environ["PROTOLAKE_TEST_PIP_LOG"], "a") as log:
                log.write(json.dumps(sys.argv[1:]) + "\\n")
            wheel_dir = sys.argv[sys.argv.index("--wheel-dir") + 1]
            with zipfile.ZipFile(os.path.join(wheel_dir, "demo_proto-1.2.3-py3-none-any.whl"), "w") as whl:
                whl.writestr("demo/__init__.py", "")
            """;

    @TempDir
    Path tmp;

    private String python;
    private Path builder;
    private Path bundleYaml;

    @BeforeEach
    void setUp() throws Exception {
        assumeWithReason(pythonAvailable(), "python3 not available on PATH");
        python = python3();
        Path bundler = Files.createDirectories(tmp.resolve("tools/bundler"));
        for (String name : List.of("wheel_builder_generated.py", "api_spec_files_generated.py")) {
            Files.writeString(bundler.resolve(name), resource("templates/tools/bundler/" + name));
        }
        builder = bundler.resolve("wheel_builder_generated.py");
        bundleYaml = tmp.resolve("bundle.yaml");
        Files.writeString(bundleYaml, "name: demo\nversion: \"1.2.3\"\n");
    }

    static Stream<Arguments> toolchains() {
        List<Arguments> cases = new ArrayList<>();
        for (boolean pip : new boolean[] {true, false}) {
            for (boolean setuptools : new boolean[] {true, false}) {
                for (boolean provider : new boolean[] {true, false}) {
                    cases.add(Arguments.of(pip, setuptools, provider));
                }
            }
        }
        return cases.stream();
    }

    @ParameterizedTest(name = "pip={0} setuptools={1} bdist_wheel provider={2}")
    @MethodSource("toolchains")
    void pipRunsOnlyWithPipSetuptoolsAndABdistWheelProvider(boolean pip, boolean setuptools, boolean provider)
            throws Exception {
        assertToolchain(pip, setuptools, provider, "", "");
    }

    @Test
    void pipLookupCannotDisableLocalDistutilsForSetuptools() throws Exception {
        assertToolchain(true, true, true, """
                import traceback

                class DistutilsFinder:
                    local_distutils = True
                    def find_spec(self, fullname, path, target=None):
                        if fullname == "pip":
                            if "setuptools" in sys.modules:
                                raise AssertionError("pip lookup inherited a setuptools import")
                            # setuptools 58 reads each frame's __file__ when checking for a build script.
                            if any(frame.f_globals["__file__"].endswith("setup.py")
                                   for frame, _ in traceback.walk_stack(None)):
                                return
                            self.local_distutils = False

                distutils_finder = DistutilsFinder()
                sys.meta_path.insert(0, distutils_finder)
                """, """
                import sys
                finder = sys.modules["sitecustomize"].distutils_finder
                if finder not in sys.meta_path or not finder.local_distutils:
                    raise AssertionError("expected setuptools' local distutils")
                """);
    }

    private void assertToolchain(boolean pip, boolean setuptools, boolean provider,
                                 String startupHook, String setuptoolsCheck) throws Exception {
        Path stubs = Files.createDirectories(tmp.resolve("stubs"));
        write(stubs.resolve("sitecustomize.py"), SITECUSTOMIZE + startupHook);
        List<String> hidden = new ArrayList<>();
        if (pip) {
            write(stubs.resolve("pip/__init__.py"), "");
            write(stubs.resolve("pip/__main__.py"), PIP_MAIN);
        } else {
            hidden.add("pip");
        }
        if (setuptools) {
            write(stubs.resolve("setuptools/__init__.py"), setuptoolsCheck + "__version__ = \"80.9.0-stub\"\n");
            write(stubs.resolve("setuptools/command/__init__.py"), "");
        } else {
            hidden.add("setuptools");
        }
        if (provider && setuptools) {
            write(stubs.resolve("setuptools/command/bdist_wheel.py"), "");
            hidden.add("wheel");
        } else if (provider) {
            write(stubs.resolve("wheel/__init__.py"), "");
        } else {
            hidden.add("wheel");
        }
        Path pipLog = tmp.resolve("pip-argv.jsonl");
        Path output = tmp.resolve("out/demo_proto-1.2.3-py3-none-any.whl");

        Result result = runBuilder(Map.of("PYTHONPATH", stubs.toString(),
                        "PROTOLAKE_TEST_HIDE_MODULES", String.join(",", hidden),
                        "PROTOLAKE_TEST_PIP_LOG", pipLog.toString()),
                "--output", output.toString(), "--package-name", "demo-proto", "--bundle-yaml", bundleYaml.toString());

        if (pip && setuptools && provider) {
            assertThat(result.exit).as(result.toString()).isZero();
            List<String> commands = Files.readAllLines(pipLog);
            assertThat(commands).as("pip commands").hasSize(1);
            List<String> argv = JSON.readValue(commands.get(0), new TypeReference<List<String>>() { });
            assertThat(argv).startsWith("wheel", ".", "--wheel-dir", ".", "--no-deps")
                    .contains("--no-build-isolation", "--no-index");
            assertThat(result.stdout.split("\n")).contains(
                    "Building the wheel offline with setuptools 80.9.0-stub from " + stubs.resolve("setuptools"));
            assertThat(output).exists();
        } else {
            String missing = String.join(", ", Stream.of(
                            pip ? null : "pip", setuptools ? null : "setuptools", provider ? null : PROVIDER)
                    .filter(name -> name != null).toList());
            assertThat(result.exit).as(result.toString()).isEqualTo(1);
            assertThat(pipLog).as("pip must not run").doesNotExist();
            List<String> errors = Stream.of(result.stderr.split("\n")).filter(line -> line.startsWith("Error:")).toList();
            assertThat(errors).as(result.toString()).hasSize(1);
            assertThat(errors.get(0)).contains(
                    python + " (Python ",
                    ") is missing " + missing + ". ",
                    "protolake builds wheels with the Python toolchain's own setuptools and never downloads one.",
                    "python-build-standalone build carries setuptools, as 3.11's does,",
                    "or move the wheel build off setuptools.");
            assertThat(output).doesNotExist();
        }
    }

    @Test
    void aSetuptoolsThatFailsToImport_refusesBeforePip_withTheChecksOwnError() throws Exception {
        Path stubs = Files.createDirectories(tmp.resolve("stubs"));
        write(stubs.resolve("pip/__init__.py"), "");
        write(stubs.resolve("pip/__main__.py"), PIP_MAIN);
        write(stubs.resolve("setuptools/__init__.py"), "raise RuntimeError(\"broken setuptools stub\")\n");
        Path pipLog = tmp.resolve("pip-argv.jsonl");

        Result result = runBuilder(Map.of("PYTHONPATH", stubs.toString(), "PROTOLAKE_TEST_PIP_LOG", pipLog.toString()),
                "--output", tmp.resolve("out/demo.whl").toString(), "--package-name", "demo-proto",
                "--bundle-yaml", bundleYaml.toString());

        assertThat(result.exit).as(result.toString()).isEqualTo(1);
        assertThat(pipLog).as("pip must not run").doesNotExist();
        assertThat(result.stderr.lines().toList()).singleElement().asString()
                .startsWith("Error: cannot check " + python + " for pip, setuptools and " + PROVIDER
                        + ": the check exited 1 and printed b")
                .contains("Traceback (most recent call last):", "RuntimeError: broken setuptools stub");
    }

    private static final String REPORT = """
            {"modules":{"pip":true,"setuptools":true,"setuptools.command.bdist_wheel":true,"wheel":false},"setuptools":["1","/st"]}
            """.strip();

    static Stream<Arguments> unreadReports() {
        return Stream.of(
                Arguments.of("ok", "noise\nnot JSON\n", "the check printed b'not JSON'"),
                Arguments.of("ok", "", "the check printed nothing on stdout"),
                Arguments.of("ok", "{}", "'modules'"),
                Arguments.of("ok", "null", "the check printed b'null'"),
                // CPython 3.12 can decode thousands of nested arrays before it raises RecursionError.
                Arguments.of("ok", "[".repeat(10_000) + "]".repeat(10_000), "recursion"),
                Arguments.of("ok", REPORT.replace(",\"setuptools\":[\"1\",\"/st\"]", ""), "setuptools"),
                Arguments.of("ok", REPORT.replace("\"pip\":true,", ""), "pip"),
                Arguments.of("ok", REPORT.replace("\"wheel\":false", "\"wheel\":0"), "modules.wheel must be a boolean"),
                Arguments.of("ok", REPORT.replace("[\"1\",\"/st\"]", "null"), "setuptools must give"),
                Arguments.of("ok", REPORT.replace("[\"1\",\"/st\"]", "\"xy\""), "setuptools must give"),
                Arguments.of("ok", REPORT.replace("[\"1\",\"/st\"]", "[\"1\"]"), "setuptools must give"),
                Arguments.of("ok", REPORT.replace("[\"1\",\"/st\"]", "[\"1\",\"\"]"), "setuptools must give"),
                Arguments.of("ok", REPORT.replace("[\"1\",\"/st\"]", "[\"1\",false]"), "setuptools must give"),
                Arguments.of("ok", REPORT.replace("\"setuptools\":true", "\"setuptools\":false"),
                        "setuptools must be null"),
                Arguments.of("launch", "", "could not run the check"),
                Arguments.of("utf8", "", "codec can't decode byte"),
                Arguments.of("timeout", "", "timed out after 60 seconds and printed nothing"),
                Arguments.of("slow", REPORT, "timed out after 60 seconds and printed"),
                // Three 20-second answers leave the fourth probe with no time.
                Arguments.of("spent-budget", REPORT, "timed out after 60 seconds and printed"),
                // 20225/1024 s per answer leaves each later offer exact in binary and on no quarter, hundredth or
                // thousandth of a second: a time left rounded to a quarter second (nearest, up or down), to a
                // hundredth (nearest or up) or to a thousandth (nearest) fails the stub's equality check.
                Arguments.of("fractional-budget", REPORT, "timed out after 60 seconds and printed"),
                Arguments.of("nonzero", REPORT, "the check exited 7 and printed"),
                Arguments.of("nonzero", "probe stopped", "the check exited 7 and printed b'probe stopped'"));
    }

    @ParameterizedTest(name = "probe {index}: {2}")
    @MethodSource("unreadReports")
    void unreadProbeRefusesBeforePip(String mode, String stdout, String reason) throws Exception {
        Path stubs = Files.createDirectories(tmp.resolve("stubs"));
        write(stubs.resolve("pip/__init__.py"), "");
        write(stubs.resolve("pip/__main__.py"), PIP_MAIN);
        write(stubs.resolve("sitecustomize.py"), """
                import os, subprocess, sys, time
                run = subprocess.run
                mode = os.environ["PROBE_MODE"]
                seconds_per_answer = {"slow": 40, "spent-budget": 20, "fractional-budget": 20225 / 1024}.get(mode)
                if seconds_per_answer is not None:
                    elapsed = 0
                    time.monotonic = lambda: elapsed
                def answer(args, **kwargs):
                    if args[:2] in ([sys.executable, "-"], [sys.executable, "-c"]):
                        if mode == "launch":
                            raise OSError("probe unavailable")
                        if mode == "utf8":
                            return subprocess.CompletedProcess(args, 0, bytes([255]), b"")
                        if mode == "timeout":
                            raise subprocess.TimeoutExpired(args, kwargs["timeout"])
                        if seconds_per_answer is not None:
                            global elapsed
                            timeout = kwargs["timeout"]
                            if timeout != 60 - elapsed:
                                raise AssertionError(f"{args[-1]} got {timeout}s with {60 - elapsed}s left")
                            if timeout < seconds_per_answer:
                                output = os.environ["PROBE_STDOUT"].encode()
                                raise subprocess.TimeoutExpired(args, timeout, output)
                            elapsed += seconds_per_answer
                        return subprocess.CompletedProcess(args, 7 if mode == "nonzero" else 0,
                                                           os.environ["PROBE_STDOUT"].encode(), b"")
                    return run(args, **kwargs)
                subprocess.run = answer
                """);
        Path pipLog = tmp.resolve("pip-argv.jsonl");
        Result result = runBuilder(Map.of("PYTHONPATH", stubs.toString(), "PROBE_MODE", mode, "PROBE_STDOUT", stdout,
                        "PROTOLAKE_TEST_PIP_LOG", pipLog.toString()),
                "--output", tmp.resolve("out/demo.whl").toString(), "--package-name", "demo-proto",
                "--bundle-yaml", bundleYaml.toString());

        assertThat(result.exit).as(result.toString()).isEqualTo(1);
        assertThat(pipLog).doesNotExist();
        assertThat(result.stderr.lines().toList()).singleElement().asString()
                .startsWith("Error: cannot check " + python + " for pip, setuptools and " + PROVIDER + ": ")
                .contains(reason, "rerun the build.").doesNotContain("import importlib.util");
        if (!stdout.isEmpty()) {
            assertThat(result.stderr).contains(stdout.stripTrailing().lines().reduce((a, b) -> b).orElseThrow());
        }
    }

    @Test
    void realBuildGuardAcceptsTheWheelPackageAsProvider() throws Exception {
        Path stubs = Files.createDirectories(tmp.resolve("stubs"));
        write(stubs.resolve("pip/__init__.py"), "");
        write(stubs.resolve("setuptools/__init__.py"), "__version__ = '58.0.4'\n");
        write(stubs.resolve("setuptools/command/__init__.py"), "");
        write(stubs.resolve("wheel/__init__.py"), "");

        assertDoesNotThrow(() -> requireRealToolchain(Map.of("PYTHONPATH", stubs.toString())));
    }

    @Test
    void realBuildSkipPrintsTheMissingModule() throws Exception {
        Path stubs = Files.createDirectories(tmp.resolve("stubs"));
        write(stubs.resolve("sitecustomize.py"), SITECUSTOMIZE);
        PrintStream original = System.out;
        ByteArrayOutputStream console = new ByteArrayOutputStream();
        try (PrintStream capture = new PrintStream(console, true, StandardCharsets.UTF_8)) {
            System.setOut(capture);
            assertThrows(TestAbortedException.class, () -> requireRealToolchain(Map.of(
                    "PYTHONPATH", stubs.toString(), "PROTOLAKE_TEST_HIDE_MODULES", "pip")));
        } finally {
            System.setOut(original);
        }
        assertThat(console.toString(StandardCharsets.UTF_8)).contains(
                "Skipping wheel builder test: Error: cannot build the wheel offline: " + python, "is missing pip");
    }

    @Test
    void realWheel_buildsOffline_whenTheInterpreterCanBuildOffline() throws Exception {
        requireRealToolchain(Map.of());
        Path src = Files.createDirectories(tmp.resolve("src/demo/v1"));
        Files.writeString(src.resolve("demo_pb2.py"), "DESCRIPTOR = None\n");
        Path output = tmp.resolve("out/demo_proto-1.2.3-py3-none-any.whl");

        // Any index read fails at a closed local port.
        Result result = runBuilder(Map.of("PIP_INDEX_URL", "http://127.0.0.1:9/simple/",
                        "PIP_CONFIG_FILE", "/dev/null", "PIP_RETRIES", "0", "PIP_TIMEOUT", "5",
                        "PIP_CACHE_DIR", tmp.resolve("pip-cache").toString()),
                "--output", output.toString(), "--package-name", "demo-proto", "--bundle-yaml", bundleYaml.toString(),
                "--py-files", "src/demo/v1/demo_pb2.py");

        assertThat(result.exit).as(result.toString()).isZero();
        assertThat(result.stdout).contains("Building the wheel offline with setuptools ");
        try (ZipFile wheel = new ZipFile(output.toFile())) {
            assertThat(wheel.getEntry("src/demo/v1/demo_pb2.py")).isNotNull();
        }
    }

    private record Result(int exit, String stdout, String stderr) {
        @Override
        public String toString() {
            return "exit " + exit + "\nstdout:\n" + stdout + "\nstderr:\n" + stderr;
        }
    }

    private Result runBuilder(Map<String, String> env, String... args) throws Exception {
        List<String> command = new ArrayList<>(List.of(builder.toString()));
        command.addAll(List.of(args));
        return runPython(env, command);
    }

    private Result runPython(Map<String, String> env, List<String> args) throws Exception {
        List<String> command = new ArrayList<>(List.of(python));
        command.addAll(args);
        Path stdout = Files.createTempFile(tmp, "builder", ".out");
        Path stderr = Files.createTempFile(tmp, "builder", ".err");
        ProcessBuilder pb = new ProcessBuilder(command).directory(tmp.toFile())
                .redirectOutput(stdout.toFile()).redirectError(stderr.toFile());
        pb.environment().keySet().removeIf(name -> name.startsWith("PIP_") || name.toLowerCase().endsWith("_proxy"));
        pb.environment().put("PYTHONNOUSERSITE", "1");
        pb.environment().put("PYTHONDONTWRITEBYTECODE", "1");
        pb.environment().putAll(env);
        Process process = pb.start();
        process.getOutputStream().close();
        if (!process.waitFor(120, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new AssertionError("wheel builder timed out:\n" + Files.readString(stderr));
        }
        return new Result(process.exitValue(), Files.readString(stdout), Files.readString(stderr));
    }

    private void requireRealToolchain(Map<String, String> env) throws Exception {
        Result check = runPython(env, List.of("-c", """
                import sys
                sys.path.insert(0, sys.argv[1])
                from wheel_builder_generated import check_offline_toolchain
                check_offline_toolchain(".")
                """, builder.getParent().toString()));
        assumeWithReason(!(check.exit == 1 && check.stderr.startsWith("Error: cannot build the wheel offline: ")),
                check.stderr.strip());
        assertThat(check.exit).as(check.toString()).isZero();
    }

    private static void assumeWithReason(boolean available, String reason) {
        if (!available) {
            System.out.println("Skipping wheel builder test: " + reason);
            assumeTrue(false, reason);
        }
    }

    private static void write(Path path, String content) throws IOException {
        Files.createDirectories(path.getParent());
        Files.writeString(path, content);
    }

    private static String resource(String path) throws IOException {
        try (InputStream in = WheelBuilderOfflineTest.class.getClassLoader().getResourceAsStream(path)) {
            assertThat(in).as("resource %s", path).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static String python3() throws Exception {
        Process process = new ProcessBuilder("python3", "-c", "import sys; print(sys.executable)")
                .redirectErrorStream(true).start();
        String path = new String(process.getInputStream().readAllBytes()).trim();
        assertThat(process.waitFor(10, TimeUnit.SECONDS)).isTrue();
        return path;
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
