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

/**
 * A lake's buf.lock, which pins the commit each buf.yaml dep resolves to.
 * Validation builds against the lock as written and refuses, before buf
 * runs, a lock missing a declared module name ({@link #check}). Only lake
 * creation and {@code ./protolakew pin} rewrite the lock ({@link #update}).
 *
 * <p>The check reads the lake root's buf.yaml, v1 or v2, whose {@code deps}
 * list module names, {@code <remote>/<owner>/<repository>}, each with an
 * optional {@code :<ref>}; and its buf.lock, v1 (each {@code deps} entry
 * names its module by {@code remote}, {@code owner} and {@code repository})
 * or v2 (by {@code name}). The check looks for the module name before any
 * {@code :} in the lock entries. Buf checks the module configuration and
 * lock format when it runs. This preflight has the following limits:
 * <ul>
 *   <li>each direct dep needs a matching lock entry, even when no proto imports it.
 *       Buf 1.56 can build a module with unused deps and no lock. Transitive entries
 *       are buf dep update's to write;</li>
 *   <li>a dep's {@code :<ref>} is not compared with its locked commit;</li>
 *   <li>names are case-sensitive. The check trims Unicode White_Space from both ends of a
 *       declared reference before removing its ref. A leading U+200B or U+FEFF in the
 *       registry hostname is refused. Lock names are compared as written;</li>
 *   <li>module names in lock entries must be strings. For example, buf accepts an
 *       unquoted numeric repository such as {@code 123};</li>
 *   <li>the check compares names only. Buf rejects a v1 lock entry missing its commit,
 *       a v1/v2 version mismatch between the two files, a repeated dep in buf.yaml,
 *       and a buf.yaml missing its version (including an empty file). These can pass this check;</li>
 *   <li>a buf.lock of another version (buf's older v1beta1, or none) is refused as unparseable;</li>
 *   <li>a YAML alias, a merge key ({@code <<}) or a second document is refused;</li>
 *   <li>a buf.yaml with no deps needs no lock for this check. Buf still reads an existing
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
            + " checks only that the root's " + LOCK_FILE + " pins every dep in the root's " + CONFIG_FILE;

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
                return cause + ". protolake reads buf.yaml's deps to check that buf.lock pins each one:"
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
     * @return the module names buf.yaml declares as deps, each of which the
     *         lock now pins; empty when it declares none
     * @throws IOException when the update fails, or the lock it leaves does not pin every dep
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
        Inspection read = inspect(lake);
        if (read.problem() != null) {
            throw new IOException("buf dep update exited 0, but " + read.problem().cause());
        }
        return read.deps();
    }

    /**
     * Whether the lake root's buf.lock pins every dep its buf.yaml declares:
     * empty when it does. With no declared deps a missing lock passes, and a
     * present lock must resolve to a regular file. Buf checks its contents.
     */
    public static Optional<Problem> check(Path lake) {
        return Optional.ofNullable(inspect(lake).problem());
    }

    /**
     * Finds module directories that can hold the temporary inputs for the first lock.
     * A configuration that restricts input paths needs its own sources for the update.
     */
    public static List<Path> firstLockModuleRoots(Path lake) throws IOException {
        lake = lake.toRealPath();
        String remedy = " Add a .proto file in each configured module's included paths, then retry creation.";
        if (Files.exists(lake.resolve(WORKSPACE_FILE))) {
            throw new IOException("Lake creation cannot place a temporary proto for " + WORKSPACE_FILE
                    + ". Initialize a separate lake with the default layout, then copy your workspace and sources"
                    + " into it and run ./protolakew pin.");
        }
        JsonNode config;
        try {
            config = parse(Files.readAllBytes(regularFile(lake.resolve(CONFIG_FILE))));
        } catch (FormatException e) {
            throw new IOException("Correct buf.yaml before lake creation: " + e.getMessage(), e);
        }
        if (config == null) {
            return List.of(lake);
        }
        JsonNode modules = config.path("modules");
        if (config.path("build").has("roots") || config.path("build").has("excludes")) {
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

    /** Whether content parses as a buf.lock the check reads (v1 or v2), whatever it pins. */
    public static boolean isLock(byte[] content) {
        try {
            lockedModules(content);
            return true;
        } catch (FormatException e) {
            return false;
        }
    }

    /** buf.yaml's deps, and the problem when there is one (then the deps are not all known). */
    private record Inspection(Set<String> deps, Problem problem) {}

    private static Inspection inspect(Path lake) {
        Set<String> deps;
        try {
            deps = declaredDeps(parse(Files.readAllBytes(regularFile(lake.resolve(CONFIG_FILE)))));
        } catch (FormatException e) {
            return refused(CONFIG_FILE, "buf.yaml could not be parsed (" + e.getMessage() + ")");
        } catch (IOException e) {
            return refused(CONFIG_FILE, "buf.yaml could not be read (" + e
                    + "); supply a readable buf.yaml or a link to one");
        }
        for (String module : deps) {
            if (module.startsWith("\u200b") || module.startsWith("\ufeff")) {
                String escaped = String.format("\\u%04x", (int) module.charAt(0));
                return refused(CONFIG_FILE, printable(module) + " has an invalid registry hostname: remove "
                        + escaped + " from the beginning of the hostname in buf.yaml");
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
            if (deps.isEmpty()) {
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

    /** buf.yaml's deps by module name, each without its {@code :<ref>}. */
    private static Set<String> declaredDeps(JsonNode root) throws FormatException {
        Set<String> deps = new LinkedHashSet<>();
        List<JsonNode> entries = list(root, "deps");
        for (int i = 0; i < entries.size(); i++) {
            JsonNode dep = entries.get(i);
            if (!dep.isTextual()) {
                throw new FormatException("deps entry " + (i + 1) + " is " + describe(dep) + ", not a module name");
            }
            String module = trimReference(dep.textValue());
            int ref = module.indexOf(':');
            deps.add(ref < 0 ? module : module.substring(0, ref));
        }
        return deps;
    }

    private static String trimReference(String reference) {
        int start = 0;
        int end = reference.length();
        while (start < end && isReferenceSpace(reference.charAt(start))) {
            start++;
        }
        while (end > start && isReferenceSpace(reference.charAt(end - 1))) {
            end--;
        }
        return reference.substring(start, end);
    }

    private static boolean isReferenceSpace(char c) {
        return Character.isSpaceChar(c) || (c >= '\t' && c <= '\r') || c == '\u0085';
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
