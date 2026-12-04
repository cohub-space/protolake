package space.cohub.vdp.protolake.pipeline;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import space.cohub.vdp.protolake.util.bazel.ForwardedRegistryTokens;

/**
 * Turns {@code PROTOLAKE_BAZEL_CONFIG} into the Bazel options a lake's build passes, the
 * warnings that say what was left out and why, and, when a project-cache configuration is
 * passed, the line that records the bucket comparison without either value ({@link #selectionLine}).
 *
 * <p>The value names one configuration. {@code remote} and {@code local} pass as they always
 * have. {@code ci} passes only when lake.yaml configures a remote cache, since only then does
 * {@code .bazelrc.remote-cache} define it. The project cache's two configurations,
 * {@code cohub-cache} (read) and {@code cohub-cache-write}, are defined by
 * {@code .bazelrc.cohub-cache}, the file the cohub engine renders into the lake; a CI job names
 * the bucket base-deploy granted on after the name ({@code cohub-cache@<bucket>}). A
 * configuration the lake does not define is left out with a warning and the build goes on, so a
 * job that runs ahead of the lake's own merge, or behind it, still builds. Any other value is
 * ignored with a warning that shows no part of it.
 *
 * <p>The runner reads the lake's rc files the way Bazel does only as far as these rules need:
 * it splits lines on spaces, joins a line ending in a backslash to the next, and drops a
 * comment from a token that starts with {@code #}. Anything else reads as not defined or not
 * readable, which leaves the cache out. The known differences from Bazel, the whole list: the
 * import line counts only as one of the two lines {@link #IMPORT_LINES} names, so a relative
 * path, a quoted path, an escaped character, a {@code #} inside a token or an import through
 * another rc file reads as no import; a configuration counts as defined only by a line of the
 * rendered file that starts with {@code build:<name>}; the address is read only from the
 * rendered file, and only in the form the engine renders. Where the runner compares a bucket it
 * also passes that bucket's address after the configuration, so no other rc line of the lake
 * can point the build at another bucket after the comparison.
 */
final class BazelConfigSelection {

    /** The variable a lake's build reads its selection from. */
    static final String VARIABLE = "PROTOLAKE_BAZEL_CONFIG";

    static final String READ = "cohub-cache";
    static final String WRITE = "cohub-cache-write";

    /** The file the cohub engine renders while the project's Bazel cache entry names a bucket. */
    static final String PROJECT_CACHE_FILE = ".bazelrc.cohub-cache";

    /** The file ProtoLake renders from lake.yaml's config.remote_cache at the start of every build. */
    static final String REMOTE_CACHE_FILE = ".bazelrc.remote-cache";

    /** The lines of a lake's .bazelrc that import the rendered file. */
    static final Set<String> IMPORT_LINES = Set.of(
            "try-import %workspace%/" + PROJECT_CACHE_FILE,
            "import %workspace%/" + PROJECT_CACHE_FILE);

    static final String GCS_ADDRESS_PREFIX = "https://storage.googleapis.com/";

    private static final Set<String> TODAYS_CONFIGS = Set.of("ci", "remote", "local");

    private static final String ALLOWED = "ci, remote, local, cohub-cache, cohub-cache@<bucket>, "
            + "cohub-cache-write@<bucket>";

    // The warning for a value that is none of the allowed ones. The value may be a credential set
    // in the wrong variable, whole or on either side of an '@', so the warning shows no part of it.
    private static final String UNKNOWN = "Ignoring unknown " + VARIABLE + " value (not shown, since it may hold a"
            + " credential).";

    // What the warning adds about a character nobody sees in their own setting.
    private static final String UNKNOWN_HOLDS_ODD_CHARACTER = " It holds a space, a control character or a"
            + " character outside ASCII.";

    // The characters the engine's name check admits, less the '/' it refuses for this name.
    // "." and ".." are left out: as a path segment of the address they name no bucket.
    private static final Pattern BUCKET_NAME = Pattern.compile("[A-Za-z0-9._-]+");

    // Bazel's rc tokenizer splits on the C locale's spaces.
    private static final Pattern RC_SPACE = Pattern.compile("[ \\t\\n\\u000B\\f\\r]+");

