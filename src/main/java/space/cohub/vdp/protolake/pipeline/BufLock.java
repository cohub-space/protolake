package space.cohub.vdp.protolake.pipeline;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.fasterxml.jackson.dataformat.yaml.YAMLParser;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import space.cohub.vdp.protolake.initializer.CohubApiModule;
import space.cohub.vdp.protolake.util.buf.BufCommand;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A lake's buf.lock, which pins the commit each buf.yaml dep resolves to.
 * Validation uses the lock as written. Only lake creation and
 * {@code ./protolakew pin} rewrite it ({@link #update}).
 *
 * <p>The preflight compares root buf.yaml deps with v1 lock entries
 * ({@code remote}, {@code owner}, {@code repository}) or v2 entries ({@code name}).
 * Buf checks the module configuration and lock format when it runs.
 * <ul>
 *   <li>only plain {@code remote/owner/repository} references, optionally followed by
 *       {@code :ref}, are checked ({@link #PLAIN_REFERENCE}). Names match case-sensitively
 *       as written. The ref is not compared with the locked commit;</li>
 *   <li>each plain direct dep needs a matching entry even when unused. Other references
 *       are reported and left to buf. With buf 1.56 an unused dep can pass without a pin,
 *       while an import that buf cannot resolve fails. Transitive entries are buf dep update's to write;</li>
 *   <li>module names in lock entries must be strings. For example, buf accepts an
 *       unquoted numeric repository such as {@code 123};</li>
 *   <li>the check compares names only. Buf rejects a v1 lock entry missing its commit,
 *       a v1/v2 version mismatch between the two files, a repeated dep in buf.yaml,
 *       and a buf.yaml missing its version (including an empty file). These can pass this check;</li>
 *   <li>a buf.lock of another version (buf's older v1beta1, or none) is refused as unparseable;</li>
 *   <li>a YAML alias, a merge key ({@code <<}) or a second document is refused;</li>
 *   <li>without plain deps this check skips the lock contents. Buf still reads an existing
 *       lock and rejects malformed content;</li>
 *   <li>both inputs, when present, must be regular files or links to regular files;</li>
 *   <li>only the root's buf.yaml and buf.lock are read: a buf workspace
 *       (buf.work.yaml), which protolake does not render, gets
 *       {@link #WORKSPACE_WARNING}.</li>
 * </ul>
 */
@ApplicationScoped
public class BufLock {

    public static final String LOCK_FILE = "buf.lock";

    static final String CONFIG_FILE = "buf.yaml";

    static final String WORKSPACE_FILE = "buf.work.yaml";

    static final String WORKSPACE_WARNING = "The lake root holds " + WORKSPACE_FILE + ", a buf workspace: protolake"
            + " checks only that the root's " + LOCK_FILE + " pins plain deps in the root's " + CONFIG_FILE;

    private static final Pattern PLAIN_REFERENCE = Pattern.compile(
            "([A-Za-z0-9.-]+/[A-Za-z0-9._-]+/[A-Za-z0-9._-]+)(?::[A-Za-z0-9._-]+)?");

    // A repeated key and a second document are refused, never read as one of their values.
    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory())
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    @Inject
    BufCommand bufCommand;

    @Inject
    CohubApiModule cohubApiModule;

    /** What the check found: the file at fault and the cause, worded for the person who reads it. */
    public record Problem(String file, String cause, boolean lockRequired) {
        public Problem(String file, String cause) {
            this(file, cause, LOCK_FILE.equals(file));
        }

        /**
         * The refusal validation reports: the cause, then what protolake does
         * and the fix. bufInLakeRoot is false for a lake that imports a
         * provided proto it does not hold: buf cannot build that lake as it
         * is, so the fix names only {@code ./protolakew pin}, which updates
         * it in a copy. pin rewrites maven_install.json as well, so its route
         * points to the changes pin lists; buf dep update writes buf.lock alone.
         */
        public String refusal(boolean bufInLakeRoot) {
            if (!LOCK_FILE.equals(file)) {
                return cause + ". protolake reads buf.yaml's deps to check their plain module names against buf.lock:"
                        + " correct buf.yaml, then build or validate again.";
            }
            if (!lockRequired) {
                return cause + ". buf.yaml declares no deps. Move buf.lock aside, then build or validate again.";
            }
            return cause + ". protolake builds against the lake's buf.lock as written and never updates it during"
                    + " a build: run ./protolakew pin in the lake and commit the lock changes it lists"
                    + (bufInLakeRoot ? " (or run buf dep update in the lake root and commit buf.lock)" : "") + ".";
        }
    }

    /**
     * Rewrites the lake's buf.lock with buf dep update, which resolves each
     * buf.yaml dep, at its {@code :<ref>} or else its newest commit, from its
     * registry (buf.build for protolake's defaults), then reads the lock back.
     * buf dep update builds the lake, so a lake that imports a provided proto
     * it does not hold is updated in a ProvidedProtoOverlay copy and the lock
     * written back ({@link ProvidedProtoOverlay#copyLockBack()}).
     *
     * @return the plain module names confirmed in the updated lock
     * @throws IOException when the update or its lock check fails
     */
    public Set<String> update(Path lake) throws IOException {
        List<String> provided = ProvidedProtoOverlay.neededImports(lake, CohubApiModule.IMPORT_PATHS);
        if (provided.isEmpty()) {
            bufCommand.depUpdate(lake);
        } else {
            ProvidedProtoOverlay overlay = ProvidedProtoOverlay.create(lake, cohubApiModule.path(), provided);
            try {
                bufCommand.depUpdate(overlay.root());
                overlay.copyLockBack();
            } finally {
                ValidationRunner.closeQuietly(overlay);
            }
        }
        Inspection read = inspect(lake, System.out::println);
        if (read.problem() != null) {
            throw new IOException("buf dep update exited 0, but " + read.problem().cause());
        }
        return read.deps();
    }

    /**
     * Checks the root lock and reports references left to buf. An empty result allows validation to proceed.
     */
    public static Optional<Problem> check(Path lake) {
        return check(lake, System.out::println);
    }

    static Optional<Problem> check(Path lake, Consumer<String> notice) {
        return Optional.ofNullable(inspect(lake, notice).problem());
    }

    /**
     * Finds module directories that can hold the temporary inputs for the first lock.
     * Unrecognized input restrictions leave the choice of sources to the lake.
     */
    public static List<Path> firstLockModuleRoots(Path lake) throws IOException {
        lake = lake.toRealPath();
        String remedy = " Add a .proto file in each configured module's included paths, then retry creation.";
        if (Files.exists(lake.resolve(WORKSPACE_FILE))) {
            throw new IOException("Lake creation cannot place a temporary proto for " + WORKSPACE_FILE
                    + ". Initialize a separate lake with the default layout, then copy your workspace and sources"
                    + " into it and run ./protolakew pin.");
        }
        Path configFile = lake.resolve(CONFIG_FILE);
        JsonNode config;
        try {
            config = parse(Files.readAllBytes(regularFile(configFile)));
        } catch (FormatException e) {
            throw new IOException("Correct buf.yaml before lake creation: " + e.getMessage(), e);
        } catch (IOException e) {
            throw new IOException("Could not read " + configFile + " (" + e + "). Supply a readable buf.yaml"
                    + " or a link to one and retry creation.", e);
        }
        if (config == null) {
            return List.of(lake);
        }
        JsonNode modules = config.path("modules");
        JsonNode build = config.path("build");
        boolean templateLayout = modules.isMissingNode() && "v1".equals(config.path("version").textValue())
                && templateExcludes(build.path("excludes"));
        if (build.has("roots") || (build.has("excludes") && !templateLayout)) {
            return List.of();
        }
        if (modules.isMissingNode()) {
            return List.of(lake);
        }
        if (!modules.isArray() || modules.isEmpty()) {
            throw new IOException("Expected a nonempty modules list in buf.yaml. Correct the module paths and retry.");
        }
        List<Path> roots = new ArrayList<>();
        for (JsonNode module : modules) {
            if (module.has("includes") || module.has("excludes")) {
                return List.of();
            }
            String path = module.path("path").asText("");
            Path root = lake.resolve(path).normalize();
            if (path.isBlank() || !root.startsWith(lake) || !Files.isDirectory(root)
                    || !root.toRealPath().startsWith(lake)) {
                throw new IOException("Cannot place a temporary proto in buf.yaml module path "
                        + printable(path) + ". Supply an existing module directory within the lake." + remedy);
            }
            roots.add(root);
        }
        return roots;
    }

    // The v1 template excludes only siblings of the temporary proto placed at the lake root.
    private static boolean templateExcludes(JsonNode excludes) {
        if (!excludes.isArray()) {
            return false;
        }
        for (JsonNode entry : excludes) {
            if (!entry.isTextual() || !Set.of("google/", "bazel-*", ".bazel/").contains(entry.textValue())) {
                return false;
            }
        }
        return true;
    }

    /** Whether content parses as a buf.lock the check reads (v1 or v2), whatever it pins. */
    public static boolean isLock(byte[] content) {
        try {
            lockedModules(content);
            return true;
        } catch (FormatException e) {
            return false;
        }
    }

    /** Plain module names on success, or the problem that prevents the check from completing. */
    private record Inspection(Set<String> deps, Problem problem) {}

    private static Inspection inspect(Path lake, Consumer<String> notice) {
        Set<String> references;
        try {
            references = declaredReferences(parse(Files.readAllBytes(regularFile(lake.resolve(CONFIG_FILE)))));
        } catch (FormatException e) {
            return refused(CONFIG_FILE, "buf.yaml could not be parsed (" + e.getMessage() + ")");
        } catch (IOException e) {
            return refused(CONFIG_FILE, "buf.yaml could not be read (" + e
                    + "); supply a readable buf.yaml or a link to one");
        }
        Set<String> deps = new LinkedHashSet<>();
        for (String reference : references) {
            Matcher plain = PLAIN_REFERENCE.matcher(reference);
            if (plain.matches()) {
                deps.add(plain.group(1));
            } else {
                notice.accept("protolake did not check buf.yaml dependency " + printable(reference) + " against buf.lock.");
            }
        }
        byte[] content;
        try {
            Path lock = regularFile(lake.resolve(LOCK_FILE));
            if (deps.isEmpty()) {
                return new Inspection(deps, null);
            }
            content = Files.readAllBytes(lock);
        } catch (NoSuchFileException e) {
            return deps.isEmpty() ? new Inspection(deps, null)
                    : refused(LOCK_FILE, "buf.lock is missing, and buf.yaml declares " + names(deps));
        } catch (IOException e) {
            String cause = "buf.lock could not be read (" + e + ")";
            if (references.isEmpty()) {
                return new Inspection(deps, new Problem(LOCK_FILE, cause, false));
            }
            return refused(LOCK_FILE, cause + "; make it a readable file or remove it");
        }
        Set<String> locked;
        try {
            locked = lockedModules(content);
        } catch (FormatException e) {
            return refused(LOCK_FILE, "buf.lock could not be parsed (" + e.getMessage() + ")");
        }
        List<String> missing = deps.stream().filter(dep -> !locked.contains(dep)).toList();
        if (missing.isEmpty()) {
            return new Inspection(deps, null);
        }
        return refused(LOCK_FILE, "buf.lock does not pin " + names(missing) + ", which buf.yaml declares");
    }

    private static Path regularFile(Path file) throws IOException {
        try {
            if (!Files.readAttributes(file, BasicFileAttributes.class).isRegularFile()) {
                throw new IOException("expected a regular file or a link to one");
            }
        } catch (NoSuchFileException e) {
            if (Files.isSymbolicLink(file)) {
                throw new IOException("dangling symbolic link to " + Files.readSymbolicLink(file), e);
            }
            throw e;
        }
        return file;
    }

    private static Inspection refused(String file, String cause) {
        return new Inspection(Set.of(), new Problem(file, cause));
    }

    /** The distinct dependency strings as decoded from buf.yaml, in declaration order. */
    private static Set<String> declaredReferences(JsonNode root) throws FormatException {
        Set<String> deps = new LinkedHashSet<>();
        List<JsonNode> entries = list(root, "deps");
        for (int i = 0; i < entries.size(); i++) {
            JsonNode dep = entries.get(i);
            if (!dep.isTextual()) {
                throw new FormatException("deps entry " + (i + 1) + " is " + describe(dep) + ", not a module name");
            }
            deps.add(dep.textValue());
        }
        return deps;
    }

    /** The module names a buf.lock pins. */
    private static Set<String> lockedModules(byte[] content) throws FormatException {
        JsonNode root = parse(content);
        if (root == null) {
            throw new FormatException("it is empty");
        }
        if (!root.isObject()) {
            throw new FormatException("its top level is " + describe(root) + ", not a mapping");
        }
        JsonNode version = root.get("version");
        boolean v1 = version != null && "v1".equals(version.textValue());
        if (!v1 && (version == null || !"v2".equals(version.textValue()))) {
            throw new FormatException((version == null ? "it has no version" : "its version is " + describe(version))
                    + ", and protolake reads v1 and v2 locks");
        }
        Set<String> modules = new LinkedHashSet<>();
        List<JsonNode> entries = list(root, "deps");
        for (int i = 0; i < entries.size(); i++) {
            JsonNode entry = entries.get(i);
            if (!entry.isObject()) {
                throw new FormatException("deps entry " + (i + 1) + " is " + describe(entry) + ", not a mapping");
            }
            List<String> parts = new ArrayList<>();
            for (String key : v1 ? List.of("remote", "owner", "repository") : List.of("name")) {
                JsonNode part = entry.get(key);
                if (part == null || !part.isTextual()) {
                    throw new FormatException("deps entry " + (i + 1) + " has no " + key + " string");
                }
                parts.add(part.textValue());
            }
            modules.add(String.join("/", parts));
        }
        return modules;
    }

    /** A document's list at key: none when the document is empty, or the key is absent or null. */
    private static List<JsonNode> list(JsonNode root, String key) throws FormatException {
        if (root == null) {
            return List.of();
        }
        if (!root.isObject()) {
            throw new FormatException("its top level is " + describe(root) + ", not a mapping");
        }
        JsonNode value = root.get(key);
        if (value == null || value.isNull()) {
            return List.of();
        }
        if (!value.isArray()) {
            throw new FormatException(key + " is " + describe(value) + ", not a list");
        }
        List<JsonNode> items = new ArrayList<>();
        value.forEach(items::add);
        return items;
    }

    /** The YAML document in content, or null when it holds none (an empty file, or only comments). */
    private static JsonNode parse(byte[] content) throws FormatException {
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(content)).toString();
        } catch (CharacterCodingException e) {
            throw new FormatException("it is not UTF-8: " + e);
        }
        JsonNode root;
        try {
            refuseAliasesAndMerges(text);
            root = YAML.readTree(text);
        } catch (JsonProcessingException e) {
            throw new FormatException(at(e.getLocation()) + oneLine(e.getOriginalMessage()));
        } catch (IOException | RuntimeException e) {
            throw new FormatException(oneLine(String.valueOf(e)));
        }
        return root == null || root.isMissingNode() || root.isNull() ? null : root;
    }

    /**
     * Jackson reads a YAML alias as its anchor's name, and a merge key as an
     * ordinary key, where buf's decoder resolves both: either could hide or
     * invent a dep, so both are refused.
     */
    private static void refuseAliasesAndMerges(String text) throws IOException, FormatException {
        try (JsonParser tokens = YAML.getFactory().createParser(text)) {
            for (JsonToken token = tokens.nextToken(); token != null; token = tokens.nextToken()) {
                if (((YAMLParser) tokens).isCurrentAlias()) {
                    throw new FormatException(at(tokens.currentTokenLocation()) + "a YAML alias (*"
                            + printable(tokens.getText()) + "), which protolake does not resolve");
                }
                if (token == JsonToken.FIELD_NAME && "<<".equals(tokens.currentName())) {
                    throw new FormatException(at(tokens.currentTokenLocation())
                            + "a YAML merge key (<<), which protolake does not resolve");
                }
            }
        }
    }

    private static String at(com.fasterxml.jackson.core.JsonLocation location) {
        return location == null ? "" : "line " + location.getLineNr() + ", column " + location.getColumnNr() + ": ";
    }

    private static String describe(JsonNode node) {
        return switch (node.getNodeType()) {
            case OBJECT -> "a mapping";
            case ARRAY -> "a list";
            case NULL -> "null";
            default -> "the " + node.getNodeType().name().toLowerCase(Locale.ROOT) + " " + printable(node.asText());
        };
    }

    private static String names(Iterable<String> modules) {
        List<String> printed = new ArrayList<>();
        modules.forEach(module -> printed.add(printable(module)));
        return String.join(", ", printed);
    }

    /**
     * A value as a person can read it: as it is when every character shows as
     * itself, otherwise quoted with each control, format, separator or lone
     * surrogate character escaped, so an invisible one cannot make two
     * different names look alike.
     */
    static String printable(String value) {
        StringBuilder out = new StringBuilder();
        boolean plain = !value.isEmpty();
        for (int i = 0; i < value.length(); ) {
            int c = value.codePointAt(i);
            i += Character.charCount(c);
            int type = Character.getType(c);
            boolean hidden = c == ' ' || type == Character.CONTROL || type == Character.FORMAT
                    || type == Character.SPACE_SEPARATOR || type == Character.LINE_SEPARATOR
                    || type == Character.PARAGRAPH_SEPARATOR || type == Character.SURROGATE
                    || type == Character.PRIVATE_USE || type == Character.UNASSIGNED;
            if (hidden && c != ' ') {
                out.append(String.format("\\u%04x", c));
            } else if (c == '"' || c == '\\') {
                out.append('\\').appendCodePoint(c);
            } else {
                out.appendCodePoint(c);
            }
            plain &= !hidden && c != '"' && c != '\\';
        }
        return plain ? out.toString() : "\"" + out + "\"";
    }

    private static String oneLine(String message) {
        return message == null ? "" : message.replaceAll("\\s+", " ").trim();
    }

    /** A buf.yaml or buf.lock whose content is not what the check reads. */
    private static final class FormatException extends Exception {
        FormatException(String message) {
            super(message, null, false, false);
        }
    }
}
