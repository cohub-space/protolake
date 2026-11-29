package space.cohub.vdp.protolake.initializer;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Runs the protolakew template, rendered as {@link WorkspaceInitializer} renders it, against a
 * stand-in {@code docker} first on the PATH, and pins how the registry credentials reach the
 * container: each one that is set and non-empty goes as {@code -e NAME} alone, docker reading the
 * value from protolakew's environment, so no value is on docker's command line. A
 * {@code --registry-token} value starts as a shell variable, so protolakew exports it. A
 * credential that is unset or empty is not passed.
 *
 * <p>protolakew runs under bash with an environment built from nothing (PATH, a HOME in the temp
 * folder, and what each case sets), so only the test's own values can reach it. Skipped when
 * bash is not on the PATH.
 */
class ProtolakewCredentialsTest {

    /** The credentials, in the order protolakew passes them. */
    private static final List<String> CREDENTIALS =
            List.of("REGISTRY_TOKEN", "MAVEN_PASSWORD", "NPM_REGISTRY_TOKEN");
    private static final String IMAGE = "ghcr.io/cohub-space/protolake:latest";
    /** Fixed, so a failure reproduces; each message names its iteration. */
    private static final long SEED = 1129L;
    private static final int ITERATIONS = 50;

    @TempDir
    Path tempDir;

    private String bash;
    private Path lake;
    private Path home;
    private Path bin;
    private Path records;

    @BeforeEach
    void setUp() throws IOException {
        bash = bashOnPath();
        assumeTrue(bash != null, "bash not available on PATH");
        lake = Files.createDirectories(tempDir.resolve("lake"));
        home = Files.createDirectories(tempDir.resolve("home"));
        bin = Files.createDirectories(tempDir.resolve("bin"));
        records = Files.createDirectories(tempDir.resolve("records"));
        Files.writeString(lake.resolve("protolakew"), render("cred-lake", ""));
        // The stand-in starts no container. It records its argv and the credentials in its
        // environment NUL-separated, since a value may hold any printable character.
        Path docker = Files.writeString(bin.resolve("docker"), String.join("\n",
                "#!" + bash,
                "printf '%s\\0' \"$@\" > '" + records.resolve("argv") + "'",
                ": > '" + records.resolve("env") + "'",
                "for name in " + String.join(" ", CREDENTIALS) + "; do",
                "  if [ -n \"${!name+x}\" ]; then",
                "    printf '%s\\0%s\\0' \"$name\" \"${!name}\" >> '" + records.resolve("env") + "'",
                "  fi",
                "done",
                "exit 0",
                ""));
        assertThat(docker.toFile().setExecutable(true)).isTrue();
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
        assertThat(run.container()).isEqualTo(Map.of(
                "REGISTRY_TOKEN", env.get("REGISTRY_TOKEN"),
                "MAVEN_PASSWORD", env.get("MAVEN_PASSWORD"),
                "NPM_REGISTRY_TOKEN", env.get("NPM_REGISTRY_TOKEN")));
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
        assertThat(run.container()).isEqualTo(Map.of("REGISTRY_TOKEN", token));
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
            assertThat(run.container()).as(context).isEqualTo(expected);
        }
    }

    /**
     * What the stand-in docker recorded, its argv and the credentials set in its environment, and
     * what protolakew printed.
     */
    private record DockerRun(List<String> argv, Map<String, String> env, String output) {

        /**
         * The credentials docker would hand the container: {@code -e NAME=value} as given, and
         * {@code -e NAME} with docker's own value, when its environment has the name.
         */
        Map<String, String> container() {
            Map<String, String> container = new HashMap<>();
            for (String element : passed(argv, CREDENTIALS)) {
                int eq = element.indexOf('=');
                if (eq >= 0) {
                    container.put(element.substring(0, eq), element.substring(eq + 1));
                } else if (env.containsKey(element)) {
                    container.put(element, env.get(element));
                }
            }
            return container;
        }
    }

    private DockerRun protolakew(Map<String, String> env, String... args) throws Exception {
        Path argvFile = records.resolve("argv");
        Path envFile = records.resolve("env");
        Files.deleteIfExists(argvFile);
        Files.deleteIfExists(envFile);
        List<String> command = new ArrayList<>(List.of(bash, lake.resolve("protolakew").toString()));
        command.addAll(List.of(args));
        Path log = tempDir.resolve("protolakew.log");
        ProcessBuilder builder = new ProcessBuilder(command)
                .directory(lake.toFile())
                .redirectErrorStream(true)
                .redirectOutput(log.toFile());
        builder.environment().clear();
        builder.environment().put("PATH", bin + ":/usr/bin:/bin");
        builder.environment().put("HOME", home.toString());
        builder.environment().putAll(env);
        Process process = builder.start();
        boolean finished = false;
        try {
            process.getOutputStream().close();
            finished = process.waitFor(30, TimeUnit.SECONDS);
        } finally {
            if (!finished) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
            }
        }
        String output = Files.readString(log);
        assertThat(finished).as("protolakew under %s timed out; output:\n%s", bash, output).isTrue();
        assertThat(process.exitValue()).as("protolakew under %s; output:\n%s", bash, output).isZero();
        assertThat(argvFile).as("the stand-in docker ran; output:\n%s", output).exists();

        List<String> argv = nulSeparated(argvFile);
        assertThat(argv).as("docker argv").startsWith("run").contains(IMAGE);
        Map<String, String> received = new HashMap<>();
        List<String> pairs = nulSeparated(envFile);
        for (int i = 0; i + 1 < pairs.size(); i += 2) {
            received.put(pairs.get(i), pairs.get(i + 1));
        }
        return new DockerRun(argv, received, output);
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
                Process process = new ProcessBuilder(candidate.toString(), "--version")
                        .redirectErrorStream(true)
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                        .start();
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
