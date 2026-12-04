package space.cohub.vdp.protolake.initializer;

import space.cohub.vdp.protolake.pipeline.BufLock;
import space.cohub.vdp.protolake.util.LakeUtil;
import space.cohub.vdp.protolake.util.git.GitCommand;
import space.cohub.vdp.protolake.util.template.TemplateEngine;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;
import protolake.v1.Lake;
import protolake.v1.LakeConfig;

import java.io.Closeable;
import java.io.IOException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Creates a lake and commits its initial workspace and first buf.lock.
 * An existing folder may supply proto sources and a buf.yaml.
 */
@ApplicationScoped
public class LakeInitializer {
    private static final Logger LOG = Logger.getLogger(LakeInitializer.class);
    private static final String FIRST_LOCK_PROTO = "protolake_init_input.proto";
    static final List<String> CREATION_DIRECTORIES = List.of("bundles", "common");
    static final List<String> CREATION_OUTPUTS = List.of("lake.yaml", ".git", "README.md", "buf.lock");
    static final List<String> WORKSPACE_OUTPUTS = List.of("MODULE.bazel", "BUILD.bazel",
            ".bazelrc.remote-cache", "package.json", "pnpm-lock.yaml", "protolakew",
            "release-please-config.json",
            "tools/BUILD.bazel", "tools/api_specs.bzl", "tools/proto_bundle.bzl", "tools/es_proto.bzl",
            "tools/protoc-gen-es-wrapper_generated.sh", "tools/pkg_editor_generated.py", "tools/gazelle_wrapper_generated.py",
            "tools/check_lockfile_generated.py", "tools/api_specs/api_specs_generated.py",
            "tools/api_specs/asyncapi_generated.py", "tools/api_specs/protodesc_generated.py",
            "tools/bundler/jar_bundler_generated.py", "tools/bundler/wheel_builder_generated.py",
            "tools/bundler/npm_bundler_generated.py", "tools/bundler/api_spec_files_generated.py",
            "tools/publish/pom_generator_generated.py", "tools/publish/pypi_publisher_generated.py",
            "tools/publish/npm_publisher_generated.py", "tools/publish/proto_loader_publisher_generated.py",
            "tools/publish/publisher_utils_generated.py");
    // The workspace keeps each seed when its path resolves to an existing entry.
    static final List<String> SEEDED_OUTPUTS = List.of("buf.yaml", ".bazelrc", "buf.gen.yaml", ".release-please-manifest.json",
            ".github/workflows/release.yml", ".github/workflows/publish-bundle.yml", ".github/workflows/pr-title-lint.yml");

    @ConfigProperty(name = "protolake.storage.base-path", defaultValue = "/var/protolake/lakes")
    String basePath;

    @ConfigProperty(name = "protolake.git.user.name", defaultValue = "ProtoLake")
    String gitUserName;

    @ConfigProperty(name = "protolake.git.user.email", defaultValue = "protolake@localhost")
    String gitUserEmail;

    @Inject
    GitCommand gitCommand;

    @Inject
    TemplateEngine templateEngine;

    @Inject
    WorkspaceInitializer workspaceInitializer;

    @Inject
    BufLock bufLock;

    public String getBasePath() {
        return basePath;
    }

