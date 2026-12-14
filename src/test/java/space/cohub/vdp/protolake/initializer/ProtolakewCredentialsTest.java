package space.cohub.vdp.protolake.initializer;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.abort;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Runs the rendered wrapper in a fresh environment. Its PATH contains a recording docker
 * stand-in and the utilities the wrapper calls. Only dummy credentials are used.
 */
class ProtolakewCredentialsTest {

    /** The credentials, in the order protolakew passes them. */
    private static final List<String> CREDENTIALS =
            List.of("REGISTRY_TOKEN", "MAVEN_PASSWORD", "NPM_REGISTRY_TOKEN");
    private static final String IMAGE = "ghcr.io/cohub-space/protolake:latest";
    private static final String REFUSAL_MARKER = "dummy-refusal-marker";
    private static final String EQUALS_FORM = "--registry-token=" + REFUSAL_MARKER;
    /** Fixed, so a failure reproduces; each message names its iteration. */
    private static final long SEED = 1129L;
    private static final int ITERATIONS = 50;

    @TempDir
    Path tempDir;

    private String bash;
    private Path lake;
    private Path home;
    private Path bin;

    @BeforeEach
    void setUp() throws Exception {
        bash = bashOnPath();
        assumeTrue(bash != null, "bash not available on PATH");
        lake = Files.createDirectories(tempDir.resolve("lake"));
        home = Files.createDirectories(tempDir.resolve("home"));
        bin = Files.createDirectories(tempDir.resolve("bin"));
        Files.writeString(lake.resolve("protolakew"), render("cred-lake", ""));

        String sha256 = Files.isExecutable(Path.of("/usr/bin/shasum"))
                ? "/usr/bin/shasum -a 256" : systemTool("sha256sum").toString();
        Path docker = executable("docker", """
                set -eu -o pipefail
                echo docker >> "$RECORDS/events"
                printf '%s\\0' "$@" >> "$RECORDS/argv"
                for name in CREDENTIAL_NAMES; do
                    if [ -n "${!name+x}" ]; then
                        hash=$(printf '%s' "${!name}" | SHA256)
                        echo "${hash%% *}" >> "$RECORDS/env"
                    else
                        echo unset >> "$RECORDS/env"
                    fi
                done
                """.replace("CREDENTIAL_NAMES", String.join(" ", CREDENTIALS)).replace("SHA256", sha256));

        // Execute the actual stand-in before starting the wrapper (e.g. @TempDir may be noexec).
        assumeTrue(Files.isExecutable(docker), "stand-in docker lacks execute permission in the test directory");
        ProcessBuilder probe = new ProcessBuilder(docker.toString());
        probe.environment().clear();
        probe.environment().put("RECORDS", tempDir.toString());
        Process process;
        try {
            process = probe.start();
        } catch (IOException e) {
            abort("Cannot execute the stand-in docker before starting protolakew: " + e.getMessage());
            return;
        }
        if (!process.waitFor(10, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new AssertionError("stand-in docker probe timed out");
        }
        assertThat(process.exitValue()).as("stand-in docker probe failed: %s",
                new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8)).isZero();
        assertThat(Files.readAllLines(tempDir.resolve("events"))).containsExactly("docker");

        for (String tool : List.of("dirname", "mkdir", "rmdir", "touch", "cut", "cksum", "shasum")) {
            // An empty shasum result exercises the wrapper's cksum fallback under --local-root.
            String action = tool.equals("shasum")
                    ? "while IFS= read -r line; do :; done" : "exec " + systemTool(tool) + " \"$@\"";
            executable(tool, """
                    set -eu
                    state=unset
                    if [ -n "${REGISTRY_TOKEN+set}" ]; then state=set; fi
                    echo "${0##*/} $state" >> "$RECORDS/events"
                    """ + action + "\n");
        }
    }

    private Path executable(String name, String body) throws IOException {
        Path script = Files.writeString(bin.resolve(name), "#!" + bash + "\n" + body);
        assertThat(script.toFile().setExecutable(true)).as("make test %s executable", script).isTrue();
        return script;
    }

    private static Path systemTool(String name) {
        for (String dir : List.of("/usr/bin", "/bin")) {
            Path path = Path.of(dir, name);
            if (Files.isExecutable(path)) {
                return path;
            }
        }
        throw new AssertionError("Missing system utility for the stand-in: " + name);
    }

