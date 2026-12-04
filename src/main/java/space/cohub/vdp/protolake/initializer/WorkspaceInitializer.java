package space.cohub.vdp.protolake.initializer;

import space.cohub.vdp.protolake.util.LakeUtil;
import space.cohub.vdp.protolake.util.template.TemplateEngine;
import protolake.v1.Lake;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;
import protolake.v1.LakeConfig;
import protolake.v1.RemoteCacheConfig;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Initializes Bazel workspace for a Proto Lake.
 *
 * This includes generating MODULE.bazel, BUILD.bazel, .bazelrc,
 * and all necessary tools for building and publishing proto bundles.
 */
@ApplicationScoped
public class WorkspaceInitializer {
    private static final Logger LOG = Logger.getLogger(WorkspaceInitializer.class);

    /**
     * The lake's rules_jvm_external lock in the lake root. {@code ./protolakew pin} writes it.
     * See {@link #createModuleBazel(Lake)} for when MODULE.bazel names the lock.
     */
    public static final String MAVEN_LOCK_FILE = "maven_install.json";

    @Inject
    TemplateEngine templateEngine;

    @Inject
    ReleasePleaseScaffolding releasePleaseScaffolding;

    @Inject
    CohubApiModule cohubApiModule;
    
    @ConfigProperty(name = "protolake.storage.base-path")
    String basePath;

    /**
     * Initializes the Bazel workspace for a lake.
     */
    public void initializeWorkspace(Lake lake) throws IOException {
        String lakeName = LakeUtil.extractLakeId(lake.getName());
        LOG.infof("Initializing Bazel workspace for lake: %s", lakeName);

        // Create Bazel configuration files
        createModuleBazel(lake);
        createRootBuildBazel(lake);
        createBazelrc(lake);
        createBazelrcRemoteCache(lake);

        // Create tools directory structure
        createToolsDirectory(lake);

        // Create proto bundle rules
        createProtoBundleRules(lake);

        // Create Connect-ES codegen rule
        createEsProtoRules(lake);

        // Create the API spec aspect and its tool
        createApiSpecRules(lake);

        // Create npm workspace (package.json + pnpm-lock.yaml for protoc-gen-es)
        createNpmWorkspace(lake);

        // Create Buf configuration
        createBufConfiguration(lake);

        // Regenerate protolakew wrapper script (keeps it in sync with template changes)
        generateProtolakew(lake);

        // Release-please scaffolding: config + manifest + workflows. All
        // user-configurable; only seeded if absent.
        releasePleaseScaffolding.generate(lake);

        LOG.infof("Bazel workspace initialized for lake: %s", lakeName);
    }