    /**
     * Returns the initialized lake, including its requested prefix.
     * @throws CreationConflict if an existing entry blocks creation
     * @throws ReservationConflict if lake.yaml appears after the destination check
     * @throws IOException if creation fails, with the rollback account when creation has started
     */
    public Lake initializeLake(String name, String displayName, String description,
                             LakeConfig config, String lakePrefix)
            throws IOException {
        LOG.infof("Initializing lake: %s", name);
        
        // Validate lake name for proto compatibility
        validateLakeName(name);

        // Build lake proto first to calculate the path
        Lake.Builder lakeBuilder = Lake.newBuilder()
            .setName(LakeUtil.toResourceName(name))
            .setDisplayName(displayName != null ? displayName : name)
            .setDescription(description != null ? description : "")
            .setCreateTime(LakeUtil.toProtoTimestamp(Instant.now()))
            .setUpdateTime(LakeUtil.toProtoTimestamp(Instant.now()));
        
        // Set lake prefix if provided
        if (lakePrefix != null && !lakePrefix.isEmpty()) {
            lakeBuilder.setLakePrefix(lakePrefix);
        }
        
        // Set config (without local_path)
        if (config != null) {
            lakeBuilder.setConfig(config);
        } else {
            lakeBuilder.setConfig(LakeConfig.getDefaultInstance());
        }
        
        Lake lake = lakeBuilder.build();

        Path lakePath = LakeUtil.getLocalPath(lake, basePath);

        Creation creation = new Creation(lakePath);
        List<Path> roots = creation.checkDestination();
        boolean creatingBufConfig = attributes(lakePath.resolve("buf.yaml")) == null;
        try {
            creation.ensureDirectory(lakePath);
            // Two callers can pass preflight together. Only one can reserve lake.yaml.
            beforeLakeReservation(lakePath);
            try {
                creation.reserve("lake.yaml");
            } catch (FileAlreadyExistsException e) {
                StringBuilder account = new StringBuilder("Cannot reserve ").append(e.getFile())
                        .append(" because it already exists.");
                creation.rollback(account, this::deleteCreatedEntry);
                throw new ReservationConflict(account.toString(), e);
            }
            generateLakeYaml(lake);
            for (String directory : CREATION_DIRECTORIES) {
                creation.ensureDirectory(lakePath.resolve(directory));
            }
            try (var record = creation.observeWorkspace()) {
                workspaceInitializer.initializeWorkspace(lake);
            }
            creation.reserve("README.md");
            templateEngine.renderToFile("lake-readme.md.tmpl", Map.of("lakeName", name), lakePath.resolve("README.md"));

            writeFirstBufLock(creation, creatingBufConfig, roots);

            // A failed render or registry read needs no Git cleanup. Reserve .git exclusively
            // before handing it to Git, whose internal files are outside our output list.
            creation.record(Files.createDirectory(lakePath.resolve(".git")));
            gitCommand.init(lakePath);
            gitCommand.config(lakePath, "user.name", gitUserName);
            gitCommand.config(lakePath, "user.email", gitUserEmail);
            gitCommand.addAll(lakePath);
            gitCommand.commit(lakePath, "Initialize ProtoLake: " + name);
            LOG.infof("Successfully initialized lake: %s at %s", name, lakePath);
            return lake;
        } catch (ReservationConflict e) {
            throw e;
        } catch (Exception e) {
            LOG.errorf(e, "Failed to initialize lake: %s", name);
            StringBuilder account = new StringBuilder("Failed to initialize lake: ").append(e.getMessage());
            for (Throwable cleanup : e.getSuppressed()) {
                account.append("\nCleanup failed: ").append(cleanup.getMessage());
            }
            creation.rollback(account, this::deleteCreatedEntry);
            creation.appendRetryAdvice(account);
            throw new IOException(account.toString(), e);
        }
    }

    void beforeLakeReservation(Path lake) throws IOException {
    }

    /** Another creation may have reserved lake.yaml after preflight. */
    public static final class ReservationConflict extends IOException {
        private ReservationConflict(String account, FileAlreadyExistsException cause) {
            super(account + "\nAnother creation may be running in this folder. Wait for it to finish."
                    + " If it succeeded, use that lake."
                    + " If it failed, follow its account for any remaining entries, then retry creation.", cause);
        }
    }

    /** A caller can retry creation after clearing the conflicting entries. */
    public static final class CreationConflict extends IOException {
        private final Set<Path> entries;

        CreationConflict(Path lake, Set<Path> entries) {
            super("Cannot create lake at " + lake + ". These entries are in the way: " + entries
                    + ". An interrupted init or a DeleteLake that kept files can leave these entries."
                    + " If creation is still running, wait for it to finish."
                    + " Move the named entries aside, then run init or CreateLake again."
                    + " Or copy your proto sources and buf.yaml, if present, into an empty lake folder"
                    + " and create there.");
            this.entries = entries;
        }
    }

