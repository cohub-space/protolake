package space.cohub.vdp.protolake.initializer;

import io.quarkus.test.junit.QuarkusTest;
import space.cohub.vdp.protolake.util.LakeUtil;
import space.cohub.vdp.protolake.util.template.TemplateEngine;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import protolake.v1.Lake;
import protolake.v1.LakeConfig;
import protolake.v1.ModuleBazelConfig;
import protolake.v1.RemoteCacheConfig;
import protolake.v1.JavaDefaults;
import protolake.v1.PythonDefaults;
import protolake.v1.LanguageDefaults;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Integration tests for WorkspaceInitializer.
 * 
 * Tests the Bazel workspace initialization including:
 * - MODULE.bazel generation with correct versions
 * - Tool script generation and permissions
 * - BUILD file creation
 * - Buf configuration
 */
@QuarkusTest
public class WorkspaceInitializerIntegrationTest extends InitializerTestBase {
    
    @Inject
    WorkspaceInitializer workspaceInitializer;
    
    @Inject
    TemplateEngine templateEngine;
    
    // Inject the configured base path for testing
    @ConfigProperty(name = "protolake.storage.base-path")
    String configuredBasePath;
    
    @BeforeEach
    void setup() throws Exception {
        // The base path is already configured in test application.properties
        // Just verify it's using our test directory
        Path expectedBasePath = Paths.get(System.getProperty("java.io.tmpdir"), "proto-lake-test");
        
        // Ensure the test directory exists and is clean
        if (Files.exists(expectedBasePath)) {
            deleteRecursively(expectedBasePath);
        }
        Files.createDirectories(expectedBasePath);
        
        // Update basePath in the test base class to match the configured path
        basePath = expectedBasePath;
    }
    
    @Test
    void testInitializeWorkspaceWithDefaults() throws IOException {
        // Create a lake with default configuration
        Lake lake = createTestLake("default-lake");
        Path lakePath = basePath.resolve("default-lake");
        Files.createDirectories(lakePath);
        
        // Initialize workspace
        workspaceInitializer.initializeWorkspace(lake);
        
        // Verify MODULE.bazel was created
        assertFileExists(lakePath, "MODULE.bazel");
        assertFileContains(lakePath.resolve("MODULE.bazel"),
            "module(",
            "name = \"proto_lake_default-lake\"",
            "bazel_dep(name = \"protobuf\"",
            "bazel_dep(name = \"rules_proto_grpc\"",
            "io.grpc:grpc-api"
        );
        
        // Verify root BUILD.bazel
        assertFileExists(lakePath, "BUILD.bazel");
        assertFileContains(lakePath.resolve("BUILD.bazel"),
            "load(\"@bazel_gazelle//:def.bzl\", \"gazelle\", \"gazelle_binary\")",
            "gazelle(",
            "name = \"gazelle\""
        );
        
        // Verify .bazelrc
        assertFileExists(lakePath, ".bazelrc");
        assertFileContains(lakePath.resolve(".bazelrc"),
            "common --enable_bzlmod"
        );
    }
    
    @Test
    void testInitializeWorkspaceWithCustomVersions() throws IOException {
        // Create lake with custom versions
        Lake lake = createTestLake("versioned-lake")
            .toBuilder()
            .setConfig(LakeConfig.newBuilder()
                .setModuleBazel(ModuleBazelConfig.newBuilder()
                    .setProtobufVersion("28.3")
                    .setGrpcVersion("1.65.0")
                    .setRulesProtoGrpcVersion("5.1.0")
                    .build())
                .build())
            .build();
            
        Path lakePath = basePath.resolve("versioned-lake");
        Files.createDirectories(lakePath);
        
        // Initialize workspace
        workspaceInitializer.initializeWorkspace(lake);
        
        // Verify MODULE.bazel contains custom versions
        String moduleBazel = readFile(lakePath.resolve("MODULE.bazel"));
        
        // Check for version strings in the content
        assertThat(moduleBazel).contains("28.3");  // protobuf version
        assertThat(moduleBazel).contains("1.65.0"); // grpc version  
        assertThat(moduleBazel).contains("5.1.0");  // rules_proto_grpc version
    }
    