    /**
     * Creates MODULE.bazel with all necessary dependencies.
     * This is a template file that needs variable substitution. When {@link #MAVEN_LOCK_FILE}
     * resolves to a regular file in the lake root, maven.install names it as its lock.
     * Package-private so a test can render it without the rest of the workspace.
     */
    void createModuleBazel(Lake lake) throws IOException {
        Map<String, Object> context = buildTemplateContext(lake);
        context.put("cohub_api_version", CohubApiModule.VERSION);
        context.put("cohub_api_module_path", cohubApiModule.path().toString());
        
        // Configure protolake-gazelle source
        // Priority: explicit commit > explicit tag > local path > default tag
        String gitUrl = System.getenv("PROTOLAKE_GAZELLE_GIT_URL");
        String gitCommit = System.getenv("PROTOLAKE_GAZELLE_GIT_COMMIT");
        String gitTag = System.getenv("PROTOLAKE_GAZELLE_GIT_TAG");

        if (gitUrl != null && !gitUrl.isEmpty() && gitCommit != null && !gitCommit.isEmpty()) {
            // Explicit commit pin (highest priority)
            context.put("protolake_gazelle_git_url", gitUrl);
            context.put("protolake_gazelle_git_commit", gitCommit);
            context.put("protolake_gazelle_git_tag", "");
            context.put("protolake_gazelle_path", "");
            LOG.debugf("Using git repository for protolake-gazelle: %s@%s", gitUrl, gitCommit);
        } else if (gitUrl != null && !gitUrl.isEmpty() && gitTag != null && !gitTag.isEmpty()) {
            // Explicit tag pin
            context.put("protolake_gazelle_git_url", gitUrl);
            context.put("protolake_gazelle_git_commit", "");
            context.put("protolake_gazelle_git_tag", gitTag);
            context.put("protolake_gazelle_path", "");
            LOG.debugf("Using git repository for protolake-gazelle: %s tag %s", gitUrl, gitTag);
        } else {
            String protolakeGazellePath = System.getenv("PROTOLAKE_GAZELLE_SOURCE_PATH");
            if (protolakeGazellePath != null && !protolakeGazellePath.isEmpty()) {
                // Local path override
                context.put("protolake_gazelle_path", protolakeGazellePath);
                context.put("protolake_gazelle_git_url", "");
                context.put("protolake_gazelle_git_commit", "");
                context.put("protolake_gazelle_git_tag", "");
                LOG.debugf("Using local path for protolake-gazelle: %s", protolakeGazellePath);
            } else {
                // Default: fetch from public GitHub via tag. v0.6.1 adds
                // --maven-dep emission so bundle POMs declare external gencode
                // deps (protovalidate, proto-google-common-protos) the thin
                // JAR references at consumer class-load time; v0.6.0 was the
                // first gazelle that emits `bundle_yaml` attrs on bundle rules
                // instead of gazelle-baked `version` string attrs (PL-bstm).
                // This pin MUST move in lockstep with template changes to
                // templates/tools/proto_bundle.bzl: if the templates and the
                // pinned gazelle disagree about the bundle-rule attr shape,
                // every lake build fails at the bazel loading phase.
                context.put("protolake_gazelle_git_url",
                        "https://github.com/cohub-space/protolake-gazelle.git");
                context.put("protolake_gazelle_git_commit", "");
                context.put("protolake_gazelle_git_tag", "v0.6.1");
                context.put("protolake_gazelle_path", "");
                LOG.debugf("Using default GitHub remote for protolake-gazelle");
            }
        }
        
        Path lakePath = LakeUtil.getLocalPath(lake, basePath);
        String lakeName = LakeUtil.extractLakeId(lake.getName());
        context.put("maven_lock_file", hasMavenLockFile(lakePath, lakeName));
        Path modulePath = lakePath.resolve("MODULE.bazel");
        templateEngine.renderToFile("bazel/MODULE.bazel.tmpl", context, modulePath);
        LOG.debugf("Created MODULE.bazel for lake: %s", lakeName);
    }

    private static boolean hasMavenLockFile(Path lakePath, String lakeName) {
        BasicFileAttributes lock;
        try {
            lock = Files.readAttributes(lakePath.resolve(MAVEN_LOCK_FILE), BasicFileAttributes.class);
        } catch (IOException e) {
            lock = null;
        }
        if (lock == null || !lock.isRegularFile()) {
            LOG.warnf("Lake %s: its Maven artifacts resolve without hashes because protolake could not confirm that "
                    + "%s in the lake root is a regular file. Move aside any entry blocking that path. "
                    + "If a buf module has no .proto file, add one first (create-bundle adds one in a new lake). "
                    + "Then run ./protolakew pin from the lake root and commit the lock changes it lists.",
                    lakeName, MAVEN_LOCK_FILE);
            return false;
        }
        if (lock.size() == 0) {
            LOG.warnf("Lake %s: %s is empty, so its Maven artifacts are not pinned yet. "
                    + "./protolakew pin fills it. An interrupted pin can leave it empty.", lakeName, MAVEN_LOCK_FILE);
        }
        return true;
    }

    /**
     * Creates root BUILD.bazel with gazelle configuration.
     * This is a template file that needs variable substitution.
     */
    private void createRootBuildBazel(Lake lake) throws IOException {
        Map<String, Object> context = buildTemplateContext(lake);
        Path lakePath = LakeUtil.getLocalPath(lake, basePath);
        Path buildPath = lakePath.resolve("BUILD.bazel");
        // TODO - does the root BUILD.bazel need to be a template? why not just a static file?
        templateEngine.renderToFile("bazel/BUILD.root", context, buildPath);
        String lakeName = LakeUtil.extractLakeId(lake.getName());
        LOG.debugf("Created root BUILD.bazel for lake: %s", lakeName);
    }