    private static BasicFileAttributes attributes(Path path) throws IOException {
        try {
            return Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException e) {
            return null;
        }
    }

    @FunctionalInterface
    private interface DeleteEntry {
        void delete(Path entry) throws IOException;
    }

    void deleteCreatedEntry(Path entry) throws IOException {
        Files.delete(entry);
    }

    private static final class Creation {
        final Path lake;
        final Set<Path> workspaceDirectories = new LinkedHashSet<>();
        final Map<Path, BasicFileAttributes> created = new LinkedHashMap<>();
        final List<Path> removed = new ArrayList<>();

        Creation(Path lake) {
            this.lake = lake;
            for (String name : workspaceNames()) {
                Path parent = Path.of(name).getParent();
                if (parent != null) {
                    Path directory = lake;
                    for (Path part : parent) {
                        directory = directory.resolve(part);
                        workspaceDirectories.add(directory);
                    }
                }
            }
        }

        private static List<String> workspaceNames() {
            List<String> names = new ArrayList<>(WORKSPACE_OUTPUTS);
            names.addAll(SEEDED_OUTPUTS);
            return names;
        }

        List<Path> checkDestination() throws IOException {
            Set<Path> conflicts = new LinkedHashSet<>();
            Set<Path> blocked = new LinkedHashSet<>();
            var root = attributes(lake);
            if (root == null) {
                return List.of(lake);
            }
            if (!root.isDirectory() || !Files.isExecutable(lake)) {
                throw new CreationConflict(lake, Set.of(lake));
            }
            Set<Path> directories = new LinkedHashSet<>(workspaceDirectories);
            CREATION_DIRECTORIES.forEach(name -> directories.add(lake.resolve(name)));
            for (Path directory : directories) {
                if (blocked.contains(directory.getParent())) {
                    blocked.add(directory);
                    continue;
                }
                var attr = attributes(directory);
                if (attr != null && (!attr.isDirectory() || !Files.isExecutable(directory))) {
                    conflicts.add(directory);
                    blocked.add(directory);
                }
            }
            List<String> names = new ArrayList<>(CREATION_OUTPUTS);
            names.addAll(workspaceNames());
            for (String name : names) {
                Path path = lake.resolve(name);
                if (blocked.contains(path.getParent())) {
                    continue;
                }
                var attr = attributes(path);
                if (attr != null && (!SEEDED_OUTPUTS.contains(name) || !Files.exists(path))) {
                    conflicts.add(path);
                }
            }
            Set<Path> roots = new LinkedHashSet<>();
            try {
                if (attributes(lake.resolve("buf.yaml")) == null) {
                    roots.add(lake);
                } else {
                    for (Path module : BufLock.firstLockModuleRoots(lake)) {
                        roots.add(module.toRealPath());
                    }
                }
            } catch (BufLock.FirstLockRefusal e) {
                // Report existing output conflicts first, even when the module config also needs repair.
                if (conflicts.isEmpty()) {
                    throw e;
                }
            }
            for (Path module : roots) {
                Path proto = module.resolve(FIRST_LOCK_PROTO);
                if (attributes(proto) != null) {
                    conflicts.add(proto);
                }
            }
            if (!conflicts.isEmpty()) {
                throw new CreationConflict(lake, conflicts);
            }
            return List.copyOf(roots);
        }

        void ensureDirectory(Path directory) throws IOException {
            if (Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
                return;
            }
            // A configured storage base can itself be reached through a symlink.
            if (directory.getParent() != null && !Files.isDirectory(directory.getParent())) {
                ensureDirectory(directory.getParent());
            }
            try {
                Files.createDirectory(directory);
            } catch (FileAlreadyExistsException e) {
                if (Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
                    return;
                }
                throw e;
            }
            record(directory);
        }

        void reserve(String name) throws IOException {
            Path file = lake.resolve(name);
            record(Files.createFile(file));
        }

        private void record(Path path) throws IOException {
            var attr = attributes(path);
            if (attr != null) {
                created.put(path, attr);
            }
        }