    @Test
    void testInitializeWorkspaceCreatesTools() throws IOException {
        // Create a lake
        Lake lake = createTestLake("tools-lake");
        Path lakePath = basePath.resolve("tools-lake");
        Files.createDirectories(lakePath);
        
        // Initialize workspace
        workspaceInitializer.initializeWorkspace(lake);
        
        Path toolsPath = lakePath.resolve("tools");
        
        // Verify tools directory structure
        assertDirectoryStructure(toolsPath,
            "bundler",
            "publish"
        );
        
        // Verify bundler tools
        assertExecutableFile(toolsPath.resolve("bundler/jar_bundler_generated.py"));
        assertExecutableFile(toolsPath.resolve("bundler/wheel_builder_generated.py"));
        assertExecutableFile(toolsPath.resolve("bundler/npm_bundler_generated.py"));

        // Verify each bundler has expected content. Versions are single-sourced
        // from bundle.yaml at build time (--bundle-yaml), never baked or env-fed.
        assertFileContains(toolsPath.resolve("bundler/jar_bundler_generated.py"),
            "def main():",
            "def create_manifest(",
            "def read_bundle_version(",
            "--bundle-yaml",
            "#!/usr/bin/env python3"
        );

        assertFileContains(toolsPath.resolve("bundler/wheel_builder_generated.py"),
            "def main():",
            "def create_setup_py(",
            "def read_bundle_version(",
            "--bundle-yaml",
            "#!/usr/bin/env python3"
        );

        assertFileContains(toolsPath.resolve("bundler/npm_bundler_generated.py"),
            "def read_bundle_version(",
            "--bundle-yaml"
        );

        // Verify publishing tools — maven path uses pom_generator + maven_publish (rules_jvm_external),
        // not a python publisher. NPM/PyPI keep their python publishers.
        assertExecutableFile(toolsPath.resolve("publish/pom_generator_generated.py"));
        assertExecutableFile(toolsPath.resolve("publish/pypi_publisher_generated.py"));
        assertExecutableFile(toolsPath.resolve("publish/npm_publisher_generated.py"));
        assertFileExists(toolsPath, "publish/publisher_utils_generated.py");

        // Verify pom_generator content — accepts --bundle-yaml (single-sourced
        // version) alongside the explicit --version escape hatch, plus the
        // --expected-version stale-BUILD guard gazelle bakes into pom genrules.
        assertFileContains(toolsPath.resolve("publish/pom_generator_generated.py"),
            "#!/usr/bin/env python3",
            "Generate a Maven POM XML",
            "--bundle-yaml",
            "--expected-version",
            "def main():"
        );
    }
    
    @Test
    void testInitializeWorkspaceCreatesProtoBundleRules() throws IOException {
        // Create a lake
        Lake lake = createTestLake("rules-lake");
        Path lakePath = basePath.resolve("rules-lake");
        Files.createDirectories(lakePath);
        
        // Initialize workspace
        workspaceInitializer.initializeWorkspace(lake);
        
        // Verify proto_bundle.bzl was created. Bundle rules take the sibling
        // bundle.yaml as an action input (no gazelle-baked version attr).
        assertFileExists(lakePath.resolve("tools"), "proto_bundle.bzl");
        assertFileContains(lakePath.resolve("tools/proto_bundle.bzl"),
            "java_proto_bundle = rule(",
            "py_proto_bundle = rule(",
            "js_proto_bundle = rule(",
            "\"bundle_yaml\": attr.label(",
            "args.add(\"--bundle-yaml\", ctx.file.bundle_yaml.path)"
        );
        assertThat(readFile(lakePath.resolve("tools/proto_bundle.bzl")))
            .doesNotContain("\"version\": attr.string(");
        
        // Verify tools BUILD.bazel exports the rules
        assertFileExists(lakePath.resolve("tools"), "BUILD.bazel");
    }
    
    @Test
    void testInitializeWorkspaceProvidesTheCohubApiModule() throws IOException {
        Lake lake = createTestLake("cohub-api-lake");
        Path lakePath = basePath.resolve("cohub-api-lake");
        Files.createDirectories(lakePath);

        workspaceInitializer.initializeWorkspace(lake);

        // Lakes import cohub/api/v1/exposure.proto from the module in the protolake
        // image, the way they import googleapis and protovalidate from the BCR.
        assertFileContains(lakePath.resolve("MODULE.bazel"),
            "bazel_dep(name = \"cohub_api\", version = \"1.0.0\")",
            "module_name = \"cohub_api\"",
            "path = \"/opt/protolake/bazel/cohub_api\""
        );
        assertFileContains(lakePath.resolve("BUILD.bazel"),
            "# gazelle:resolve proto cohub/api/v1/exposure.proto @cohub_api//cohub/api/v1:exposure_proto"
        );
    }