    @Test
    void credentialsInTheEnvironment_goToDockerByNameOnly() throws Exception {
        Map<String, String> env = Map.of(
                "REGISTRY_TOKEN", "registry-token-of-this-test",
                "MAVEN_USER", "oauth2accesstoken",
                "MAVEN_PASSWORD", "maven-password-of-this-test",
                "NPM_REGISTRY_URL", "https://npm.registry.invalid/",
                "NPM_REGISTRY_TOKEN", "npm-token-of-this-test");

        DockerRun run = protolakew(env, "build");

        // MAVEN_USER and NPM_REGISTRY_URL are not credentials: they keep their values and places
        assertThat(passed(run.argv(), List.of("REGISTRY_TOKEN", "MAVEN_USER", "MAVEN_PASSWORD",
                "NPM_REGISTRY_URL", "NPM_REGISTRY_TOKEN"))).containsExactly(
                "REGISTRY_TOKEN",
                "MAVEN_USER=oauth2accesstoken",
                "MAVEN_PASSWORD",
                "NPM_REGISTRY_URL=https://npm.registry.invalid/",
                "NPM_REGISTRY_TOKEN");
        for (String name : CREDENTIALS) {
            assertThat(run.argv()).as("docker argv").noneMatch(a -> a.contains(env.get(name)));
            assertThat(run.output()).as("protolakew output").doesNotContain(env.get(name));
        }
        assertThat(run.forwardedDigests()).isEqualTo(digests(env));
    }

    @Test
    void registryTokenFlag_reachesDockerByNameOnly() throws Exception {
        String token = "flag-token-of-this-test";

        DockerRun run = protolakew(Map.of(),
                "--registry-token", token, "publish", "--bundle", "cohub/vdp");

        assertThat(passed(run.argv(), CREDENTIALS)).containsExactly("REGISTRY_TOKEN");
        assertThat(run.argv()).as("docker argv").noneMatch(a -> a.contains(token));
        assertThat(run.output()).as("protolakew output").doesNotContain(token);
        assertThat(run.argv()).endsWith(IMAGE, "publish", "--bundle", "cohub/vdp");
        assertThat(run.forwardedDigests()).isEqualTo(digests(Map.of("REGISTRY_TOKEN", token)));
        assertFlagChildren(run, "dirname", "mkdir", "touch");
    }

    @Test
    void registryTokenFlag_staysOutOfLocalRootChildren() throws Exception {
        Path root = tempDir.resolve("local-root");
        Files.createDirectories(root.resolve("protolake.db"));
        String token = "dummy-local-root-token";
        DockerRun run = protolakew(Map.of(), "--registry-token", token, "--local-root", root.toString(), "build");
        assertFlagChildren(run, "dirname", "mkdir", "rmdir", "touch", "shasum", "cut", "cksum");
        assertThat(run.argv()).noneMatch(a -> a.contains(token));
        assertThat(run.output()).doesNotContain(token);
        assertThat(run.forwardedDigests()).isEqualTo(digests(Map.of("REGISTRY_TOKEN", token)));
    }

    @Test
    void localRootWithoutShasum_takesTheCksumFallback() throws Exception {
        String root = tempDir.resolve("local-root").toString();
        List<String> fallback = protolakew(Map.of(), "--local-root", root, "build").argv();
        assertThat(fallback).anyMatch(
                a -> a.matches("protolake-base-cred-lake-\\d+:/home/protolake/\\.cache/bazel"));
        Files.delete(bin.resolve("shasum"));

        assertThat(protolakew(Map.of(), "--local-root", root, "build").argv()).isEqualTo(fallback);
    }

    private static void assertFlagChildren(DockerRun run, String... tools) {
        List<String> children = run.events().stream().filter(e -> !e.equals("docker")).toList();
        assertThat(children.stream().distinct().toList()).as("REGISTRY_TOKEN in wrapper children")
                .containsExactlyInAnyOrderElementsOf(Arrays.stream(tools).map(tool -> tool + " unset").toList());
    }

