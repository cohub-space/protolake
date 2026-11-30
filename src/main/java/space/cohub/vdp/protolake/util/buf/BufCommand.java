package space.cohub.vdp.protolake.util.buf;

import jakarta.enterprise.context.ApplicationScoped;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;
import space.cohub.vdp.protolake.util.git.SafeDirectory;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Wrapper for executing buf commands.
 * 
 * Provides a type-safe interface for buf operations with proper error handling
 * and timeout management. Buf is used for proto validation, linting, and breaking
 * change detection.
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

    /**
     * Runs buf build to check if protos compile successfully.
     * 
     * @param directory the directory containing protos to build
     * @return list of lines from stderr if build fails, empty if successful
     */
    public List<String> build(Path directory) throws IOException {
        LOG.debugf("Running buf build in: %s", directory);
        
        List<String> errors = new ArrayList<>();

        ProcessBuilder pb = new ProcessBuilder(bufCommand, "build");
        pb.directory(directory.toFile());
        
        Process process = pb.start();
        
        try {
            // Capture error output
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getErrorStream()))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    errors.add(line);
                }
            }
            
            boolean finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                throw new IOException("Buf build timed out after " + timeoutSeconds + " seconds");
            }
            
            int exitCode = process.exitValue();
            if (exitCode != 0) {
                LOG.debugf("Buf build failed with exit code: %d", exitCode);
            }
            
            return errors;
            
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            throw new IOException("Buf build interrupted", e);
        }
    }

    /**
     * Runs buf lint and returns lint violations.
     * 
     * @param directory the directory containing protos to lint
     * @return list of lint violation lines from stdout
     */
    public List<String> lint(Path directory) throws IOException {
        return lint(directory, List.of());
    }

    /**
     * Runs buf lint, leaving some files out of the targets; they stay
     * available as imports.
     *
     * @param excludePaths module-relative paths for {@code --exclude-path}
     */
    public List<String> lint(Path directory, List<String> excludePaths) throws IOException {
        LOG.debugf("Running buf lint in: %s", directory);
        return runWithOutput(directory, withExcludes(List.of("lint"), excludePaths));
    }

    /**
     * Runs buf breaking to detect breaking changes.
     * 
     * @param directory the directory containing protos to check
     * @param against the reference to compare against (e.g., ".git#ref=<sha>" — a ref= input; branch= takes a branch name)
     * @return list of breaking change descriptions from stdout
     */
    public List<String> breaking(Path directory, String against) throws IOException {
        LOG.debugf("Running buf breaking in: %s against %s", directory, against);
        // buf v2: 100 = findings, 0 = none, 1 = the command itself failed
        // (an unresolvable --against input, a clone error). A failed
        // baseline must never read as "no breaking changes".
        // A .git input makes buf clone the lake's own repository, which
        // another user may own (a bind-mounted lake).
        BufResult result;
        try (SafeDirectory.CloneTrust trust = SafeDirectory.trustForLocalClone(directory, inheritedEnvironment)) {
            result = run(directory, trust.environment(), "breaking", "--against", against);
        }
        if (result.exitCode() == 1 && result.stdout().isEmpty()) {
            throw new IOException("buf breaking could not compare against " + against + ": "
                + String.join("\n", result.stderr()));
        }
        return result.stdout();
    }

    /** One buf invocation's exit code, stdout lines and stderr lines. */
    record BufResult(int exitCode, List<String> stdout, List<String> stderr) {}

    /**
     * Runs buf format to check formatting.
     * 
     * @param directory the directory containing protos to format check
     * @param diff if true, shows diff output; if false, fixes formatting
     * @return list of format diff lines if diff=true, empty if fix mode
     */
    public List<String> format(Path directory, boolean diff) throws IOException {
        LOG.debugf("Running buf format in: %s (diff=%s)", directory, diff);
        
        if (diff) {
            return runWithOutput(directory, "format", "--diff");
        } else {
            runWithOutput(directory, "format");
            return new ArrayList<>();
        }
    }

    /**
     * Runs buf dep update, which resolves each buf.yaml dep, at its
     * {@code :<ref>} or else its newest commit, from its registry (buf.build
     * for protolake's defaults) and rewrites buf.lock. Any exit code other
     * than 0 is a failure, 1 and 100 included: run lets those through
     * as lint and breaking findings, and the update has no findings.
     *
     * @param directory the directory containing buf.yaml with deps
     * @throws IOException when buf cannot run or exits non-zero, with buf's stderr
     *         (on exit 1 or 100 with nothing on stderr, its stdout)
     */
    public void depUpdate(Path directory) throws IOException {
        LOG.debugf("Running buf dep update in: %s", directory);
        BufResult result;
        try {
            result = run(directory, Map.of(), "dep", "update");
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
        List<String> output = runWithOutput(Path.of("."), "--version");
        return output.isEmpty() ? "unknown" : output.get(0);
    }

    /**
     * Runs a buf command and returns the output lines.
     * 
     * @param directory working directory
     * @param args command arguments
     * @return list of output lines from stdout
     */
    private List<String> runWithOutput(Path directory, String... args) throws IOException {
        return run(directory, Map.of(), args).stdout();
    }

    private List<String> runWithOutput(Path directory, List<String> args) throws IOException {
        return runWithOutput(directory, args.toArray(new String[0]));
    }

    private static List<String> withExcludes(List<String> args, List<String> excludePaths) {
        List<String> all = new ArrayList<>(args);
        for (String path : excludePaths) {
            all.add("--exclude-path");
            all.add(path);
        }
        return all;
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
        
        try {
            List<String> output = new ArrayList<>();
            List<String> errors = new ArrayList<>();
            
            // Read standard output
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream()))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    output.add(line);
                }
            }
            
            // Read error output
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getErrorStream()))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    errors.add(line);
                }
            }
            
            boolean finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                throw new IOException("Buf command timed out after " + timeoutSeconds + " seconds");
            }
            
            int exitCode = process.exitValue();
            if (exitCode != 0 && exitCode != 1 && exitCode != 100) {
                // Exit code 0: success
                // Exit code 1: found issues (buf v1)
                // Exit code 100: found issues (buf v2 lint/breaking)
                // Other exit codes indicate actual command failure
                String errorMsg = String.join("\n", errors);
                throw new IOException("Buf command failed with exit code " + exitCode +
                    ": " + errorMsg);
            }
            
            return new BufResult(exitCode, output, errors);
            
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            throw new IOException("Buf command interrupted", e);
        }
    }
}