    private BazelConfigSelection() {
    }

    /**
     * The options to pass to Bazel, the warnings to show, and the selection line a build logs when
     * the options pass a project-cache configuration (null otherwise). A matched bucket's address
     * goes to Bazel. The project-cache warnings and the selection line describe the two sources without
     * their bucket values.
     */
    record Result(List<String> options, List<String> warnings, String line) {

        Result(List<String> options, List<String> warnings) {
            this(options, warnings, null);
        }
    }

    /**
     * Selects what a build of the lake at {@code lakeRoot} passes for {@code value}, the value of
     * {@link #VARIABLE}, with {@code environment} the runner's environment.
     */
    static Result select(String value, Path lakeRoot, Map<String, String> environment) {
        if (value == null || value.isEmpty()) {
            return new Result(List.of(), List.of());
        }
        int at = value.indexOf('@');
        String name = (at < 0 ? value : value.substring(0, at)).toLowerCase(Locale.ROOT);
        String bucket = at < 0 ? null : value.substring(at + 1);

        if (bucket == null && TODAYS_CONFIGS.contains(name)) {
            return "ci".equals(name) ? selectCi(lakeRoot) : pass(List.of("--config=" + name));
        }
        if (READ.equals(name) || WRITE.equals(name)) {
            return selectProjectCache(name, bucket, lakeRoot, environment);
        }
        return warn(UNKNOWN + (holdsOddCharacter(value) ? UNKNOWN_HOLDS_ODD_CHARACTER : "")
                + " Allowed: " + ALLOWED);
    }

    /** Whether {@code value} holds a space, a control character or a character outside ASCII. */
    private static boolean holdsOddCharacter(String value) {
        return value.chars().anyMatch(c -> c <= ' ' || c >= 0x7F);
    }

    private static Result selectCi(Path lakeRoot) {
        String prefix = VARIABLE + "=ci: building without the remote cache: ";
        FileRead file = FileRead.of(lakeRoot.resolve(REMOTE_CACHE_FILE));
        if (file.content() == null) {
            return warn(prefix + REMOTE_CACHE_FILE + " " + file.unread()
                    + ". ProtoLake writes it from lake.yaml's config.remote_cache at the start of every build;"
                    + " make it a readable file and build again.");
        }
        if (!defines(file.content(), "ci")) {
            return warn(prefix + "lake.yaml configures no remote cache, so " + REMOTE_CACHE_FILE
                    + ", which ProtoLake renders from it, defines no ci configuration."
                    + " To use one, set config.remote_cache's provider and bucket in lake.yaml.");
        }
        return pass(List.of("--config=ci"));
    }

    private static Result selectProjectCache(String name, String bucket, Path lakeRoot,
                                             Map<String, String> environment) {
        List<String> warnings = new ArrayList<>();
        String requested = VARIABLE + " requested " + name;
        String prefix = requested + ": building without the project's Bazel cache: ";
        FileRead cacheFile = FileRead.of(lakeRoot.resolve(PROJECT_CACHE_FILE));
        BucketCheck check = compareBucket(name, bucket, cacheFile);

        // RF8, protective: the write configuration is passed only in a selection that names the
        // bucket the project's grants stand on, so no CI job writes a bucket it was not handed.
        if (WRITE.equals(name) && bucket == null) {
            return warn(prefix + WRITE + " is passed only in a selection that names a bucket. "
                    + check.status() + " " + check.remedy());
        }

        String config = name;
        if (WRITE.equals(name)) {
            List<String> tokens = ForwardedRegistryTokens.forwarded(environment, null);
            // RF6, protective: a token forwarded to Bazel's actions becomes part of what the cache
            // stores, so a build that carries one selects the read configuration (and BazelCommand
            // turns off its upload of locally run results whatever it selects). The variable is
            // named; its value never is.
            if (!tokens.isEmpty()) {
                config = READ;
                warnings.add(requested + ": " + String.join(" and ", tokens)
                        + (tokens.size() == 1 ? " is" : " are") + " set, and a lake's .bazelrc forwards"
                        + (tokens.size() == 1 ? " it" : " them") + " to every Bazel action (--action_env),"
                        + " so entries written now could hold " + (tokens.size() == 1 ? "it" : "them")
                        + ": passing " + READ + ", which only reads, if the cache checks pass. "
                        + check.status() + " A job that writes the cache sets no registry token.");
            }
        }

        String undefined = undefinedCause(config, cacheFile, FileRead.of(lakeRoot.resolve(".bazelrc")));
        if (undefined != null) {
            warnings.add(prefix + "the lake does not define " + config + ": " + undefined + " " + check.status());
            return new Result(List.of(), warnings);
        }
        if (bucket == null) {
            // A developer's selection names no bucket, so nothing is compared for it.
            return new Result(List.of("--config=" + config), warnings, selectionLine(name, config,
                    VARIABLE + " names no bucket, so the build uses " + PROJECT_CACHE_FILE + " unchecked."));
        }

        if (check.remedy() != null) {
            warnings.add(prefix + check.status() + " " + check.remedy());
            return new Result(List.of(), warnings);
        }
        return new Result(List.of("--config=" + config, "--remote_cache=" + GCS_ADDRESS_PREFIX + bucket),
                warnings, selectionLine(name, config, check.status()));
    }