    @Test
    void environmentCredentials_stayOutOfBashTrace() throws Exception {
        Map<String, String> env = Map.of("REGISTRY_TOKEN", "dummy-registry-trace",
                "MAVEN_PASSWORD", "dummy-maven-trace", "NPM_REGISTRY_TOKEN", "dummy-npm-trace");
        DockerRun run = dockerRun(invoke(env, List.of("-x"), "build"));
        assertThat(run.output().lines().anyMatch(line -> line.startsWith("+ exec docker run ")))
                .as("expected a traced docker invocation").isTrue();
        for (String name : CREDENTIALS) {
            assertThat(run.output().contains(env.get(name))).as("bash -x disclosed %s", name).isFalse();
        }
    }

    @Test
    void equalsForm_isRefusedBeforeAnyChild() throws Exception {
        assertEqualsFormRefused("last argument", "--local-root", tempDir.resolve("root").toString(),
                "publish", EQUALS_FORM);

        Map<String, String> env = Map.of("REGISTRY_TOKEN", REFUSAL_MARKER);
        assertThat(protolakew(env, "publish").forwardedDigests()).isEqualTo(digests(env));
        assertThat(protolakew(Map.of(), "--registry-token", REFUSAL_MARKER, "publish").forwardedDigests())
                .isEqualTo(digests(env));
    }

    @Test
    void equalsForm_isRefusedAsFirstArgument() throws Exception {
        assertEqualsFormRefused("first argument", EQUALS_FORM, "publish");
    }

    @Test
    void equalsForm_isRefusedAfterDoubleDash() throws Exception {
        assertEqualsFormRefused("after --", "publish", "--", EQUALS_FORM, "--bundle", "cohub/vdp");
    }

    @Test
    void equalsForm_isRefusedWithEmptyValue() throws Exception {
        assertEqualsFormRefused("empty value", "publish", "--registry-token=", "--bundle", "cohub/vdp");
    }

    @Test
    void equalsForm_isRefusedAsRegistryTokenOperand() throws Exception {
        assertRefusedOperand("--registry-token");
    }

    @Test
    void equalsForm_isRefusedAsMavenRepoOperand() throws Exception {
        assertRefusedOperand("--maven-repo");
    }

    @Test
    void equalsForm_isRefusedAsLocalRootOperand() throws Exception {
        assertRefusedOperand("--local-root");
    }

    @Test
    void equalsForm_isRefusedAsPypiRepoOperand() throws Exception {
        assertRefusedOperand("--pypi-repo");
    }

    @Test
    void equalsForm_isRefusedAsNpmRegistryUrlOperand() throws Exception {
        assertRefusedOperand("--npm-registry-url");
    }

    @Test
    void equalsForm_isRefusedAsPullOperand() throws Exception {
        assertRefusedOperand("--pull");
    }

    @Test
    void equalsForm_isRefusedAsJsTargetOperand() throws Exception {
        assertRefusedOperand("--js-target");
    }

    private void assertRefusedOperand(String option) throws Exception {
        assertEqualsFormRefused(option + " operand", option, EQUALS_FORM, "publish");
    }

    private void assertEqualsFormRefused(String position, String... args) throws Exception {
        WrapperRun refused = invoke(Map.of(), List.of(), args);
        try {
            assertThat(refused.status()).as("exit status").isOne();
            assertThat(refused.events()).isEmpty();
            assertThat(refused.output())
                    .contains("--registry-token=VALUE", "--registry-token VALUE", "REGISTRY_TOKEN")
                    .doesNotContain(REFUSAL_MARKER);
        } catch (AssertionError failure) {
            throw new AssertionError("protolakew refusal (%s), output:%n%s%n%s"
                    .formatted(position, refused.output(), failure.getMessage()), failure);
        }
    }

    @Test
    void unsetOrEmptyCredentials_areNotPassed() throws Exception {
        DockerRun none = protolakew(Map.of(), "build");
        DockerRun empty = protolakew(
                Map.of("REGISTRY_TOKEN", "", "MAVEN_PASSWORD", "", "NPM_REGISTRY_TOKEN", ""), "build");

        assertThat(passed(none.argv(), CREDENTIALS)).isEmpty();
        assertThat(empty.argv()).isEqualTo(none.argv());
    }

