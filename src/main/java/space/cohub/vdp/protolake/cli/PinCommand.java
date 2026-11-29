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
import space.cohub.vdp.protolake.util.LakeUtil;
import space.cohub.vdp.protolake.util.bazel.BazelCommand;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;

/**
 * Writes or refreshes the lake's Maven lock, {@code maven_install.json}: renders
 * the workspace, runs rules_jvm_external's {@code bazel run @maven//:pin} with
 * {@code REPIN=1}, then renders again so MODULE.bazel pins the lake's Maven
 * artifacts to the new lock. The pin resolves the artifacts from Maven Central.
 *
 * <p>A lake's maintainer runs it once to adopt the lock, and again whenever a
 * build fails on a stale one.
 */
@Dependent
@CommandLine.Command(name = "pin",
        description = "Pin the lake's Maven artifacts in maven_install.json (resolves from Maven Central)")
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

    @ConfigProperty(name = "protolake.storage.base-path")
    String basePath;

    @Override
    public void run() {
        Lake lake;
        Path lock;
        byte[] before;
        try {
            lake = lakeResolver.resolveLake(resolveLakePath());
            lock = LakeUtil.getLocalPath(lake, basePath).resolve(LOCK);
            before = Files.exists(lock) ? Files.readAllBytes(lock) : null;
        } catch (Exception e) {
            System.err.println("[protolake] Pin failed: " + e.getMessage());
            System.err.println("[protolake] Nothing was changed.");
            throw new CommandLine.ExecutionException(new CommandLine(this), "Pin failed");
        }
        Path root = lock.getParent();

        try {
            // With a lock_file, rules_jvm_external writes the pin to that path and reads an
            // empty file as an empty lock; without one, it pins to a file named after its
            // canonical repository name. So MODULE.bazel always names the lock for the pin,
            // and a lake with none, or with one that is not a lock, starts from an empty file.
            if (before == null || !isLock(before)) {
                System.out.println(before == null
                        ? "[protolake] The lake has no " + LOCK + " yet, so the pin starts from an empty one."
                        : "[protolake] " + LOCK + " is not a lock rules_jvm_external can read, so the pin"
                                + " starts from an empty one.");
                Files.write(lock, new byte[0]);
            }
            workspaceInitializer.initializeWorkspace(lake);
            bazelCommand.runWithOutput(root, Map.of("REPIN", "1"), "run", "@maven//:pin");
        } catch (Exception e) {
            System.err.println("[protolake] Pin failed: " + e.getMessage());
            System.err.println("[protolake] " + restore(lock, before)
                    + " MODULE.bazel is rendered again by the next build."
                    + " Run ./protolakew pin again once the cause above is fixed.");
            throw new CommandLine.ExecutionException(new CommandLine(this), "Pin failed");
        }

        try {
            workspaceInitializer.initializeWorkspace(lake);
        } catch (Exception e) {
            System.err.println("[protolake] The pin wrote " + LOCK + ", but rendering the workspace again failed: "
                    + e.getMessage());
            System.err.println("[protolake] The next build renders MODULE.bazel with the lock; commit " + LOCK + ".");
            throw new CommandLine.ExecutionException(new CommandLine(this), "Pin failed");
        }
        System.out.println("[protolake] Pinned the lake's Maven artifacts in " + LOCK
                + ", resolved from Maven Central (https://repo1.maven.org/maven2).");
        System.out.println("[protolake] Commit " + LOCK + ": builds then check each Maven artifact they download"
                + " against the sha256 it records.");
    }

    /**
     * Whether these bytes look like a rules_jvm_external lock: a JSON object with
     * a lock format's marker ({@code version}, or v1's {@code dependency_tree}).
     * rules_jvm_external reads MODULE.bazel's lock when it loads, so anything else,
     * such as a half-written file, would stop it before the pin could run.
     */
    static boolean isLock(byte[] content) {
        try {
            JsonNode node = JSON.readTree(content);
            return node != null && node.isObject() && (node.has("version") || node.has("dependency_tree"));
        } catch (IOException e) {
            return false;
        }
    }

    /** Puts the lock back as it was before the pin (none, or its bytes) and says what it did. */
    static String restore(Path lock, byte[] before) {
        try {
            if (before == null) {
                return Files.deleteIfExists(lock)
                        ? "Removed the " + LOCK + " the pin created; the lake has no lock, as before."
                        : "The lake has no " + LOCK + ", as before.";
            }
            if (Files.isRegularFile(lock) && Arrays.equals(Files.readAllBytes(lock), before)) {
                return LOCK + " is unchanged.";
            }
            Files.write(lock, before);
            return "Put " + LOCK + " back as it was before the pin.";
        } catch (IOException e) {
            return "Could not put " + LOCK + " back as it was before the pin (" + e.getMessage() + ").";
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