    /**
     * Creates .bazelrc with build configuration.
     * This is a static file with no template variables.
     * Only created on first init — user may customize after creation.
     */
    private void createBazelrc(Lake lake) throws IOException {
        Path lakePath = LakeUtil.getLocalPath(lake, basePath);
        Path bazelrcPath = lakePath.resolve(".bazelrc");
        copyIfNotExists("bazel/bazelrc", bazelrcPath);
        String lakeName = LakeUtil.extractLakeId(lake.getName());
        LOG.debugf("Created .bazelrc for lake: %s", lakeName);
    }

    /**
     * Creates .bazelrc.remote-cache with remote cache configuration.
     * This is a Qute template that is regenerated on every workspace init
     * so it stays in sync with lake.yaml remote_cache settings.
     */
    private void createBazelrcRemoteCache(Lake lake) throws IOException {
        Map<String, Object> context = new HashMap<>();
        LakeConfig config = lake.getConfig();
        boolean enabled = config != null && config.hasRemoteCache()
                && !config.getRemoteCache().getProvider().isEmpty()
                && !config.getRemoteCache().getBucket().isEmpty();

        context.put("remoteCacheEnabled", enabled);

        if (enabled) {
            RemoteCacheConfig rc = config.getRemoteCache();
            String provider = rc.getProvider().toLowerCase(java.util.Locale.ROOT);
            context.put("remoteCacheProvider", provider);
            context.put("remoteCacheCompression", rc.getCompression());

            String url;
            switch (provider) {
                case "gcs":
                    url = "https://storage.googleapis.com/" + rc.getBucket();
                    break;
                case "s3":
                    url = "https://s3.amazonaws.com/" + rc.getBucket();
                    break;
                case "http":
                    url = rc.getBucket();
                    break;
                default:
                    LOG.warnf("Unknown remote cache provider '%s', treating bucket as literal URL", provider);
                    url = rc.getBucket();
                    break;
            }
            context.put("remoteCacheUrl", url);
        }

        Path lakePath = LakeUtil.getLocalPath(lake, basePath);
        Path rcPath = lakePath.resolve(".bazelrc.remote-cache");
        templateEngine.renderToFile("bazel/bazelrc-remote-cache.tmpl", context, rcPath);
        String lakeName = LakeUtil.extractLakeId(lake.getName());
        LOG.debugf("Created .bazelrc.remote-cache for lake: %s (enabled=%s)", lakeName, enabled);
    }

    /**
     * Creates tools directory with build and publishing scripts.
     */
    private void createToolsDirectory(Lake lake) throws IOException {
        Path lakePath = LakeUtil.getLocalPath(lake, basePath);
        Path toolsPath = lakePath.resolve("tools");
        Files.createDirectories(toolsPath);

        // Create tools BUILD.bazel - static file
        templateEngine.copyResource("bazel/BUILD.tools",
                toolsPath.resolve("BUILD.bazel"));

        // Create bundler tools
        createBundlerTools(toolsPath);

        // Create publishing tools
        createPublishingTools(toolsPath);

        // Create utility scripts
        createUtilityScripts(toolsPath);

        String lakeName = LakeUtil.extractLakeId(lake.getName());
        LOG.debugf("Created tools directory for lake: %s", lakeName);
    }

    /**
     * Creates proto bundle rule definitions.
     * This is a static Bazel rule file with no template variables.
     */
    private void createProtoBundleRules(Lake lake) throws IOException {
        Path lakePath = LakeUtil.getLocalPath(lake, basePath);
        Path toolsPath = lakePath.resolve("tools");
        templateEngine.copyResource("tools/proto_bundle.bzl",
                toolsPath.resolve("proto_bundle.bzl"));
        String lakeName = LakeUtil.extractLakeId(lake.getName());
        LOG.debugf("Created proto bundle rules for lake: %s", lakeName);
    }