    @Test
    void testInitializeWorkspaceCreatesApiSpecRules() throws IOException {
        Lake lake = createTestLake("specs-lake");
        Path lakePath = basePath.resolve("specs-lake");
        Files.createDirectories(lakePath);

        workspaceInitializer.initializeWorkspace(lake);

        // The aspect ApiSpecRunner applies to every bundle, and the tool its actions run.
        Path toolsPath = lakePath.resolve("tools");
        assertFileContains(toolsPath.resolve("api_specs.bzl"),
            "api_specs = aspect(",
            "\"_tool\": attr.label(",
            "PROTOC_GEN_OPENAPIV2_VERSION = ",
            "PROTOC_GEN_CONNECT_OPENAPI_VERSION = "
        );
        // Parameter-free, so the bundle rules and protolake apply the same aspect.
        assertFileDoesNotContain(toolsPath.resolve("api_specs.bzl"), "bundle_versions");
        assertExecutableFile(toolsPath.resolve("api_specs/api_specs_generated.py"));
        assertFileExists(toolsPath, "api_specs/asyncapi_generated.py", "api_specs/protodesc_generated.py");
        assertFileContains(toolsPath.resolve("BUILD.bazel"),
            "name = \"api_specs_tool\"",
            "main = \"api_specs/api_specs_generated.py\"",
            "name = \"bundler_api_spec_files\""
        );
        // The bundle rules apply the aspect and pack the specs into their packages.
        assertFileContains(toolsPath.resolve("proto_bundle.bzl"),
            "load(\":api_specs.bzl\", \"api_specs\")",
            "aspects = [api_specs]",
            "--api-specs-dir"
        );
        assertFileExists(toolsPath, "bundler/api_spec_files_generated.py");
    }

    @Test
    void testInitializeWorkspaceCreatesBufConfiguration() throws IOException {
        // Create a lake  
        Lake lake = createTestLake("buf-lake");
        Path lakePath = basePath.resolve("buf-lake");
        Files.createDirectories(lakePath);
        
        // Initialize workspace
        workspaceInitializer.initializeWorkspace(lake);
        
        // Verify buf.yaml
        assertFileExists(lakePath, "buf.yaml");
        assertFileContains(lakePath.resolve("buf.yaml"),
            "version: v1",
            "breaking:",
            "use:",
            "- FILE",
            "lint:",
            "use:",
            "- STANDARD",
            "except:",
            "- PACKAGE_VERSION_SUFFIX"
        );
        
        // Verify buf.gen.yaml
        assertFileExists(lakePath, "buf.gen.yaml");
        assertFileContains(lakePath.resolve("buf.gen.yaml"),
            "version: v1",
            "plugins:"
        );
    }
    
    @Test
    void testInitializeWorkspaceCreatesUtilityScripts() throws IOException {
        // Create a lake
        Lake lake = createTestLake("utils-lake");
        Path lakePath = basePath.resolve("utils-lake");
        Files.createDirectories(lakePath);
        
        // Initialize workspace
        workspaceInitializer.initializeWorkspace(lake);
        
        Path toolsPath = lakePath.resolve("tools");
        
        // Verify gazelle wrapper
        assertExecutableFile(toolsPath.resolve("gazelle_wrapper_generated.py"));
        assertFileContains(toolsPath.resolve("gazelle_wrapper_generated.py"),
            "#!/usr/bin/env python3",
            "Wrapper script that runs Gazelle in two passes"
        );
        
    }
    