        Closeable observeWorkspace() throws IOException {
            List<Path> absent = new ArrayList<>();
            for (Path directory : workspaceDirectories) {
                var attr = attributes(directory);
                if (attr == null) {
                    absent.add(directory);
                } else if (!attr.isDirectory()) {
                    throw new FileAlreadyExistsException(directory.toString());
                }
            }
            for (String name : workspaceNames()) {
                Path path = lake.resolve(name);
                if (attributes(path) == null) {
                    absent.add(path);
                } else if (!SEEDED_OUTPUTS.contains(name) || !Files.exists(path)) {
                    throw new FileAlreadyExistsException(path.toString());
                }
            }
            return () -> {
                IOException failure = null;
                for (Path path : absent) {
                    try {
                        record(path);
                    } catch (IOException e) {
                        if (failure == null) {
                            failure = e;
                        } else {
                            failure.addSuppressed(e);
                        }
                    }
                }
                if (failure != null) {
                    throw failure;
                }
            };
        }

        Closeable observeLock() throws IOException {
            Path lock = lake.resolve("buf.lock");
            if (attributes(lock) != null) {
                throw new FileAlreadyExistsException(lock.toString());
            }
            return () -> record(lock);
        }

        private static boolean sameEntry(BasicFileAttributes before, BasicFileAttributes now) {
            // creationTime can report the modification time, which our own writes change.
            return before != null && before.fileKey() != null && before.fileKey().equals(now.fileKey())
                    && before.isDirectory() == now.isDirectory()
                    && before.isRegularFile() == now.isRegularFile()
                    && before.isSymbolicLink() == now.isSymbolicLink();
        }

        // An edit in place keeps the file key and kind. A same-kind replacement can also match
        // if the filesystem reuses the key. Both can be removed, as can an expected output
        // another writer supplies during the renderer or buf call.
        // Even inside .git, the final listing is for reporting. Unrecorded children stay.
        void rollback(StringBuilder account, DeleteEntry deletion) {
            List<Path> paths = new ArrayList<>(created.keySet());
            paths.sort(Comparator.comparing((Path p) -> created.get(p).isDirectory())
                    .thenComparing(Comparator.comparingInt(Path::getNameCount).reversed()));
            Map<Path, String> left = new LinkedHashMap<>();
            for (Path path : paths) {
                try {
                    Path parent = path.getParent();
                    while (parent != null && parent.startsWith(lake)) {
                        if (!Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)) {
                            throw new IOException("parent directory changed: " + parent);
                        }
                        parent = parent.getParent();
                    }
                    var current = attributes(path);
                    if (current == null) {
                        continue;
                    }
                    if (!sameEntry(created.get(path), current)) {
                        left.put(path, "identity changed or could not be verified");
                        continue;
                    }
                    deletion.delete(path);
                    removed.add(path);
                } catch (DirectoryNotEmptyException e) {
                    left.put(path, "directory is not empty");
                } catch (IOException | RuntimeException e) {
                    left.put(path, "could not delete: " + e);
                }
            }
            account.append("\nRemoved: ").append(removed);
            Set<Path> unrecorded = new LinkedHashSet<>();
            try {
                if (attributes(lake) != null) {
                    Files.walkFileTree(lake, new SimpleFileVisitor<>() {
                        @Override
                        public FileVisitResult preVisitDirectory(Path path, BasicFileAttributes attr) {
                            if (!left.containsKey(path)) {
                                unrecorded.add(path);
                            }
                            return FileVisitResult.CONTINUE;
                        }

                        @Override
                        public FileVisitResult visitFile(Path path, BasicFileAttributes attr) {
                            if (!left.containsKey(path)) {
                                unrecorded.add(path);
                            }
                            return FileVisitResult.CONTINUE;
                        }

                        @Override
                        public FileVisitResult visitFileFailed(Path path, IOException e) {
                            left.putIfAbsent(path, "could not inspect: " + e);
                            return FileVisitResult.CONTINUE;
                        }

                        @Override
                        public FileVisitResult postVisitDirectory(Path path, IOException e) {
                            if (e != null) {
                                account.append("\nCould not finish listing ").append(path).append(": ").append(e);
                            }
                            return FileVisitResult.CONTINUE;
                        }
                    });
                }
            } catch (IOException | RuntimeException e) {
                account.append("\nCould not list remaining entries at ").append(lake).append(": ").append(e);
            }
            left.forEach((path, reason) -> account.append("\nLeft ").append(path).append(" (").append(reason).append(")."));
            if (!unrecorded.isEmpty()) {
                account.append("\nKept entries not recorded as created by this run: ").append(unrecorded);
            }
        }

