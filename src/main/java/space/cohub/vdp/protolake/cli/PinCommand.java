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
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * Writes or refreshes the lake's two locks, in this order: renders the
 * workspace; rewrites {@code buf.lock} with {@code buf dep update}, which
 * reads each buf.yaml dep's registry, buf.build for protolake's defaults
 * (BufLock#update); runs rules_jvm_external's {@code bazel run @maven//:pin}
 * with {@code REPIN=1}, which writes {@code maven_install.json} from Maven
 * Central; then renders again so MODULE.bazel pins the lake's Maven artifacts
 * to the new lock. A failure before the second render puts both locks back as
 * they were; a failed second render keeps the new ones.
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
        byte[] bufBefore;
        String entry = lakePath == null ? basePath : lakePath;
        try {
            Path directory = resolveLakePath();
            entry = directory.resolve("lake.yaml").toString();
            lake = lakeResolver.resolveLake(directory);
            lock = LakeUtil.getLocalPath(lake, basePath).resolve(LOCK);
            entry = lock.toString();
            before = readIfPresent(lock);
            bufLockFile = lock.resolveSibling(BufLock.LOCK_FILE);
            entry = bufLockFile.toString();
            bufBefore = readIfPresent(bufLockFile);
        } catch (Exception e) {
            System.err.println("[protolake] Pin failed at " + failure(entry, e));
            System.err.println("[protolake] Nothing was changed.");
            throw new CommandLine.ExecutionException(new CommandLine(this), "Pin failed");
        }
        Path root = lock.getParent();
        boolean keptLock = before != null && isLock(before);
        // A buf.lock the check cannot parse is set aside for the update, so this command, validation's
        // remedy for it, replaces it. A link stays: putting it back would write a file in its place.
        boolean keptBufLock = bufBefore != null
                && (BufLock.isLock(bufBefore) || Files.isSymbolicLink(bufLockFile));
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
            if (bufBefore != null && !keptBufLock) {
                System.out.println("[protolake] " + BufLock.LOCK_FILE + " cannot be parsed as a v1 or v2 lock,"
                        + " so buf dep update starts without one.");
                Files.delete(bufLockFile);
            }
            advice = keptBufLock ? "If buf rejected the contents of " + bufLockFile
                    + ", delete that file and run ./protolakew pin to regenerate it." : null;
            bufDeps = bufLock.update(root);
            at = lock;
            advice = keptLock ? "If rules_jvm_external rejected the contents of " + lock
                    + ", delete that file and run ./protolakew pin to regenerate it." : null;
            bazelCommand.runWithOutput(root, Map.of("REPIN", "1"), "run", "@maven//:pin");
            step = "Could not verify the result of bazel run @maven//:pin";
            requirePinnedLock(lock);
        } catch (Exception e) {
            System.err.println("[protolake] " + step + " at " + failure(at.toString(), e));
            System.err.println("[protolake] " + restore(lock, before));
            System.err.println("[protolake] " + restore(bufLockFile, bufBefore));
            System.err.println("[protolake] MODULE.bazel is rendered again by the next build."
                    + " Run ./protolakew pin again once the cause above is fixed.");
            if (advice != null) {
                System.err.println("[protolake] " + advice);
            }
            throw new CommandLine.ExecutionException(new CommandLine(this), "Pin failed");
        }

        // A buf.yaml with no deps needs no buf.lock, and the update read none.
        String written = bufDeps.isEmpty() ? LOCK : LOCK + " and " + BufLock.LOCK_FILE;
        try {
            workspaceInitializer.initializeWorkspace(lake);
        } catch (Exception e) {
            System.err.println("[protolake] The pin wrote " + written + ", but rendering the workspace again failed at "
                    + failure(root.toString(), e));
            System.err.println("[protolake] The next build renders MODULE.bazel with the lock; commit " + written + ".");
            throw new CommandLine.ExecutionException(new CommandLine(this), "Pin failed");
        }
        if (!bufDeps.isEmpty()) {
            System.out.println("[protolake] Pinned the lake's buf deps in " + BufLock.LOCK_FILE + ", resolved from "
                    + String.join(", ", registries(bufDeps)) + ".");
        }
        System.out.println("[protolake] Pinned the lake's Maven artifacts in " + LOCK
                + ", resolved from Maven Central (https://repo1.maven.org/maven2).");
        System.out.println("[protolake] Commit " + written + ". Builds then check each download from the lake's"
                + " @maven repository against its recorded SHA-256"
                + (bufDeps.isEmpty() ? "." : ", and validate the protos against the module commits buf.lock pins."));
    }

    private static byte[] readIfPresent(Path file) throws IOException {
        try {
            return Files.readAllBytes(file);
        } catch (NoSuchFileException e) {
            return null;
        }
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
        if (!isLock(Files.readAllBytes(lock))) {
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
            if (Files.isRegularFile(lock) && Arrays.equals(Files.readAllBytes(lock), before)) {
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