    /**
     * Creates Connect-ES proto compilation rule (es_proto.bzl).
     * This is a static Bazel rule file with no template variables.
     */
    private void createEsProtoRules(Lake lake) throws IOException {
        Path lakePath = LakeUtil.getLocalPath(lake, basePath);
        Path toolsPath = lakePath.resolve("tools");
        templateEngine.copyResource("tools/es_proto.bzl",
                toolsPath.resolve("es_proto.bzl"));
        // Copy the wrapper script that delegates to globally-installed protoc-gen-es
        templateEngine.copyResource("tools/protoc-gen-es-wrapper_generated.sh",
                toolsPath.resolve("protoc-gen-es-wrapper_generated.sh"));
        toolsPath.resolve("protoc-gen-es-wrapper_generated.sh").toFile().setExecutable(true);
        String lakeName = LakeUtil.extractLakeId(lake.getName());
        LOG.debugf("Created es_proto.bzl rules for lake: %s", lakeName);
    }

    /**
     * Creates the API spec aspect (api_specs.bzl) and the stdlib-only Python
     * tool its actions run. ApiSpecRunner applies the aspect to every bundle
     * after the build; the files are static and regenerated with the other tools.
     */
    private void createApiSpecRules(Lake lake) throws IOException {
        Path toolsPath = LakeUtil.getLocalPath(lake, basePath).resolve("tools");
        templateEngine.copyResource("tools/api_specs.bzl", toolsPath.resolve("api_specs.bzl"));
        Path specsPath = toolsPath.resolve("api_specs");
        copyAndMakeExecutable("tools/api_specs/api_specs_generated.py",
                specsPath.resolve("api_specs_generated.py"));
        templateEngine.copyResource("tools/api_specs/asyncapi_generated.py",
                specsPath.resolve("asyncapi_generated.py"));
        templateEngine.copyResource("tools/api_specs/protodesc_generated.py",
                specsPath.resolve("protodesc_generated.py"));
        LOG.debugf("Created API spec rules for lake: %s", LakeUtil.extractLakeId(lake.getName()));
    }