    @Test
    void testInitializeWorkspaceWithLanguageDefaults() throws IOException {
        // Create lake with language defaults
        Lake lake = createTestLake("lang-lake")
            .toBuilder()
            .setConfig(LakeConfig.newBuilder()
                .setLanguageDefaults(LanguageDefaults.newBuilder()
                    .setJava(JavaDefaults.newBuilder()
                        .setEnabled(true)
                        .setGroupId("com.mycompany.proto")
                        .setSourceVersion("17")
                        .setTargetVersion("11")
                        .build())
                    .setPython(PythonDefaults.newBuilder()
                        .setEnabled(true)
                        .setPackagePrefix("mycompany_proto")
                        .setPythonVersion(">=3.9,<4.0")
                        .build())
                    .build())
                .build())
            .build();
            
        Path lakePath = basePath.resolve("lang-lake");
        Files.createDirectories(lakePath);
        
        // Initialize workspace
        workspaceInitializer.initializeWorkspace(lake);
        
        // Language defaults don't directly affect workspace files,
        // but we verify the workspace was created successfully
        assertFileExists(lakePath, "MODULE.bazel");
        assertDirectoryExists(lakePath.resolve("tools"));
    }
    
    @Test
    void testTemplateContextPropagation() throws IOException {
        // Create lake with specific configuration
        Lake lake = createTestLake("context-lake")
            .toBuilder()
            .setConfig(LakeConfig.newBuilder()
                .setModuleBazel(ModuleBazelConfig.newBuilder()
                    .setProtobufVersion("27.0")
                    .setGrpcVersion("1.64.0")
                    .build())
                .build())
            .build();
            
        Path lakePath = basePath.resolve("context-lake");  
        Files.createDirectories(lakePath);
        
        // Initialize workspace
        workspaceInitializer.initializeWorkspace(lake);
        
        // Verify organization propagated (if used in templates)
        String moduleBazel = readFile(lakePath.resolve("MODULE.bazel"));
        
        // MODULE.bazel should have the lake name
        assertThat(moduleBazel).contains("context-lake");
    }
    
    @Test
    void testInitializeWorkspaceWithGcsRemoteCache() throws IOException {
        Lake lake = createTestLake("gcs-cache-lake")
            .toBuilder()
            .setConfig(LakeConfig.newBuilder()
                .setRemoteCache(RemoteCacheConfig.newBuilder()
                    .setProvider("gcs")
                    .setBucket("my-project-bazel-cache")
                    .setCompression(true)
                    .build())
                .build())
            .build();

        Path lakePath = basePath.resolve("gcs-cache-lake");
        Files.createDirectories(lakePath);

        workspaceInitializer.initializeWorkspace(lake);

        // Verify .bazelrc has try-import
        assertFileContains(lakePath.resolve(".bazelrc"),
            "try-import %workspace%/.bazelrc.remote-cache");

        // Verify .bazelrc.remote-cache was created with GCS URL and ADC
        assertFileExists(lakePath, ".bazelrc.remote-cache");
        assertFileContains(lakePath.resolve(".bazelrc.remote-cache"),
            "build:ci --remote_cache=https://storage.googleapis.com/my-project-bazel-cache",
            "build:ci --google_default_credentials",
            "build:ci --remote_cache_compression",
            "build:ci --remote_upload_local_results=true"
        );
    }

    @Test
    void testInitializeWorkspaceWithHttpRemoteCache() throws IOException {
        Lake lake = createTestLake("http-cache-lake")
            .toBuilder()
            .setConfig(LakeConfig.newBuilder()
                .setRemoteCache(RemoteCacheConfig.newBuilder()
                    .setProvider("http")
                    .setBucket("https://cache.example.com")
                    .build())
                .build())
            .build();

        Path lakePath = basePath.resolve("http-cache-lake");
        Files.createDirectories(lakePath);

        workspaceInitializer.initializeWorkspace(lake);

        assertFileExists(lakePath, ".bazelrc.remote-cache");
        assertFileContains(lakePath.resolve(".bazelrc.remote-cache"),
            "build:ci --remote_cache=https://cache.example.com"
        );
        // Compression not set — should not appear; no GCS credentials either
        assertFileDoesNotContain(lakePath.resolve(".bazelrc.remote-cache"),
            "remote_cache_compression",
            "google_default_credentials"
        );
    }

