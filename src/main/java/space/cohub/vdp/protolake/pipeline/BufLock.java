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
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * A lake's buf.lock, which pins the commit each buf.yaml dep resolves to.
 * Validation uses the lock as written. Only lake creation and
 * {@code ./protolakew pin} rewrite it ({@link #update}).
 *
 * <p>Buf checks the contents of a present lock during validation.
 */
@ApplicationScoped
public class BufLock {

    public static final String LOCK_FILE = "buf.lock";

    static final String CONFIG_FILE = "buf.yaml";

    static final String WORKSPACE_FILE = "buf.work.yaml";

    static final String WORKSPACE_WARNING = "The lake root holds " + WORKSPACE_FILE + ", a buf workspace."
            + " Protolake checks for a missing lock only at the lake root.";

    // A repeated key and a second document are refused, never read as one of their values.
    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory())
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    @Inject
    BufCommand bufCommand;

    @Inject
    CohubApiModule cohubApiModule;

    /** Buf can compile with unused deps when the lock is absent, so validation checks for that case first. */
    static boolean missingRequiredLock(Path lake) {
        if (!Files.notExists(lake.resolve(LOCK_FILE), LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        Path config = lake.resolve(CONFIG_FILE);
        if (Files.isRegularFile(config)) {
            try {
                JsonNode root = YAML.readTree(config.toFile());
                JsonNode deps = root == null ? null : root.path("deps");
                return deps != null && deps.isArray() && !deps.isEmpty();
            } catch (IOException | RuntimeException ignored) {
                // Let buf diagnose a configuration we could not read.
            }
        }
        return false;
    }

    /**
     * Rewrites the lake's buf.lock with buf dep update, which resolves each
     * buf.yaml dep, at its {@code :<ref>} or else its newest commit, from its
     * registry (buf.build for protolake's defaults).
     * buf dep update builds the lake, so a lake that imports a provided proto
     * it does not hold is updated in a ProvidedProtoOverlay copy and the lock
     * written back ({@link ProvidedProtoOverlay#copyLockBack()}).
     *
     * @throws IOException when the update or copy-back fails
     */
    public void update(Path lake) throws IOException {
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
    }

    /**
     * Finds module directories that can hold the temporary inputs for the first lock.
     * Unrecognized input restrictions leave the choice of sources to the lake.
     */
    public static List<Path> firstLockModuleRoots(Path lake) throws IOException {
        lake = lake.toRealPath();
        String remedy = " Add a .proto file in each configured module's included paths, then retry creation.";
        if (Files.exists(lake.resolve(WORKSPACE_FILE))) {
            throw new FirstLockRefusal("Lake creation cannot place a temporary proto for " + WORKSPACE_FILE
                    + ". Initialize a separate lake with the default layout, then copy your workspace and sources"
                    + " into it and run ./protolakew pin.");
        }
        Path configFile = lake.resolve(CONFIG_FILE);
        JsonNode config;
        try {
            config = parse(Files.readAllBytes(regularFile(configFile)));
        } catch (FormatException e) {
            throw new FirstLockRefusal("Correct buf.yaml before lake creation: " + e.getMessage(), e);
        } catch (IOException e) {
            throw new FirstLockRefusal("Could not read " + configFile + " (" + e + "). Supply a readable buf.yaml"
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
            throw new FirstLockRefusal("Expected a nonempty modules list in buf.yaml. Correct the module paths and retry.");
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
                throw new FirstLockRefusal("Cannot place a temporary proto in buf.yaml module path "
                        + printable(path) + ". Supply an existing module directory within the lake." + remedy);
            }
            roots.add(root);
        }
        return roots;
    }

    /** The supplied workspace or buf.yaml prevents creation of the first lock. */
    public static final class FirstLockRefusal extends IOException {
        private FirstLockRefusal(String message) {
            super(message);
        }

        private FirstLockRefusal(String message, Exception cause) {
            super(message, cause);
        }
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

    /** Whether content parses as a v1 or v2 lock that pin can keep for the update. */
    public static boolean isLock(byte[] content) {
        try {
            checkLockFormat(content);
            return true;
        } catch (FormatException e) {
            return false;
        }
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

    private static void checkLockFormat(byte[] content) throws FormatException {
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
        List<JsonNode> entries = list(root, "deps");
        for (int i = 0; i < entries.size(); i++) {
            JsonNode entry = entries.get(i);
            if (!entry.isObject()) {
                throw new FormatException("deps entry " + (i + 1) + " is " + describe(entry) + ", not a mapping");
            }
            for (String key : v1 ? List.of("remote", "owner", "repository") : List.of("name")) {
                JsonNode part = entry.get(key);
                if (part == null || !part.isTextual()) {
                    throw new FormatException("deps entry " + (i + 1) + " has no " + key + " string");
                }
            }
        }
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

    private static String printable(String value) {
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