        void appendRetryAdvice(StringBuilder account) {
            account.append("\nCorrect the cause above. ");
            try {
                checkDestination();
                account.append("Retry lake creation in the same place.");
            } catch (CreationConflict e) {
                account.append("Move these entries aside, then retry lake creation in the same place: ").append(e.entries);
            } catch (IOException | RuntimeException e) {
                account.append("Could not check the destination for retry: ").append(e.getMessage());
            }
        }
    }

    private void writeFirstBufLock(Creation creation, boolean creatingBufConfig, List<Path> roots) throws IOException {
        Path lake = creation.lake;
        List<Path> protos = new ArrayList<>();
        Exception failure = null;
        try {
            for (Path root : roots) {
                Path proto = root.resolve(FIRST_LOCK_PROTO);
                try (var writer = Files.newBufferedWriter(proto, java.nio.file.StandardOpenOption.CREATE_NEW)) {
                    creation.record(proto);
                    protos.add(proto);
                    String imports = creatingBufConfig
                            ? "import public \"google/api/annotations.proto\";\nimport public \"buf/validate/validate.proto\";\n"
                            : "";
                    writer.write("syntax = \"proto3\";\n" + imports);
                }
            }
            try (var record = creation.observeLock()) {
                try {
                    bufLock.update(lake);
                } catch (IOException e) {
                    String help = roots.isEmpty() ? " This buf.yaml restricts module inputs. For an empty module,"
                            + " add a .proto file under an included module path." : "";
                    throw new IOException("First buf.lock update failed. " + e + help
                            + "\nIf the registry was unavailable, restore access to the deps' registry"
                            + " (buf.build for the default deps).", e);
                }
            }
        } catch (IOException | RuntimeException e) {
            failure = e;
            throw e;
        } finally {
            IOException cleanup = null;
            for (Path proto : protos) {
                try {
                    var current = attributes(proto);
                    if (current == null || !Creation.sameEntry(creation.created.get(proto), current)) {
                        throw new IOException("temporary entry changed or disappeared");
                    }
                    deleteCreatedEntry(proto);
                    creation.created.remove(proto);
                    creation.removed.add(proto);
                } catch (IOException | RuntimeException e) {
                    IOException problem = new IOException("Could not remove temporary proto " + proto + ": " + e, e);
                    if (failure != null) {
                        failure.addSuppressed(problem);
                    } else if (cleanup == null) {
                        cleanup = problem;
                    } else {
                        cleanup.addSuppressed(problem);
                    }
                }
            }
            if (cleanup != null) {
                throw cleanup;
            }
        }
    }

    /**
     * Generates the lake.yaml configuration file.
     */
    private void generateLakeYaml(Lake lake) throws IOException {
        Map<String, Object> context = new HashMap<>();
        String lakeId = LakeUtil.extractLakeId(lake.getName());
        
        // Basic lake fields
        context.put("lakeId", lakeId);
        context.put("displayName", lake.getDisplayName());
        context.put("description", lake.getDescription());
        context.put("lakePrefix", lake.getLakePrefix());
        
        LakeConfig config = lake.getConfig();
        
        // MODULE.bazel configuration with defaults
        if (config.hasModuleBazel()) {
            context.put("protobufVersion", config.getModuleBazel().getProtobufVersion());
            context.put("grpcVersion", config.getModuleBazel().getGrpcVersion());
            context.put("rulesProtoGrpcVersion", config.getModuleBazel().getRulesProtoGrpcVersion());
        } else {
            // Defaults that match design doc
            context.put("protobufVersion", "31.1");
            context.put("grpcVersion", "1.64.0");
            context.put("rulesProtoGrpcVersion", "5.3.1");
        }
        
        // Language defaults
        if (config.hasLanguageDefaults()) {
            // Java defaults
            if (config.getLanguageDefaults().hasJava()) {
                var java = config.getLanguageDefaults().getJava();
                context.put("javaEnabled", java.getEnabled());
                context.put("javaGroupId", java.getGroupId());
                context.put("javaSourceVersion", java.getSourceVersion());
                context.put("javaTargetVersion", java.getTargetVersion());
                context.put("protobufJavaVersion", java.getProtobufJavaVersion());
                context.put("grpcJavaVersion", java.getGrpcJavaVersion());
                context.put("javaMultipleFiles", java.getJavaMultipleFiles());
                context.put("javaOuterClassnameSuffix", java.getJavaOuterClassnameSuffix());
            } else {
                setDefaultJavaConfig(context);
            }

            // Python defaults
            if (config.getLanguageDefaults().hasPython()) {
                var python = config.getLanguageDefaults().getPython();
                context.put("pythonEnabled", python.getEnabled());
                context.put("pythonPackagePrefix", python.getPackagePrefix());
                context.put("pythonVersion", python.getPythonVersion());
                context.put("pythonProtobufVersion", python.getProtobufVersion());
                context.put("pythonGrpcioVersion", python.getGrpcioVersion());
                context.put("pythonStubType", python.getStubType());
            } else {
                setDefaultPythonConfig(context);
            }

            // JavaScript defaults
            if (config.getLanguageDefaults().hasJavascript()) {
                var js = config.getLanguageDefaults().getJavascript();
                context.put("javascriptEnabled", js.getEnabled());
                context.put("javascriptPackageScope", js.getPackageScope());
                context.put("javascriptNodeVersion", js.getNodeVersion());
                context.put("bufbuildProtobufVersion", js.getBufbuildProtobufVersion());
                context.put("protocGenEsVersion", js.getProtocGenEsVersion());
                context.put("connectrpcConnectVersion", js.getConnectrpcConnectVersion());
                context.put("javascriptUseTypescript", js.getUseTypescript());
                context.put("javascriptModuleType", js.getModuleType());
            } else {
                setDefaultJavaScriptConfig(context);
            }

            // Go defaults
            if (config.getLanguageDefaults().hasGo()) {
                var go = config.getLanguageDefaults().getGo();
                context.put("goEnabled", go.getEnabled());
                context.put("goModulePrefix", go.getModulePrefix());
                context.put("goVersion", go.getGoVersion());
            } else {
                setDefaultGoConfig(context);
            }
        } else {
            // Set all language defaults
            setDefaultJavaConfig(context);
            setDefaultPythonConfig(context);
            setDefaultJavaScriptConfig(context);
            setDefaultGoConfig(context);
        }

        // Validation config
        if (config.hasValidation()) {
            context.put("bufConfigPath", config.getValidation().getBufConfigPath());
        } else {
            context.put("bufConfigPath", "./buf.yaml");
        }

        Path lakePath = LakeUtil.getLocalPath(lake, basePath);
        Path configPath = lakePath.resolve("lake.yaml");
        templateEngine.renderToFile("lake.yaml.tmpl", context, configPath);
    }
    
    private void setDefaultJavaConfig(Map<String, Object> context) {
        context.put("javaEnabled", true);
        context.put("javaGroupId", "com.example.proto");
        context.put("javaSourceVersion", "21");
        context.put("javaTargetVersion", "21");
        context.put("protobufJavaVersion", "4.31.1");
        context.put("grpcJavaVersion", "1.78.0");
        context.put("javaMultipleFiles", true);
        context.put("javaOuterClassnameSuffix", "Proto");
    }

    private void setDefaultPythonConfig(Map<String, Object> context) {
        context.put("pythonEnabled", true);
        context.put("pythonPackagePrefix", "example_proto");
        context.put("pythonVersion", ">=3.8,<4.0");
        context.put("pythonProtobufVersion", "5.27.0");
        context.put("pythonGrpcioVersion", "1.78.0");
        context.put("pythonStubType", "pyi");
    }

    private void setDefaultJavaScriptConfig(Map<String, Object> context) {
        context.put("javascriptEnabled", true);
        context.put("javascriptPackageScope", "@example");
        context.put("javascriptNodeVersion", ">=18");
        context.put("bufbuildProtobufVersion", "2.11.0");
        context.put("protocGenEsVersion", "2.11.0");
        context.put("connectrpcConnectVersion", "2.1.0");
        context.put("javascriptUseTypescript", true);
        context.put("javascriptModuleType", "esm");
    }

    private void setDefaultGoConfig(Map<String, Object> context) {
        context.put("goEnabled", false);
        context.put("goModulePrefix", "github.com/example/proto");
        context.put("goVersion", "1.25");
    }

    /**
     * Recursively deletes a directory.
     */
    private void deleteDirectory(Path path) throws IOException {
        if (Files.exists(path)) {
            Files.walk(path)
                    .sorted((a, b) -> b.compareTo(a)) // Reverse order to delete files before directories
                    .forEach(p -> {
                        try {
                            Files.delete(p);
                        } catch (IOException e) {
                            LOG.warnf("Failed to delete: %s", p);
                        }
                    });
        }
    }
    
    /**
     * Deletes the entire lake directory including all files.
     */
    public void deleteLakeDirectory(Lake lake) throws IOException {
        Path lakePath = LakeUtil.getLocalPath(lake, basePath);
        if (Files.exists(lakePath)) {
            LOG.infof("Deleting entire lake directory: %s", lakePath);
            deleteDirectory(lakePath);
        }
    }
    
    /**
     * Deletes only protolake-specific files (lake.yaml, bundle.yaml files).
     * Leaves proto files and other content intact.
     */
    public void deleteProtolakeFiles(Lake lake) throws IOException {
        Path lakePath = LakeUtil.getLocalPath(lake, basePath);
        if (!Files.exists(lakePath)) {
            return;
        }
        
        LOG.infof("Deleting protolake files from: %s", lakePath);
        
        // Delete lake.yaml
        Path lakeYaml = lakePath.resolve("lake.yaml");
        Files.deleteIfExists(lakeYaml);
        
        // Delete all bundle.yaml files
        Files.walk(lakePath)
            .filter(path -> path.getFileName().toString().equals("bundle.yaml"))
            .forEach(path -> {
                try {
                    Files.delete(path);
                    LOG.debugf("Deleted bundle.yaml: %s", path);
                } catch (IOException e) {
                    LOG.warnf("Failed to delete bundle.yaml: %s", path);
                }
            });
            
        // Delete Bazel workspace files
        Files.deleteIfExists(lakePath.resolve("WORKSPACE"));
        Files.deleteIfExists(lakePath.resolve("MODULE.bazel"));
        Files.deleteIfExists(lakePath.resolve(".bazelrc"));
        Files.deleteIfExists(lakePath.resolve(".bazelversion"));
        
        // Delete BUILD.bazel files (generated by gazelle)
        Files.walk(lakePath)
            .filter(path -> path.getFileName().toString().equals("BUILD.bazel"))
            .forEach(path -> {
                try {
                    Files.delete(path);
                    LOG.debugf("Deleted BUILD.bazel: %s", path);
                } catch (IOException e) {
                    LOG.warnf("Failed to delete BUILD.bazel: %s", path);
                }
            });
    }
    
    /**
     * Validates that a lake name only contains alphanumeric characters, hyphens, and underscores.
     * This ensures compatibility with proto package naming conventions.
     * 
     * @param name The lake name to validate
     * @throws IllegalArgumentException if the name contains invalid characters
     */
    private void validateLakeName(String name) {
        if (name == null || !name.matches("^[a-zA-Z0-9_-]+$")) {
            throw new InvalidLakeName(name);
        }
    }

    /** The requested lake name violates the initializer's naming rule. */
    public static final class InvalidLakeName extends IllegalArgumentException {
        private InvalidLakeName(String name) {
            super(name == null || name.isEmpty() ? "Lake name cannot be null or empty"
                    : "Lake name can only contain alphanumeric characters, hyphens, and underscores: " + name);
        }
    }
}
