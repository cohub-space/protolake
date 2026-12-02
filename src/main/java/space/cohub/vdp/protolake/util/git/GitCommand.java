package space.cohub.vdp.protolake.util.git;

import jakarta.enterprise.context.ApplicationScoped;
import org.jboss.logging.Logger;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * Wrapper for executing git commands.
 * 
 * Provides a type-safe interface for common git operations used by ProtoLake.
 * Each command trusts the repository it runs in, which another user may own
 * (see {@link SafeDirectory}).
 */
@ApplicationScoped
public class GitCommand {
    private static final Logger LOG = Logger.getLogger(GitCommand.class);
    private static final int COMMAND_TIMEOUT_SECONDS = 30;

    // Added to every git process's environment. Tests put git's
    // GIT_TEST_ASSUME_DIFFERENT_OWNER here, which makes git treat each
    // repository as another user's on any host, without root.
    Map<String, String> environment = Map.of();

    /**
     * Initializes a new git repository.
     */
    public void init(Path directory) throws IOException {
        executeGit(directory, "init");
        LOG.debugf("Initialized git repository at: %s", directory);
    }

    /**
     * Sets a git configuration value.
     */
    public void config(Path directory, String key, String value) throws IOException {
        executeGit(directory, "config", key, value);
        LOG.debugf("Set git config %s=%s", key, value);
    }

    /**
     * Adds all files to the git index.
     */
    public void addAll(Path directory) throws IOException {
        executeGit(directory, "add", "-A");
        LOG.debugf("Added all files to git index");
    }

    /**
     * Adds specific file or directory to the git index.
     */
    public void add(Path directory, String path) throws IOException {
        executeGit(directory, "add", path);
        LOG.debugf("Added %s to git index", path);
    }

    /**
     * Commits changes with the given message.
     */
    public void commit(Path directory, String message) throws IOException {
        executeGit(directory, "commit", "-m", message);
        LOG.debugf("Committed with message: %s", message);
    }

    /**
     * Returns this checkout's index when its Git metadata is shared with other worktrees.
     * An unrecognized gitfile cannot be backed up locally and fails before initialization.
     */
    public Optional<Path> sharedWorktreeIndex(Path lake) throws IOException {
        Path dotGit = lake.resolve(".git");
        boolean gitfile = Files.isRegularFile(dotGit, LinkOption.NOFOLLOW_LINKS);
        // Git keeps registered siblings here, including locked or temporarily unavailable checkouts.
        boolean sharedPrimary = Files.isDirectory(dotGit, LinkOption.NOFOLLOW_LINKS)
                && !Files.notExists(dotGit.resolve("worktrees"), LinkOption.NOFOLLOW_LINKS);
        if (!gitfile && !sharedPrimary) {
            return Optional.empty();
        }
        Path admin = gitPath(lake, "--git-dir").toRealPath();
        Path common = gitPath(lake, "--git-common-dir").toRealPath();
        if (Files.isSameFile(lake, gitPath(lake, "--show-toplevel"))) {
            if (sharedPrimary && admin.equals(common) && Files.isSameFile(common, dotGit)) {
                return Optional.of(admin.resolve("index"));
            }
            Path pointer = admin.resolve("gitdir");
            if (gitfile && common.resolve("worktrees").equals(admin.getParent()) && Files.isRegularFile(pointer)) {
                Path registeredGitfile = admin.resolve(Files.readString(pointer).stripTrailing());
                if (Files.isSameFile(registeredGitfile, dotGit)) {
                    return Optional.of(admin.resolve("index"));
                }
            }
        }
        throw new IOException("Cannot protect Git metadata referenced by " + dotGit
                + ". Initialize in a registered linked worktree, standalone repository or new directory.");
    }

    private Path gitPath(Path lake, String option) throws IOException {
        String path = executeGitWithOutput(lake, "rev-parse", "--path-format=absolute", option);
        return Path.of(path.substring(0, path.length() - 1));
    }