    /**
     * The stable log line names the requested and effective configurations, then says whether the
     * selection matched the rendered file or the build uses that file unchecked.
     */
    private static String selectionLine(String name, String config, String status) {
        return VARIABLE + " requested " + name + ": project cache config=" + config + ". " + status;
    }

    /** A comparison safe to log, with a remedy unless the named buckets match. */
    private record BucketCheck(String status, String remedy) {
    }

    private static BucketCheck compareBucket(String name, String bucket, FileRead file) {
        Address address = file.content() == null ? null : Address.of(file.content());
        if (bucket == null || !isBucketName(bucket)) {
            String problem;
            if (bucket == null) {
                problem = "names no bucket";
            } else {
                problem = bucket.isEmpty() ? "has an empty bucket after @"
                        : "has a value after @ that is not a bucket name";
            }
            return new BucketCheck(VARIABLE + " " + problem + ". " + describeFile(file, address),
                    "Select " + name + "@<bucket> with the bucket the repository's BAZEL_CACHE_BUCKET variable holds.");
        }
        if (address == null || address.bucket() == null) {
            return new BucketCheck(VARIABLE + " names a bucket. " + describeFile(file, address),
                    "Render the lake again with the cohub engine's Generate and merge it.");
        }
        String sources = "The buckets in " + VARIABLE + " and " + PROJECT_CACHE_FILE;
        if (!bucket.equals(address.bucket())) {
            return new BucketCheck(sources + " differ.", "They agree once both base-deploy's apply and the lake's"
                    + " merge of the project's cache entry have landed.");
        }
        return new BucketCheck(sources + " match.", null);
    }

    /** Why the lake does not define {@code config}, or null when it does. */
    private static String undefinedCause(String config, FileRead cacheFile, FileRead bazelrc) {
        if (cacheFile.content() == null) {
            return PROJECT_CACHE_FILE + " " + cacheFile.unread() + "." + (cacheFile.absent()
                    ? " The cohub engine renders it while the project's Bazel cache entry names a bucket:"
                    + " merge the lake's render of that entry, or leave " + VARIABLE + " unset."
                    : " Replace it with the file the cohub engine renders: run its Generate and merge it.");
        }
        if (bazelrc.content() == null) {
            return ".bazelrc " + bazelrc.unread() + ". Restore it with the line `try-import %workspace%/"
                    + PROJECT_CACHE_FILE + "`.";
        }
        if (!imports(bazelrc.content())) {
            return ".bazelrc does not import " + PROJECT_CACHE_FILE + ". Add the line `try-import %workspace%/"
                    + PROJECT_CACHE_FILE + "` to .bazelrc.";
        }
        if (!defines(cacheFile.content(), config)) {
            return PROJECT_CACHE_FILE + " defines no " + config + " configuration. Render the lake again with"
                    + " the cohub engine's Generate and merge it.";
        }
        return null;
    }