    /**
     * For random non-empty values over random subsets of the credentials (REGISTRY_TOKEN from the
     * environment or from the flag, which wins over the environment), docker's argv is the argv
     * with none set plus {@code -e NAME} for each set one, so it does not depend on any value, and
     * the container gets exactly the set values. A credential not chosen is unset or empty.
     */
    @Test
    void anyValuesOverAnySubset_reachDockerByNameOnly() throws Exception {
        List<String> reference = protolakew(Map.of(), "build").argv();
        Random random = new Random(SEED);
        for (int i = 0; i < ITERATIONS; i++) {
            Map<String, String> env = new HashMap<>();
            List<String> args = new ArrayList<>();
            Map<String, String> expected = new LinkedHashMap<>();
            for (String name : CREDENTIALS) {
                if (random.nextBoolean()) {
                    String value = randomValue(random);
                    expected.put(name, value);
                    if (name.equals("REGISTRY_TOKEN") && random.nextBoolean()) {
                        args.addAll(List.of("--registry-token", value));
                        switch (random.nextInt(3)) {
                            case 0 -> { }
                            case 1 -> env.put(name, "");
                            default -> env.put(name, randomValue(random));
                        }
                    } else {
                        env.put(name, value);
                    }
                } else if (random.nextBoolean()) {
                    env.put(name, "");
                }
            }
            args.add("build");
            String context = String.format("iteration %d of seed %d: set %s, flag %b",
                    i, SEED, expected.keySet(), args.contains("--registry-token"));

            DockerRun run = protolakew(env, args.toArray(String[]::new));

            assertThat(passed(run.argv(), CREDENTIALS)).as(context)
                    .containsExactlyElementsOf(expected.keySet());
            assertThat(withoutCredentials(run.argv())).as(context).isEqualTo(reference);
            assertThat(run.forwardedDigests()).as(context).isEqualTo(digests(expected));
        }
    }

    private static Map<String, String> digests(Map<String, String> values) throws Exception {
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        Map<String, String> result = new HashMap<>();
        for (String name : CREDENTIALS) {
            if (values.containsKey(name)) {
                byte[] value = values.get(name).getBytes(StandardCharsets.UTF_8);
                result.put(name, HexFormat.of().formatHex(sha.digest(value)));
            }
        }
        return result;
    }

    private record WrapperRun(int status, String output, Path records, List<String> events) { }

    private record DockerRun(List<String> argv, Map<String, String> forwardedDigests, String output,
                             List<String> events) { }

    private DockerRun protolakew(Map<String, String> env, String... args) throws Exception {
        return dockerRun(invoke(env, List.of(), args));
    }

    private WrapperRun invoke(Map<String, String> env, List<String> bashOptions, String... args) throws Exception {
        Path records = Files.createTempDirectory(tempDir, "run-");
        Path events = Files.createFile(records.resolve("events"));
        List<String> command = new ArrayList<>(List.of(bash));
        command.addAll(bashOptions);
        command.add(lake.resolve("protolakew").toString());
        command.addAll(List.of(args));
        Path log = records.resolve("protolakew.log");
        ProcessBuilder builder = new ProcessBuilder(command)
                .directory(lake.toFile())
                .redirectErrorStream(true)
                .redirectOutput(log.toFile());
        builder.environment().clear();
        builder.environment().put("PATH", bin.toString());
        builder.environment().put("RECORDS", records.toString());
        builder.environment().put("TMPDIR", tempDir.toString());
        builder.environment().put("HOME", home.toString());
        builder.environment().putAll(env);
        Process process = builder.start();
        boolean finished = false;
        String cleanupDetail = "";
        try {
            process.getOutputStream().close();
            finished = process.waitFor(30, TimeUnit.SECONDS);
        } finally {
            if (!finished) {
                try {
                    process.descendants().forEach(ProcessHandle::destroyForcibly);
                } catch (RuntimeException e) {
                    cleanupDetail = " (descendant cleanup failed: " + e + ")";
                } finally {
                    process.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
                }
            }
        }
        String output = new String(Files.readAllBytes(log), StandardCharsets.UTF_8);
        assertThat(finished).as("protolakew under %s timed out%s%n%s", bash, cleanupDetail, output).isTrue();
        return new WrapperRun(process.exitValue(), output, records, Files.readAllLines(events));
    }