    /**
     * Creates npm workspace files (package.json + pnpm-lock.yaml) for protoc-gen-es.
     * These are needed by npm_translate_lock in MODULE.bazel.
     */
    private void createNpmWorkspace(Lake lake) throws IOException {
        Path lakePath = LakeUtil.getLocalPath(lake, basePath);

        // Determine protoc-gen-es version from lake config, fallback to default
        String protocGenEsVersion = "2.11.0";
        if (lake.getConfig() != null && lake.getConfig().hasLanguageDefaults()
                && lake.getConfig().getLanguageDefaults().hasJavascript()) {
            String configVersion = lake.getConfig().getLanguageDefaults().getJavascript().getProtocGenEsVersion();
            if (configVersion != null && !configVersion.isEmpty()) {
                protocGenEsVersion = configVersion;
            }
        }

        // Create package.json
        // pnpm.onlyBuiltDependencies is required by aspect_rules_js npm_translate_lock with pnpm v9+
        String packageJson = String.format("""
                {
                  "private": true,
                  "devDependencies": {
                    "@bufbuild/protoc-gen-es": "%s"
                  },
                  "pnpm": {
                    "onlyBuiltDependencies": []
                  }
                }
                """, protocGenEsVersion);
        Files.writeString(lakePath.resolve("package.json"), packageJson);

        // Generate pnpm-lock.yaml via pnpm install
        try {
            ProcessBuilder pb = new ProcessBuilder("pnpm", "install", "--lockfile-only")
                    .directory(lakePath.toFile())
                    .redirectErrorStream(true);
            Process process = pb.start();
            String output = new String(process.getInputStream().readAllBytes());
            int exitCode = process.waitFor();
            if (exitCode != 0) {
                LOG.warnf("pnpm install --lockfile-only failed (exit %d): %s. " +
                        "Falling back to empty pnpm-lock.yaml", exitCode, output);
                // Write a minimal pnpm-lock.yaml so Bazel doesn't fail
                Files.writeString(lakePath.resolve("pnpm-lock.yaml"),
                        "lockfileVersion: '9.0'\n");
            } else {
                LOG.debugf("Generated pnpm-lock.yaml for lake: %s", LakeUtil.extractLakeId(lake.getName()));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while running pnpm install", e);
        } catch (Exception e) {
            LOG.warnf("Failed to run pnpm: %s. Writing minimal pnpm-lock.yaml", e.getMessage());
            Files.writeString(lakePath.resolve("pnpm-lock.yaml"),
                    "lockfileVersion: '9.0'\n");
        }
    }

    /**
     * Creates Buf configuration files.
     * These are template files that need variable substitution.
     */
    private void createBufConfiguration(Lake lake) throws IOException {
        Map<String, Object> context = buildTemplateContext(lake);

        // Add Buf-specific configuration with defaults
        List<String> bufBreakingUse = Arrays.asList("FILE");
        List<String> bufLintUse = Arrays.asList("STANDARD");
        List<String> bufLintExcept = Arrays.asList("PACKAGE_VERSION_SUFFIX");

        // Override with lake config if specified
        if (lake.getConfig().hasValidation()) {
            // Parse from config if needed in future
        }

        context.put("buf_breaking_use", bufBreakingUse);
        context.put("buf_lint_use", bufLintUse);
        context.put("buf_lint_except", bufLintExcept);

        // buf.yaml - only created on first init, user may customize after creation
        Path lakePath = LakeUtil.getLocalPath(lake, basePath);
        writeIfNotExists("buf/buf.yaml.tmpl", context, lakePath.resolve("buf.yaml"));

        // buf.gen.yaml - only created on first init, user may customize after creation
        writeIfNotExists("buf/buf.gen.yaml.tmpl", context, lakePath.resolve("buf.gen.yaml"));

        String lakeName = LakeUtil.extractLakeId(lake.getName());
        LOG.debugf("Created Buf configuration for lake: %s", lakeName);
    }

    /**
     * Creates bundler tools (jar_bundler, wheel_builder, npm_bundler) and the
     * module they share to pack a bundle's API specs.
     * These are static Python scripts with no template variables.
     */
    private void createBundlerTools(Path toolsPath) throws IOException {
        Path bundlerPath = toolsPath.resolve("bundler");
        Files.createDirectories(bundlerPath);

        // Copy bundler scripts as static resources
        copyAndMakeExecutable("tools/bundler/jar_bundler_generated.py",
                bundlerPath.resolve("jar_bundler_generated.py"));
        copyAndMakeExecutable("tools/bundler/wheel_builder_generated.py",
                bundlerPath.resolve("wheel_builder_generated.py"));
        copyAndMakeExecutable("tools/bundler/npm_bundler_generated.py",
                bundlerPath.resolve("npm_bundler_generated.py"));
        templateEngine.copyResource("tools/bundler/api_spec_files_generated.py",
                bundlerPath.resolve("api_spec_files_generated.py"));
    }

    /**
     * Creates publishing tools.
     *
     * Maven publishes are handled by `maven_publish` from rules_jvm_external; the
     * only Python in the maven path is `pom_generator` (writes a POM XML for
     * `maven_publish` to consume). NPM and PyPI keep their Python publishers
     * but are invoked as `py_binary` targets, not genrules.
     */
    private void createPublishingTools(Path toolsPath) throws IOException {
        Path publishPath = toolsPath.resolve("publish");
        Files.createDirectories(publishPath);

        copyAndMakeExecutable("tools/publish/pom_generator_generated.py",
                publishPath.resolve("pom_generator_generated.py"));
        copyAndMakeExecutable("tools/publish/pypi_publisher_generated.py",
                publishPath.resolve("pypi_publisher_generated.py"));
        copyAndMakeExecutable("tools/publish/npm_publisher_generated.py",
                publishPath.resolve("npm_publisher_generated.py"));
        copyAndMakeExecutable("tools/publish/proto_loader_publisher_generated.py",
                publishPath.resolve("proto_loader_publisher_generated.py"));

        // Copy utility module (not executable)
        templateEngine.copyResource("tools/publish/publisher_utils_generated.py",
                publishPath.resolve("publisher_utils_generated.py"));

        // Copy pkg_editor to tools/ level (used by publishers via relative import)
        copyAndMakeExecutable("tools/pkg_editor_generated.py",
                toolsPath.resolve("pkg_editor_generated.py"));
    }

    /**
     * Creates utility scripts (gazelle wrapper).
     * These are static scripts with no template variables.
     */
    private void createUtilityScripts(Path toolsPath) throws IOException {
        copyAndMakeExecutable("tools/gazelle_wrapper_generated.py",
                toolsPath.resolve("gazelle_wrapper_generated.py"));
        copyAndMakeExecutable("tools/check_lockfile_generated.py",
                toolsPath.resolve("check_lockfile_generated.py"));
    }

    /**
     * Builds template context from lake configuration.
     */
    private Map<String, Object> buildTemplateContext(Lake lake) {
        Map<String, Object> context = new HashMap<>();
        String lakeName = LakeUtil.extractLakeId(lake.getName());
        context.put("lakeName", lakeName);

        LakeConfig config = lake.getConfig();
        if (config != null) {
            if (config.hasModuleBazel()) {
                context.put("protobuf_version", config.getModuleBazel().getProtobufVersion());
                context.put("grpc_version", config.getModuleBazel().getGrpcVersion());
                context.put("rules_proto_grpc_version", config.getModuleBazel().getRulesProtoGrpcVersion());
                context.put("grpc_java_version", config.getModuleBazel().getGrpcVersion());
            }
        }

        // Add defaults
        context.putIfAbsent("protobuf_version", "33.5");
        context.putIfAbsent("grpc_version", "1.78.0");
        context.putIfAbsent("rules_proto_grpc_version", "5.8.0");

        // Add additional dependencies needed by MODULE.bazel.tmpl
        context.putIfAbsent("protobuf_java_version", "4.33.5");
        context.putIfAbsent("grpc_java_version", "1.78.0");
        context.putIfAbsent("rules_java_version", "9.5.0");
        context.putIfAbsent("rules_python_version", "1.8.4");

        return context;
    }

    /**
     * Generates the protolakew wrapper script in the lake root.
     * Uses simple string replacement instead of Qute to avoid conflicts
     * with bash brace syntax.
     */
    private void generateProtolakew(Lake lake) throws IOException {
        String lakeId = LakeUtil.extractLakeId(lake.getName());
        Path lakePath = LakeUtil.getLocalPath(lake, basePath);

        try (var is = getClass().getResourceAsStream("/protolakew.sh.tmpl")) {
            if (is == null) {
                throw new IOException("protolakew.sh.tmpl template not found on classpath");
            }
            String template = new String(is.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            String rendered = template
                    .replace("{lakeName}", lakeId)
                    .replace("{lakePrefix}", lake.getLakePrefix() != null ? lake.getLakePrefix() : "");

            Path protolakewPath = lakePath.resolve("protolakew");
            Files.writeString(protolakewPath, rendered, java.nio.charset.StandardCharsets.UTF_8);
            makeExecutable(protolakewPath);
            LOG.infof("Generated protolakew wrapper at %s", protolakewPath);
        }
    }

    /**
     * Renders a template to the target path only if the file does not already exist.
     * Used for user-configurable files that should not be overwritten on subsequent builds.
     */
    private boolean writeIfNotExists(String templateName, Map<String, Object> context, Path target) throws IOException {
        if (Files.exists(target)) {
            LOG.debugf("Skipping %s (already exists, user-configurable)", target);
            return false;
        }
        templateEngine.renderToFile(templateName, context, target);
        return true;
    }

    /**
     * Copies a resource to the target path only if the file does not already exist.
     * Used for user-configurable files that should not be overwritten on subsequent builds.
     */
    private boolean copyIfNotExists(String resourcePath, Path target) throws IOException {
        if (Files.exists(target)) {
            LOG.debugf("Skipping %s (already exists, user-configurable)", target);
            return false;
        }
        templateEngine.copyResource(resourcePath, target);
        return true;
    }

    /**
     * Copies a resource file and makes it executable.
     * Used for scripts that need execute permissions.
     */
    private void copyAndMakeExecutable(String resourcePath, Path targetPath) throws IOException {
        templateEngine.copyResource(resourcePath, targetPath);
        makeExecutable(targetPath);
    }

    /**
     * Makes a file executable.
     */
    private void makeExecutable(Path targetPath) throws IOException {
        try {
            Set<PosixFilePermission> perms = Files.getPosixFilePermissions(targetPath);
            perms.add(PosixFilePermission.OWNER_EXECUTE);
            perms.add(PosixFilePermission.GROUP_EXECUTE);
            perms.add(PosixFilePermission.OTHERS_EXECUTE);
            Files.setPosixFilePermissions(targetPath, perms);
        } catch (UnsupportedOperationException e) {
            // Not a POSIX file system, ignore
            LOG.debugf("Cannot set executable permission on non-POSIX file system for: %s", targetPath);
        }
    }
}