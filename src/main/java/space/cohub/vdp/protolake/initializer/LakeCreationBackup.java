package space.cohub.vdp.protolake.initializer;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashSet;
import java.util.Set;

/** Keeps the original entries that init may overwrite in a pre-existing lake. */
final class LakeCreationBackup {
    private final Path lake;
    private final Path backup;
    private Path worktreeIndex;
    private boolean hadIndex;
    private final List<Path> replaced = new ArrayList<>();
    private final Set<Path> absent = new LinkedHashSet<>();

    private LakeCreationBackup(Path lake, Path backup) {
        this.lake = lake;
        this.backup = backup;
    }

    static LakeCreationBackup prepare(Path lake, List<String> outputs) throws IOException {
        Path backup = Files.createTempDirectory(lake.getParent(), ".protolake-init-backup-");
        LakeCreationBackup saved = new LakeCreationBackup(lake, backup);
        try {
            Files.createDirectory(backup.resolve("originals"));
            Path work = Files.createDirectory(backup.resolve("work"));
            for (String name : List.of("bundles", "common")) {
                saved.checkDirectory(lake.resolve(name));
            }
            for (String name : outputs) {
                Path entry = lake.resolve(name);
                Path parent = lake;
                boolean parentMissing = false;
                for (Path part : lake.relativize(entry.getParent())) {
                    parent = parent.resolve(part);
                    if (!saved.checkDirectory(parent)) {
                        parentMissing = true;
                        break;
                    }
                }
                if (parentMissing) {
                    continue;
                }
                if (Files.notExists(entry, LinkOption.NOFOLLOW_LINKS)) {
                    saved.absent.add(entry);
                    continue;
                }
                // Git may follow a linked worktree's .git file outside the lake.
                if (name.equals(".git") && !Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("Cannot protect Git metadata referenced by " + entry
                            + ". Initialize in an ordinary standalone repository or a new directory.");
                }
                Path relative = lake.relativize(entry);
                Path copy = work.resolve(relative);
                Files.createDirectories(copy.getParent());
                copyTree(entry, copy);
                Path original = backup.resolve("originals").resolve(relative);
                Files.createDirectories(original.getParent());
                Files.move(entry, original);
                saved.replaced.add(entry);
                Files.move(copy, entry);
            }
            return saved;
        } catch (IOException | RuntimeException failure) {
            try {
                saved.restore();
            } catch (RecoveryRequired recovery) {
                failure.addSuppressed(recovery);
                throw new RecoveryRequired(failure.getMessage() + "\n" + recovery.getMessage(), failure);
            } catch (IOException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    private boolean checkDirectory(Path dir) throws IOException {
        if (Files.notExists(dir, LinkOption.NOFOLLOW_LINKS)) {
            absent.add(dir);
            return false;
        }
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Lake creation needs a directory at " + dir
                    + ". Move the existing entry aside or select a separate lake directory.");
        }
        return true;
    }

    private static void copyTree(Path source, Path dest) throws IOException {
        try (var paths = Files.walk(source)) {
            for (var it = paths.iterator(); it.hasNext();) {
                Path path = it.next();
                if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)
                        && !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("Cannot safely write a copy of " + path
                            + ". Move that link or special entry aside before retrying lake creation.");
                }
                Files.copy(path, dest.resolve(source.relativize(path)), StandardCopyOption.COPY_ATTRIBUTES,
                        LinkOption.NOFOLLOW_LINKS);
            }
        } catch (java.io.UncheckedIOException e) {
            throw e.getCause();
        }
    }

    // Each checkout has its own index even when it hosts the common Git directory. Ordinary
    // Git add/commit takes its own locks. Save the index only when staging is about to start.
    void preserveIndex(Path index) throws IOException {
        if (!Files.notExists(index, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isRegularFile(index, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Expected a regular Git index at " + index);
            }
            Files.copy(index, backup.resolve("git-index"), StandardCopyOption.COPY_ATTRIBUTES);
            hadIndex = true;
        }
        worktreeIndex = index;
    }

    private void restoreIndex() throws IOException {
        Path original = backup.resolve("git-index");
        if (hadIndex && Files.isRegularFile(worktreeIndex, LinkOption.NOFOLLOW_LINKS)
                && Files.mismatch(original, worktreeIndex) == -1) {
            return;
        }
        if (!hadIndex && Files.notExists(worktreeIndex, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        Path lock = worktreeIndex.resolveSibling("index.lock");
        if (hadIndex) {
            Files.copy(original, lock, StandardCopyOption.COPY_ATTRIBUTES);
        } else {
            Files.createFile(lock);
        }
        try {
            if (hadIndex) {
                Files.move(lock, worktreeIndex, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                return;
            }
            Files.deleteIfExists(worktreeIndex);
        } catch (IOException failure) {
            try {
                Files.deleteIfExists(lock);
            } catch (IOException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
        Files.delete(lock);
    }

    void restore() throws IOException {
        IOException failure = null;
        for (Path entry : replaced) {
            try {
                if (!Files.notExists(entry, LinkOption.NOFOLLOW_LINKS)) {
                    Files.move(entry, Files.createTempDirectory(backup, "failed-").resolve(entry.getFileName()));
                }
                Files.move(backup.resolve("originals").resolve(lake.relativize(entry)), entry);
            } catch (IOException e) {
                failure = accumulate(failure, e);
            }
        }
        for (Path entry : absent) {
            try {
                removeTree(entry);
            } catch (IOException e) {
                failure = accumulate(failure, e);
            }
        }
        if (worktreeIndex != null) {
            try {
                restoreIndex();
            } catch (IOException e) {
                failure = accumulate(failure, e);
            }
        }
        if (failure != null) {
            String indexRecovery = worktreeIndex == null ? "" : hadIndex
                    ? " The saved worktree index is " + backup.resolve("git-index") + " for " + worktreeIndex + "."
                    : " The worktree originally had no index at " + worktreeIndex + ".";
            throw new RecoveryRequired("Could not finish restoring " + lake + ": " + failure
                    + ". Keep both the lake and its backup. Correct the filesystem error and recover any remaining"
                    + " original entries from " + backup.resolve("originals") + " to their matching paths in " + lake
                    + "." + indexRecovery + " After recovery remove this attempt's " + lake.resolve("lake.yaml") + " before retrying.", failure);
        }
        discard();
    }

    void discard() throws IOException {
        removeTree(backup);
    }

    /** The failed operation left original entries in the private backup for manual recovery. */
    static final class RecoveryRequired extends IOException {
        RecoveryRequired(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private static IOException accumulate(IOException first, IOException next) {
        if (first == null) {
            return next;
        }
        first.addSuppressed(next);
        return first;
    }

    private static void removeTree(Path root) throws IOException {
        if (Files.notExists(root, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try (var paths = Files.walk(root)) {
            for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        } catch (java.io.UncheckedIOException e) {
            throw e.getCause();
        }
    }
}