    private DockerRun dockerRun(WrapperRun run) throws IOException {
        assertThat(run.status()).as("protolakew exit status%n%s", run.output()).isZero();
        assertThat(run.events().stream().filter("docker"::equals).count()).as("docker calls").isEqualTo(1);
        List<String> argv = nulSeparated(run.records().resolve("argv"));
        assertThat(argv).as("docker argv").startsWith("run").contains(IMAGE);
        List<String> hashes = Files.readAllLines(run.records().resolve("env"));
        assertThat(hashes).as("docker credential records").hasSameSizeAs(CREDENTIALS);
        List<String> forwarded = passed(argv, CREDENTIALS);
        Map<String, String> digests = new HashMap<>();
        for (int i = 0; i < CREDENTIALS.size(); i++) {
            String name = CREDENTIALS.get(i);
            String hash = hashes.get(i);
            assertThat(hash).as("docker environment record for %s", name).matches("unset|[0-9a-f]{64}");
            if (forwarded.contains(name) && !hash.equals("unset")) {
                digests.put(name, hash);
            }
        }
        return new DockerRun(argv, digests, run.output(), run.events());
    }

    /** The element after each {@code -e} that passes one of {@code names}, in order. */
    private static List<String> passed(List<String> argv, List<String> names) {
        List<String> passed = new ArrayList<>();
        for (int i = 0; i + 1 < argv.size(); i++) {
            if (argv.get(i).equals("-e") && names.contains(nameOf(argv.get(i + 1)))) {
                passed.add(argv.get(++i));
            }
        }
        return passed;
    }

    /** {@code argv} without its {@code -e} pairs for the credentials. */
    private static List<String> withoutCredentials(List<String> argv) {
        List<String> rest = new ArrayList<>();
        for (int i = 0; i < argv.size(); i++) {
            if (argv.get(i).equals("-e") && i + 1 < argv.size()
                    && CREDENTIALS.contains(nameOf(argv.get(i + 1)))) {
                i++;
            } else {
                rest.add(argv.get(i));
            }
        }
        return rest;
    }

    private static String nameOf(String element) {
        int eq = element.indexOf('=');
        return eq < 0 ? element : element.substring(0, eq);
    }

    /**
     * 1 to 32 characters drawn from printable ASCII: space, {@code =}, quotes, {@code $} and
     * backslash included.
     */
    private static String randomValue(Random random) {
        char[] value = new char[1 + random.nextInt(32)];
        for (int i = 0; i < value.length; i++) {
            value[i] = (char) (' ' + random.nextInt('~' - ' ' + 1));
        }
        return new String(value);
    }

    private static List<String> nulSeparated(Path file) throws IOException {
        String content = Files.readString(file, StandardCharsets.UTF_8);
        if (content.isEmpty()) {
            return List.of();
        }
        assertThat(content).as("%s ends with NUL", file).endsWith("\0");
        return Arrays.asList(content.substring(0, content.length() - 1).split("\0", -1));
    }

    /** The template rendered as {@code WorkspaceInitializer.generateProtolakew} renders it. */
    private String render(String lakeId, String lakePrefix) throws IOException {
        try (InputStream in = getClass().getResourceAsStream("/protolakew.sh.tmpl")) {
            assertThat(in).as("protolakew.sh.tmpl on the classpath").isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8)
                    .replace("{lakeName}", lakeId)
                    .replace("{lakePrefix}", lakePrefix);
        }
    }

    /** bash's absolute path from the PATH, or null when no bash there answers --version. */
    private static String bashOnPath() {
        String path = System.getenv("PATH");
        if (path == null) {
            return null;
        }
        for (String dir : path.split(":")) {
            Path candidate = Path.of(dir.isEmpty() ? "." : dir, "bash").toAbsolutePath();
            if (!Files.isExecutable(candidate)) {
                continue;
            }
            try {
                ProcessBuilder probe = new ProcessBuilder(candidate.toString(), "--version")
                        .redirectErrorStream(true)
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD);
                probe.environment().clear();
                Process process = probe.start();
                if (process.waitFor(10, TimeUnit.SECONDS) && process.exitValue() == 0) {
                    return candidate.toString();
                }
                process.destroyForcibly();
            } catch (IOException e) {
                // not runnable: try the next PATH entry
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        return null;
    }
}