    @Test
    void testInitializeWorkspaceWithNoRemoteCache() throws IOException {
        Lake lake = createTestLake("no-cache-lake");
        Path lakePath = basePath.resolve("no-cache-lake");
        Files.createDirectories(lakePath);

        workspaceInitializer.initializeWorkspace(lake);

        // File should still be generated (disabled template)
        assertFileExists(lakePath, ".bazelrc.remote-cache");
        assertFileDoesNotContain(lakePath.resolve(".bazelrc.remote-cache"),
            "--remote_cache="
        );
        assertFileContains(lakePath.resolve(".bazelrc.remote-cache"),
            "Remote cache is not configured"
        );
    }

    @Test
    void testInitializeWorkspaceWithEmptyBucketRemoteCache() throws IOException {
        Lake lake = createTestLake("empty-bucket-lake")
            .toBuilder()
            .setConfig(LakeConfig.newBuilder()
                .setRemoteCache(RemoteCacheConfig.newBuilder()
                    .setProvider("gcs")
                    // bucket left empty
                    .build())
                .build())
            .build();

        Path lakePath = basePath.resolve("empty-bucket-lake");
        Files.createDirectories(lakePath);

        workspaceInitializer.initializeWorkspace(lake);

        // Empty bucket should disable cache
        assertFileExists(lakePath, ".bazelrc.remote-cache");
        assertFileDoesNotContain(lakePath.resolve(".bazelrc.remote-cache"),
            "--remote_cache="
        );
    }

    @Test
    void testBazelrcTryImportsProjectCacheFile() throws IOException {
        Lake lake = createTestLake("project-cache-lake");
        Path lakePath = basePath.resolve("project-cache-lake");
        Files.createDirectories(lakePath);

        workspaceInitializer.initializeWorkspace(lake);

        // A new lake's .bazelrc imports the project cache file beside the lake.yaml one, once,
        // with try-import: Bazel skips a try-imported file that is missing, where a plain import
        // of a missing file is fatal.
        List<String> lines = Files.readAllLines(lakePath.resolve(".bazelrc"));
        assertThat(lines).contains("try-import %workspace%/.bazelrc.remote-cache");
        assertThat(lines.stream()
                .filter(line -> !line.strip().startsWith("#") && line.contains(".bazelrc.cohub-cache")))
            .containsExactly("try-import %workspace%/.bazelrc.cohub-cache");

        // ProtoLake never writes the file itself (the cohub engine renders it), so every lake
        // it creates starts in the missing-file case and builds as before.
        assertThat(lakePath.resolve(".bazelrc.cohub-cache")).doesNotExist();
    }

    @Test
    void testBazelrcNamesBothVariablesADeveloperSetsToReadTheProjectCache() throws IOException {
        Lake lake = createTestLake("project-cache-opt-in-lake");
        Path lakePath = basePath.resolve("project-cache-opt-in-lake");
        Files.createDirectories(lakePath);

        workspaceInitializer.initializeWorkspace(lake);

        // Opting in takes two variables for ./protolakew, and the lake's own text names both:
        // the selection alone leaves Bazel in the container with no credentials.
        List<String> comments = Files.readAllLines(lakePath.resolve(".bazelrc")).stream()
            .filter(line -> line.startsWith("#")).toList();
        assertThat(String.join("\n", comments))
            .contains("PROTOLAKE_BAZEL_CONFIG=cohub-cache", "GOOGLE_APPLICATION_CREDENTIALS");

        // What the text rests on: the wrapper hands the selection on, and mounts a credentials
        // file only when that variable names one.
        assertFileContains(lakePath.resolve("protolakew"),
            "-e \"PROTOLAKE_BAZEL_CONFIG=${PROTOLAKE_BAZEL_CONFIG}\"",
            "-v \"${GOOGLE_APPLICATION_CREDENTIALS}:/tmp/gcloud-credentials.json:ro\"",
            "-e \"GOOGLE_APPLICATION_CREDENTIALS=/tmp/gcloud-credentials.json\"");
    }

    // Helper method to create a test lake
    private Lake createTestLake(String name) {
        return Lake.newBuilder()
            .setName(LakeUtil.toResourceName(name))
            .setDisplayName("Test Lake")
            .setDescription("Lake for testing workspace initialization")
            .setConfig(LakeConfig.getDefaultInstance())
            .setCreateTime(LakeUtil.toProtoTimestamp(Instant.now()))
            .setUpdateTime(LakeUtil.toProtoTimestamp(Instant.now()))
            .build();
    }
}