    /** Stage the lake in its own worktree index and use the supplied identity only for this commit. */
    public void commitWorktreeLake(Path lake, Path index, String name, String email, String message) throws IOException {
        Map<String, String> worktree = Map.of("GIT_INDEX_FILE", index.toString());
        // A split index's backing files must remain available to the saved index on rollback.
        executeGit(lake, worktree, "-c", "splitIndex.sharedIndexExpire=never", "add", "-A");
        var before = revParse(lake, "HEAD");
        try {
            executeGit(lake, worktree, "-c", "user.name=" + name, "-c", "user.email=" + email,
                    "-c", "splitIndex.sharedIndexExpire=never", "-c", "maintenance.auto=false", "commit", "-m", message);
        } catch (IOException failure) {
            // A post-commit hook can outlive the command timeout after Git has published the commit.
            // The target checkout is reserved for init, so a new HEAD here belongs to this call.
            boolean interrupted = Thread.interrupted();
            try {
                var after = revParse(lake, "HEAD");
                if (after.isPresent() && !after.equals(before)) {
                    LOG.warnf(failure, "Git published initialization commit %s before reporting failure", after.get());
                    return;
                }
            } finally {
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
            throw failure;
        }
    }

    /**
     * Gets the current branch name.
     */
    public String getCurrentBranch(Path directory) throws IOException {
        String result = executeGitWithOutput(directory, "rev-parse", "--abbrev-ref", "HEAD");
        String branch = result.trim();
        LOG.debugf("Current branch: %s", branch);
        return branch;
    }

    /**
     * Creates and checks out a new branch.
     */
    public void createBranch(Path directory, String branchName) throws IOException {
        executeGit(directory, "checkout", "-b", branchName);
        LOG.debugf("Created and checked out branch: %s", branchName);
    }

    /**
     * Checks out an existing branch.
     */
    public void checkout(Path directory, String branchName) throws IOException {
        executeGit(directory, "checkout", branchName);
        LOG.debugf("Checked out branch: %s", branchName);
    }

    /**
     * Gets the list of modified files.
     */
    public List<String> getModifiedFiles(Path directory) throws IOException {
        String result = executeGitWithOutput(directory, "diff", "--name-only", "HEAD");
        List<String> files = new ArrayList<>();
        if (!result.isEmpty()) {
            for (String line : result.split("\n")) {
                if (!line.trim().isEmpty()) {
                    files.add(line.trim());
                }
            }
        }
        return files;
    }

    /**
     * Checks if the working directory is clean (no uncommitted changes).
     */
    public boolean isClean(Path directory) throws IOException {
        String result = executeGitWithOutput(directory, "status", "--porcelain");
        return result.trim().isEmpty();
    }

    /**
     * The merge base of HEAD and {@code ref} (a branch name or sha) — the
     * point a branch's changes are measured from. Empty when the ref does
     * not exist in this checkout (no such remote, a shallow clone without
     * it), so callers can fall back rather than fail.
     */
    public java.util.Optional<String> mergeBase(Path directory, String ref) {
        try {
            String result = executeGitWithOutput(directory, "merge-base", "HEAD", ref);
            String sha = result.trim();
            return sha.isEmpty() ? java.util.Optional.empty() : java.util.Optional.of(sha);
        } catch (IOException e) {
            return java.util.Optional.empty();
        }
    }

    /**
     * The sha a revision expression names ({@code HEAD~1}, a branch), or
     * empty when the checkout cannot resolve it — a shallow clone has no
     * parent commit, a fresh init has no history.
     */
    public java.util.Optional<String> revParse(Path directory, String revision) {
        try {
            String sha = executeGitWithOutput(directory, "rev-parse", "--verify", "--quiet", revision + "^{commit}").trim();
            return sha.isEmpty() ? java.util.Optional.empty() : java.util.Optional.of(sha);
        } catch (IOException e) {
            return java.util.Optional.empty();
        }
    }

    /**
     * Writes the tree of a commit as a tar file, the way {@code git archive}
     * does: paths relative to the directory, no working-tree changes.
     */
    public void archive(Path directory, String commit, Path tarFile) throws IOException {
        executeGit(directory, "archive", "--format=tar", "-o", tarFile.toString(), commit);
    }

    /**
     * Gets the current commit hash.
     */
    public String getCurrentCommit(Path directory) throws IOException {
        String result = executeGitWithOutput(directory, "rev-parse", "HEAD");
        return result.trim();
    }

    /**
     * A git process running {@code args} in {@code directory} that trusts that
     * repository. Every caller passes the lake root, so the trust covers exactly
     * the lake. Error messages keep showing {@code git <args>}: the trust
     * arguments are the same on every call.
     */
    private ProcessBuilder gitProcess(Path directory, String... args) {
        List<String> command = new ArrayList<>();
        command.add("git");
        command.addAll(SafeDirectory.configArgs(directory));
        command.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.directory(directory.toFile());
        pb.environment().putAll(environment);
        return pb;
    }

    /**
     * Executes a git command without capturing output.
     */
    private void executeGit(Path directory, String... args) throws IOException {
        executeGit(directory, Map.of(), args);
    }

    private void executeGit(Path directory, Map<String, String> overrides, String... args) throws IOException {
        String command = "git " + String.join(" ", args);

        ProcessBuilder pb = gitProcess(directory, args);
        pb.environment().putAll(overrides);
        pb.redirectErrorStream(true);

        Process process = pb.start();
        try {
            boolean finished = process.waitFor(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly().onExit().join();
                throw new IOException("Git command timed out: " + command);
            }

            int exitCode = process.exitValue();
            if (exitCode != 0) {
                // Read error output
                StringBuilder error = new StringBuilder();
                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(process.getInputStream()))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        error.append(line).append("\n");
                    }
                }
                throw new IOException("Git command failed with exit code " + exitCode + 
                    ": " + command + "\n" + error);
            }
        } catch (InterruptedException e) {
            process.destroyForcibly().onExit().join();
            Thread.currentThread().interrupt();
            throw new IOException("Git command interrupted", e);
        }
    }

    /**
     * Executes a git command and returns the output.
     */
    private String executeGitWithOutput(Path directory, String... args) throws IOException {
        String command = "git " + String.join(" ", args);

        ProcessBuilder pb = gitProcess(directory, args);

        Process process = pb.start();
        try {
            boolean finished = process.waitFor(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                throw new IOException("Git command timed out: " + command);
            }

            int exitCode = process.exitValue();
            
            // Read output
            StringBuilder output = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream()))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    output.append(line).append("\n");
                }
            }

            if (exitCode != 0) {
                // Read error output
                StringBuilder error = new StringBuilder();
                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(process.getErrorStream()))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        error.append(line).append("\n");
                    }
                }
                throw new IOException("Git command failed with exit code " + exitCode + 
                    ": " + command + "\n" + error);
            }

            return output.toString();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Git command interrupted", e);
        }
    }
}