    private static String describeFile(FileRead file, Address address) {
        if (address == null) {
            return PROJECT_CACHE_FILE + " " + file.unread() + ".";
        }
        return address.bucket() == null
                ? PROJECT_CACHE_FILE + " names no bucket the runner can read: " + address.unread() + "."
                : PROJECT_CACHE_FILE + " names a bucket.";
    }

    static boolean isBucketName(String bucket) {
        return BUCKET_NAME.matcher(bucket).matches() && !bucket.equals(".") && !bucket.equals("..");
    }

    private static boolean imports(String bazelrc) {
        for (List<String> tokens : rcLines(bazelrc)) {
            if (tokens.size() == 2 && IMPORT_LINES.contains(tokens.get(0) + " " + tokens.get(1))) {
                return true;
            }
        }
        return false;
    }

    private static boolean defines(String rcFile, String config) {
        for (List<String> tokens : rcLines(rcFile)) {
            if (tokens.get(0).equals("build:" + config)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Each line's tokens, without empty lines, comment lines or a trailing comment. As Bazel's
     * rc parser does, a backslash at the end of a line joins the next line to it.
     */
    private static List<List<String>> rcLines(String content) {
        List<List<String>> lines = new ArrayList<>();
        String joined = content.replace("\\\r\n", "").replace("\\\n", "");
        for (String line : joined.split("\n", -1)) {
            List<String> tokens = new ArrayList<>();
            for (String token : RC_SPACE.split(line)) {
                if (token.startsWith("#")) {
                    break;
                }
                if (!token.isEmpty()) {
                    tokens.add(token);
                }
            }
            if (!tokens.isEmpty()) {
                lines.add(tokens);
            }
        }
        return lines;
    }

    /** The rendered file's cache address: its bucket, or why none can be read. */
    record Address(String bucket, String unread) {

        static Address of(String content) {
            List<List<String>> lines = rcLines(content);
            List<List<String>> withAddress = new ArrayList<>();
            int count = 0;
            for (List<String> tokens : lines) {
                int here = 0;
                for (String token : tokens) {
                    String unquoted = token.replace("\"", "").replace("'", "");
                    if (unquoted.equals("--remote_cache") || unquoted.startsWith("--remote_cache=")) {
                        here++;
                    }
                }
                if (here > 0) {
                    count += here;
                    withAddress.add(tokens);
                }
            }
            if (count == 0) {
                return new Address(null, "it holds no --remote_cache address");
            }
            if (count > 1) {
                return new Address(null, "it holds " + count + " --remote_cache addresses");
            }
            List<String> tokens = withAddress.get(0);
            String option = "--remote_cache=" + GCS_ADDRESS_PREFIX;
            if (tokens.size() == 2 && tokens.get(0).equals("build:" + READ) && tokens.get(1).startsWith(option)) {
                String bucket = tokens.get(1).substring(option.length());
                if (isBucketName(bucket)) {
                    return new Address(bucket, null);
                }
            }
            return new Address(null, "its address is not the line build:" + READ + " --remote_cache="
                    + GCS_ADDRESS_PREFIX + "<bucket>");
        }
    }

    /** A lake file's content, or why it could not be read: an unread file never reads as empty. */
    record FileRead(String content, String unread) {

        private static final String ABSENT = "is not in the lake";

        boolean absent() {
            return ABSENT.equals(unread);
        }

        static FileRead of(Path path) {
            try {
                // Following links, as Bazel does. Only a confirmed absence reads as absent: a
                // folder the runner cannot list is an unread file, not a missing one.
                if (!Files.readAttributes(path, BasicFileAttributes.class).isRegularFile()) {
                    return new FileRead(null, "is not a regular file");
                }
                return new FileRead(Files.readString(path, StandardCharsets.UTF_8), null);
            } catch (NoSuchFileException e) {
                return new FileRead(null, ABSENT);
            } catch (IOException | RuntimeException e) {
                // The exception's message can quote the file's path or bytes; its class says enough.
                return new FileRead(null, "cannot be read (" + e.getClass().getSimpleName() + ")");
            }
        }
    }

    private static Result pass(List<String> options) {
        return new Result(options, List.of());
    }

    private static Result warn(String warning) {
        return new Result(List.of(), List.of(warning));
    }
}
