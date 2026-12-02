package space.cohub.vdp.protolake.cli;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.Dependent;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import picocli.CommandLine;
import protolake.v1.Lake;
import space.cohub.vdp.protolake.initializer.WorkspaceInitializer;
import space.cohub.vdp.protolake.pipeline.BufLock;
import space.cohub.vdp.protolake.util.LakeUtil;
import space.cohub.vdp.protolake.util.bazel.BazelCommand;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Writes or refreshes the lake's two locks, in this order: renders the
 * workspace; rewrites {@code buf.lock} with {@code buf dep update}, which
 * reads each buf.yaml dep's registry, buf.build for protolake's defaults
 * (BufLock#update); runs rules_jvm_external's {@code bazel run @maven//:pin}
 * with {@code REPIN=1}, which writes {@code maven_install.json} from Maven
 * Central; then renders again so MODULE.bazel pins the lake's Maven artifacts
 * to the new lock. A failure before the second render reports the result of
 * restoring each lock. A failed second render keeps the pin's changes.
 *
 * <p>A lake's maintainer runs it once to adopt the locks, and again whenever a
 * build fails on a stale or incomplete one.
 */
@Dependent
@CommandLine.Command(name = "pin",
        description = "Pin the lake's buf deps in buf.lock (resolves from their registry, buf.build for the"
                + " defaults) and its Maven artifacts in maven_install.json (resolves from Maven Central)")
public class PinCommand implements Runnable {

    private static final String LOCK = WorkspaceInitializer.MAVEN_LOCK_FILE;

    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    @CommandLine.Option(names = "--lake-path", description = "Path to the lake directory (default: auto-detect)")
    String lakePath;

    @Inject
    LakeResolver lakeResolver;

    @Inject
    WorkspaceInitializer workspaceInitializer;

    @Inject
    BazelCommand bazelCommand;

    @Inject
    BufLock bufLock;

    @ConfigProperty(name = "protolake.storage.base-path")
    String basePath;

    @Override
    public void run() {
        Lake lake;
        Path lock;
        Path bufLockFile;
        byte[] before;
        BufLockState bufBefore;
        String entry = lakePath == null ? basePath : lakePath;
        try {
            Path directory = resolveLakePath();
            entry = directory.resolve("lake.yaml").toString();
            lake = lakeResolver.resolveLake(directory);
            lock = LakeUtil.getLocalPath(lake, basePath).resolve(LOCK);
            entry = lock.toString();
            before = readMavenLockIfPresent(lock);
            bufLockFile = lock.resolveSibling(BufLock.LOCK_FILE);
            entry = bufLockFile.toString();
            bufBefore = BufLockState.read(bufLockFile);
        } catch (Exception e) {
            System.err.println("[protolake] Pin failed at " + failure(entry, e));
            System.err.println("[protolake] Nothing was changed.");
            throw new CommandLine.ExecutionException(new CommandLine(this), "Pin failed");
        }
        Path root = lock.getParent();
        boolean keptLock = before != null && isLock(before);
        // Leave a symlink for buf to handle. Rollback needs its original target even if buf replaces it.
        boolean keptBufLock = bufBefore.link() != null
                || (bufBefore.bytes() != null && BufLock.isLock(bufBefore.bytes()));
        BufLockState bufAfter;
        Set<String> bufDeps;
        String step = "Pin failed";
        Path at = lock;
        String advice = null;

        try {
            // With a lock_file, rules_jvm_external writes the pin to that path and reads an
            // empty file as an empty lock; without one, it pins to a file named after its
            // canonical repository name. So MODULE.bazel always names the lock for the pin,
            // and a lake with none, or with one that is not a lock, starts from an empty file.
            if (!keptLock) {
                System.out.println(before == null
                        ? "[protolake] The lake has no " + LOCK + " yet, so the pin starts from an empty one."
                        : "[protolake] " + LOCK + " has no recognized Maven lock format, so the pin"
                                + " starts from an empty one.");
                Files.write(lock, new byte[0]);
            }
            workspaceInitializer.initializeWorkspace(lake);
            at = bufLockFile;
            if (bufBefore.present() && !keptBufLock) {
                System.out.println("[protolake] " + BufLock.LOCK_FILE + " cannot be parsed as a v1 or v2 lock,"
                        + " so buf dep update starts without one.");
                Files.delete(bufLockFile);
            }
            advice = keptBufLock ? "If buf rejected the contents of " + bufLockFile
                    + ", delete that file and run ./protolakew pin to regenerate it." : null;
            bufDeps = bufLock.update(root);
            bufAfter = BufLockState.read(bufLockFile);
            at = lock;
            advice = keptLock ? "If rules_jvm_external rejected the contents of " + lock
                    + ", delete that file and run ./protolakew pin to regenerate it." : null;
            bazelCommand.runWithOutput(root, Map.of("REPIN", "1"), "run", "@maven//:pin");
            step = "Could not verify the result of bazel run @maven//:pin";
            requirePinnedLock(lock);
        } catch (Exception e) {
            System.err.println("[protolake] " + step + " at " + failure(at.toString(), e));
            System.err.println("[protolake] " + restore(lock, before));
            System.err.println("[protolake] " + bufBefore.restore(bufLockFile));
            System.err.println("[protolake] MODULE.bazel is rendered again by the next build."
                    + " Run ./protolakew pin again once the cause above is fixed.");
            if (advice != null) {
                System.err.println("[protolake] " + advice);
            }
            throw new CommandLine.ExecutionException(new CommandLine(this), "Pin failed");
        }

        if (bufBefore.lostHardLinkTo(bufAfter)) {
            System.out.println("[protolake] buf.lock no longer shares the original hard link.");
        }
        String change = bufBefore.changeTo(bufAfter);
        String toCommit = change == null ? LOCK : LOCK + " and " + BufLock.LOCK_FILE;
        if (change != null) {
            System.out.println("[protolake] " + change);
        }
        try {
            workspaceInitializer.initializeWorkspace(lake);
        } catch (Exception e) {
            String written = bufAfter.present() ? toCommit : LOCK;
            System.err.println("[protolake] The pin wrote " + written + ", but rendering the workspace again failed at "
                    + failure(root.toString(), e));
            System.err.println("[protolake] The next build renders MODULE.bazel with the lock; commit " + toCommit + ".");
            throw new CommandLine.ExecutionException(new CommandLine(this), "Pin failed");
        }
        if (!bufDeps.isEmpty()) {
            String resolved = change == null ? "Resolved the lake's buf deps from "
                    : "Pinned the lake's buf deps in " + BufLock.LOCK_FILE + ", resolved from ";
            System.out.println("[protolake] " + resolved + String.join(", ", registries(bufDeps)) + ".");
        }
        System.out.println("[protolake] Pinned the lake's Maven artifacts in " + LOCK
                + ", resolved from Maven Central (https://repo1.maven.org/maven2).");
        System.out.println("[protolake] Commit " + toCommit + ". Builds then check each download from the lake's"
                + " @maven repository against its recorded SHA-256"
                + (change == null || bufDeps.isEmpty() ? "."
                        : ", and validate the protos against the module commits buf.lock pins."));
    }

    private record BufLockState(byte[] bytes, Path link, Integer mode, Object sharedFileKey) {
        static BufLockState read(Path path) throws IOException {
            Path link = Files.isSymbolicLink(path) ? Files.readSymbolicLink(path) : null;
            BasicFileAttributes attributes = regularLockAttributes(path, true);
            if (attributes == null) {
                return new BufLockState(null, link, null, null);
            }
            Map<String, Object> unix = link == null && path.getFileSystem().supportedFileAttributeViews().contains("unix")
                    ? Files.readAttributes(path, "unix:mode,nlink", LinkOption.NOFOLLOW_LINKS) : Map.of();
            Object sharedKey = (int) unix.getOrDefault("nlink", 1) > 1 ? attributes.fileKey() : null;
            return new BufLockState(Files.readAllBytes(path), link, (Integer) unix.get("mode"), sharedKey);
        }

        boolean present() {
            return bytes != null || link != null;
        }

        boolean sameEntry(BufLockState other) {
            return Objects.equals(link, other.link) && Arrays.equals(bytes, other.bytes);
        }

        boolean lostHardLinkTo(BufLockState after) {
            return sharedFileKey != null && !sharedFileKey.equals(after.sharedFileKey);
        }

        String changeTo(BufLockState after) {
            if (link != null && after.link == null && after.present()) {
                return "Replaced buf.lock (a link to " + link + ") with a regular file.";
            }
            if (sameEntry(after)) {
                return null;
            }
            if (!after.present()) {
                return "Removed buf.lock.";
            }
            return present() ? "Rewrote buf.lock." : "Created buf.lock.";
        }

        String restore(Path path) {
            if (!present()) {
                return PinCommand.restore(path, null);
            }
            try {
                BufLockState current = read(path);
                boolean separated = lostHardLinkTo(current);
                if (sameEntry(current) && Objects.equals(mode, current.mode) && !separated) {
                    return "buf.lock is unchanged.";
                }
                if (link != null) {
                    if (!link.equals(current.link)) {
                        Files.deleteIfExists(path);
                        Files.createSymbolicLink(path, link);
                    }
                    if (!Arrays.equals(bytes, read(path).bytes)) {
                        return "Restored buf.lock as a link to " + link + ", but its target's contents have changed.";
                    }
                } else {
                    restoreRegularFile(path, current);
                }
                return separated ? "Restored buf.lock's contents and mode, but it no longer shares the original hard link."
                        : "Put buf.lock back as it was before the pin.";
            } catch (IOException e) {
                String original = link != null ? "a link to " + link
                        : mode == null ? "a regular file" : String.format("a regular file with mode %04o", mode & 07777);
                return "Could not put buf.lock back as it was before the pin at " + failure(path.toString(), e)
                        + ". Before the pin it was " + original + ".";
            }
        }

        private void restoreRegularFile(Path path, BufLockState current) throws IOException {
            if (current.link != null) {
                Files.delete(path);
            }
            if (current.link != null || !Arrays.equals(bytes, current.bytes)) {
                if (mode != null && (!current.present() || current.link != null)) {
                    Files.createFile(path, PosixFilePermissions.asFileAttribute(
                            PosixFilePermissions.fromString("rw-------")));
                }
                Files.write(path, bytes, LinkOption.NOFOLLOW_LINKS, StandardOpenOption.CREATE,
                        StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
            }
            if (mode != null) {
                Files.setAttribute(path, "unix:mode", mode, LinkOption.NOFOLLOW_LINKS);
            }
        }
    }

    private static BasicFileAttributes regularLockAttributes(Path path, boolean bufLock) throws IOException {
        BasicFileAttributes attributes;
        try {
            attributes = Files.readAttributes(path, BasicFileAttributes.class);
        } catch (NoSuchFileException e) {
            if (!bufLock && Files.isSymbolicLink(path)) {
                throw mavenLockRefusal("a dangling symbolic link");
            }
            return null;
        } catch (IOException e) {
            if (!bufLock && Files.isSymbolicLink(path)) {
                throw mavenLockRefusal("a symbolic link whose target could not be resolved (" + e + ")");
            }
            throw e;
        }
        if (attributes.isRegularFile()) {
            return attributes;
        }
        if (bufLock) {
            throw new IOException(attributes.isDirectory()
                    ? "Is a directory (move it aside, then run ./protolakew pin again)"
                    : "Expected a regular file or a link to one (move it aside, then run ./protolakew pin again)");
        }
        String kind = attributes.isDirectory() ? "a directory" : specialFileKind(path);
        throw mavenLockRefusal(Files.isSymbolicLink(path) ? "a link to " + kind : kind);
    }

    private static String specialFileKind(Path path) throws IOException {
        if (!path.getFileSystem().supportedFileAttributeViews().contains("unix")) {
            return "a special file";
        }
        return switch ((int) Files.getAttribute(path, "unix:mode") & 0170000) {
            case 0010000 -> "a FIFO";
            case 0140000 -> "a socket";
            case 0020000 -> "a character device";
            case 0060000 -> "a block device";
            default -> "a special file";
        };
    }

    private static IOException mavenLockRefusal(String kind) {
        return new IOException("Is " + kind + " (move it aside, then run ./protolakew pin again)");
    }

    private static byte[] readMavenLockIfPresent(Path path) throws IOException {
        return regularLockAttributes(path, false) == null ? null : Files.readAllBytes(path);
    }

    /** The registries buf.yaml's deps name: each module name's first part, {@code <remote>}. */
    private static Set<String> registries(Set<String> deps) {
        Set<String> remotes = new LinkedHashSet<>();
        for (String dep : deps) {
            int slash = dep.indexOf('/');
            remotes.add(slash < 0 ? dep : dep.substring(0, slash));
        }
        return remotes;
    }

    // rules_jvm_external 6.10 selects the importer by version before it reads the artifact entries.
    static boolean isLock(byte[] content) {
        try {
            JsonNode node = JSON.readTree(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(content)).toString());
            if (node == null || !node.isObject()) {
                return false;
            }
            String version = node.path("version").textValue();
            if (("2".equals(version) || "3".equals(version)) && node.has("artifacts")
                    && node.has("dependencies") && node.has("repositories")) {
                return node.get("artifacts").isObject() && node.get("dependencies").isObject()
                        && node.get("repositories").isObject();
            }
            JsonNode tree = node.path("dependency_tree");
            JsonNode dependencies = tree.path("dependencies");
            return "0.1.0".equals(tree.path("version").textValue())
                    && dependencies.isArray() && !dependencies.isEmpty();
        } catch (IOException e) {
            return false;
        }
    }

    static void requirePinnedLock(Path lock) throws IOException {
        byte[] bytes = readMavenLockIfPresent(lock);
        if (bytes == null) {
            throw new NoSuchFileException(lock.toString());
        }
        if (!isLock(bytes)) {
            throw new IOException("expected a rules_jvm_external lock in v1, v2 or v3 format");
        }
    }

    static String failure(String path, Exception cause) {
        return path + ": " + cause;
    }

    /** Puts a lock back as it was before the pin (none, or its bytes) and says what it did. */
    static String restore(Path lock, byte[] before) {
        String name = lock.getFileName().toString();
        try {
            if (before == null) {
                return Files.deleteIfExists(lock)
                        ? "Removed the " + name + " the pin created; the lake has none, as before."
                        : "The lake has no " + name + ", as before.";
            }
            if (Arrays.equals(readMavenLockIfPresent(lock), before)) {
                return name + " is unchanged.";
            }
            Files.write(lock, before);
            return "Put " + name + " back as it was before the pin.";
        } catch (IOException e) {
            return "Could not put " + name + " back as it was before the pin at " + failure(lock.toString(), e) + ".";
        }
    }

    private Path resolveLakePath() {
        if (lakePath != null) {
            return Path.of(lakePath);
        }
        return findLakeRoot();
    }

    private Path findLakeRoot() {
        Path base = Path.of(basePath);
        try {
            var paths = Files.walk(base, 3)
                    .filter(p -> p.getFileName().toString().equals("lake.yaml"))
                    .map(Path::getParent)
                    .toList();
            if (paths.size() == 1) {
                return paths.get(0);
            } else if (paths.isEmpty()) {
                throw new IllegalStateException("No lake.yaml found under " + basePath);
            } else {
                throw new IllegalStateException(
                        "Multiple lakes found under " + basePath + ". Use --lake-path to specify.");
            }
        } catch (IOException e) {
            throw new IllegalStateException("Failed to scan for lake: " + e.getMessage(), e);
        }
    }
}
