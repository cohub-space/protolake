package space.cohub.vdp.protolake.util.buf;

import jakarta.enterprise.context.ApplicationScoped;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;
import space.cohub.vdp.protolake.util.git.SafeDirectory;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Wrapper for executing buf commands.
 * 
 * Validation commands return the exit code and both output streams so the
 * validation runner can distinguish findings from command failures.
 */
@ApplicationScoped
public class BufCommand {
    private static final Logger LOG = Logger.getLogger(BufCommand.class);

    @ConfigProperty(name = "protolake.buf.command", defaultValue = "buf")
    String bufCommand;

    @ConfigProperty(name = "protolake.buf.timeout-seconds", defaultValue = "60")
    int timeoutSeconds;

    // The environment buf inherits, read for the git config buf's git loads. Tests put
    // another here, since a JVM cannot change its own environment.
    Map<String, String> inheritedEnvironment = System.getenv();

    /** One completed buf invocation, with each output stream in its original order. */
    public record BufResult(int exitCode, List<String> stdout, List<String> stderr) {}

    /** Runs buf build. Compilation diagnostics are on stderr. */
    public BufResult build(Path directory) throws IOException {
        LOG.debugf("Running buf build in: %s", directory);
        return run(directory, Map.of(), "build");
    }

    /** Runs buf lint on all targets in the module. */
    public BufResult lint(Path directory) throws IOException {
        return lint(directory, List.of());
    }

    /** Runs buf lint with the given module-relative paths excluded as targets but available as imports. */
    public BufResult lint(Path directory, List<String> excludePaths) throws IOException {
        LOG.debugf("Running buf lint in: %s", directory);
        List<String> args = new ArrayList<>(List.of("lint"));
        for (String path : excludePaths) {
            args.add("--exclude-path");
            args.add(path);
        }
        return run(directory, Map.of(), args.toArray(String[]::new));
    }

    /** Runs buf breaking against a directory or a git input such as {@code .git#ref=HEAD~1}. */
    public BufResult breaking(Path directory, String against) throws IOException {
        LOG.debugf("Running buf breaking in: %s against %s", directory, against);
        // A .git input makes buf clone the lake's own repository, which
        // another user may own (a bind-mounted lake).
        try (SafeDirectory.CloneTrust trust = SafeDirectory.trustForLocalClone(directory, inheritedEnvironment)) {
            return run(directory, trust.environment(), "breaking", "--against", against);
        }
    }

    /** Runs buf format, requesting a diff when checking formatting. */
    public BufResult format(Path directory, boolean diff) throws IOException {
        LOG.debugf("Running buf format in: %s (diff=%s)", directory, diff);
        return diff ? run(directory, Map.of(), "format", "--diff") : run(directory, Map.of(), "format");
    }

    /**
     * Runs buf dep update, which resolves each buf.yaml dep, at its
     * {@code :<ref>} or else its newest commit, from its registry (buf.build
     * for protolake's defaults) and rewrites buf.lock. Only exit 0 indicates a successful update.
     *
     * @param directory the directory containing buf.yaml with deps
     * @throws IOException when buf cannot run or exits non-zero, with buf's stderr
     *         (on exit 1 or 100 with nothing on stderr, its stdout)
     */
    public void depUpdate(Path directory) throws IOException {
        LOG.debugf("Running buf dep update in: %s", directory);
        BufResult result;
        try {
            result = runUtility(directory, "dep", "update");
        } catch (IOException e) {
            throw new IOException("buf dep update failed: " + e.getMessage(), e);
        }
        if (result.exitCode() != 0) {
            List<String> output = result.stderr().isEmpty() ? result.stdout() : result.stderr();
            throw new IOException("buf dep update failed with exit code " + result.exitCode()
                + (output.isEmpty() ? " and printed nothing" : ": " + String.join("\n", output)));
        }
    }

    /**
     * Gets the buf version.
     * 
     * @return version string
     */
    public String getVersion() throws IOException {
        List<String> output = runUtility(Path.of("."), "--version").stdout();
        return output.isEmpty() ? "unknown" : output.get(0);
    }

    private BufResult runUtility(Path directory, String... args) throws IOException {
        BufResult result = run(directory, Map.of(), args);
        if (result.exitCode() != 0 && result.exitCode() != 1 && result.exitCode() != 100) {
            throw new IOException("Buf command failed with exit code " + result.exitCode()
                    + ": " + String.join("\n", result.stderr()));
        }
        return result;
    }

    private BufResult run(Path directory, Map<String, String> environment, String... args) throws IOException {
        List<String> command = new ArrayList<>();
        command.add(bufCommand);
        for (String arg : args) {
            command.add(arg);
        }
        
        LOG.debugf("Executing: %s in %s", String.join(" ", command), directory);
        
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.directory(directory.toFile());
        pb.environment().putAll(environment);
        
        Process process = pb.start();
        // Either stream can fill its pipe before buf exits, even when the other stream is empty.
        try (var readers = Executors.newVirtualThreadPerTaskExecutor()) {
            var stdout = readers.submit(() -> readLines(process.getInputStream()));
            var stderr = readers.submit(() -> readLines(process.getErrorStream()));
            try {
                if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                    throw new IOException("Buf command timed out after " + timeoutSeconds + " seconds");
                }
                return new BufResult(process.exitValue(), stdout.get(), stderr.get());
            } finally {
                process.destroyForcibly();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Buf command interrupted", e);
        } catch (ExecutionException e) {
            throw new IOException("Could not read buf output: " + e.getCause(), e.getCause());
        }
    }

    private static List<String> readLines(InputStream stream) throws IOException {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream))) {
            List<String> lines = new ArrayList<>();
            String line;
            while ((line = reader.readLine()) != null) {
                lines.add(line);
            }
            return lines;
        }
    }
}
