package space.cohub.vdp.protolake.initializer;

import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import space.cohub.vdp.protolake.pipeline.BufLock;
import space.cohub.vdp.protolake.util.LakeUtil;
import space.cohub.vdp.protolake.util.template.TemplateEngine;
import space.cohub.vdp.protolake.util.git.GitCommand;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import protolake.v1.Lake;
import protolake.v1.LakeConfig;
import protolake.v1.ModuleBazelConfig;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

/**
 * Integration tests for LakeInitializer.
 * 
 * Tests the complete lake initialization process including:
 * - Directory structure creation
 * - Configuration file generation
 * - Git repository initialization
 * - Lake prefix handling
 */
@QuarkusTest
public class LakeInitializerIntegrationTest extends InitializerTestBase {
    
    @Inject
    LakeInitializer lakeInitializer;
    
    // Lake creation's buf dep update reads buf.build; LakeInitializerBufLockTest covers it.
    @InjectMock
    BufLock bufLock;

    @Inject
    WorkspaceInitializer workspaceInitializer;
    
    @Inject
    TemplateEngine templateEngine;
    
    @Inject
    GitCommand gitCommand;
    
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
    void existingBazelrcLinkSurvivesSeeding() throws IOException {
        Path path = Files.createDirectories(basePath.resolve("seeded-lake"));
        Files.writeString(path.resolve("settings.bazelrc"), "build --keep_going\n");
        Files.createSymbolicLink(path.resolve(".bazelrc"), Path.of("settings.bazelrc"));

        lakeInitializer.initializeLake("seeded-lake", "", "", LakeConfig.getDefaultInstance(), "");

        assertThat(Files.readSymbolicLink(path.resolve(".bazelrc"))).isEqualTo(Path.of("settings.bazelrc"));
        assertThat(Files.readString(path.resolve("settings.bazelrc"))).isEqualTo("build --keep_going\n");
        assertThat(gitCommand.revParse(path, "HEAD")).isPresent();
    }

    @Test
    void existingModuleSurvivesFailedCreationAndRetryWithRealRenderingAndGit() throws IOException {
        Path path = Files.createDirectories(basePath.resolve("adopt-lake"));
        Path api = Files.createDirectory(path.resolve("api"));
        String config = "version: v2\nmodules:\n  - path: api\n";
        Files.writeString(path.resolve("buf.yaml"), config);
        Files.writeString(api.resolve("notes.txt"), "original bytes");
        Path disjoint = Files.createDirectories(path.resolve("tools/private")).resolve("user.txt");
        Files.writeString(disjoint, "my own tool");
        Path userLink = Files.createSymbolicLink(disjoint.resolveSibling("user-link"), Path.of("user.txt"));
        Path readme = path.resolve("README.md");
        Files.writeString(readme, "original readme");
        gitCommand.init(path);
        gitCommand.config(path, "user.name", "Before Init");
        gitCommand.config(path, "user.email", "before@example.invalid");
        Path gitConfig = path.resolve(".git/config");
        byte[] originalGitConfig = Files.readAllBytes(gitConfig);
        assertThat(gitCommand.revParse(path, "HEAD")).isEmpty();
        when(bufLock.update(path)).thenThrow(new IOException("simulated registry refusal"))
                .thenReturn(java.util.Set.of());

        assertThatThrownBy(() -> lakeInitializer.initializeLake("adopt-lake", "", "", LakeConfig.getDefaultInstance(), ""))
                .hasMessageContaining("simulated registry refusal");
        try (var entries = Files.list(path)) {
            assertThat(entries.map(p -> p.getFileName().toString()).toList())
                    .containsExactlyInAnyOrder("buf.yaml", "api", ".git", "README.md", "tools");
        }
        assertThat(Files.readAllBytes(gitConfig)).isEqualTo(originalGitConfig);
        assertThat(gitCommand.revParse(path, "HEAD")).isEmpty();
        assertThat(Files.readString(disjoint)).isEqualTo("my own tool");
        assertThat(Files.readSymbolicLink(userLink)).isEqualTo(Path.of("user.txt"));
        assertThat(Files.readString(readme)).isEqualTo("original readme");
        assertThat(Files.readString(api.resolve("notes.txt"))).isEqualTo("original bytes");
        assertThat(Files.readString(path.resolve("buf.yaml"))).isEqualTo(config);
        lakeInitializer.initializeLake("adopt-lake", "", "", LakeConfig.getDefaultInstance(), "");
        assertThat(gitCommand.revParse(path, "HEAD")).isPresent();
        assertThat(gitCommand.isClean(path)).isTrue();
        assertThat(Files.readString(disjoint)).isEqualTo("my own tool");
        assertThat(Files.readSymbolicLink(userLink)).isEqualTo(Path.of("user.txt"));
        assertThat(Files.readString(readme)).contains("adopt-lake");
        try (var files = Files.list(api)) {
            assertThat(files.toList()).containsExactly(api.resolve("notes.txt"));
        }
    }

    @Test
    void testInitializeLakeWithDefaults() throws IOException {
        // Create a simple lake with minimal configuration
        Lake lake = createTestLake("test-lake", "Test Lake", "A test lake");
        
        // Initialize the lake
        Lake result = lakeInitializer.initializeLake(
            LakeUtil.extractLakeId(lake.getName()),
            lake.getDisplayName(),
            lake.getDescription(),
            lake.getConfig(),
            lake.getLakePrefix()
        );
        
        // Verify the lake was created at the correct path
        Path lakePath = LakeUtil.getLocalPath(result, basePath.toString());
        assertDirectoryExists(lakePath);
        
        // Verify all expected files were created
        assertFileExists(lakePath, 
            "lake.yaml",
            "MODULE.bazel",
            ".bazelrc",
            "BUILD.bazel",
            "README.md"
        );
        
        // Verify lake.yaml content
        assertFileContains(lakePath.resolve("lake.yaml"),
            "name: \"test-lake\""  // Just the lake ID
        );
        
        // Verify Git repository was initialized
        assertDirectoryExists(lakePath.resolve(".git"));
        
        // Verify basic directory structure
        assertDirectoryStructure(lakePath,
            "bundles",
            "common",
            "tools",
            "tools/bundler",
            "tools/publish"
        );
    }
    
    @Test
    void testInitializeLakeWithPrefix() throws IOException {
        // Create a lake with a prefix
        Lake lake = createTestLake("team-alpha", "Team Alpha Lake", "Lake for team alpha");
        lake = lake.toBuilder()
            .setLakePrefix("org/teams")
            .build();
        
        // Initialize the lake
        Lake result = lakeInitializer.initializeLake(
            LakeUtil.extractLakeId(lake.getName()),
            lake.getDisplayName(),
            lake.getDescription(),
            lake.getConfig(),
            lake.getLakePrefix()
        );
        
        // Verify the lake was created at the prefixed path
        Path expectedPath = basePath.resolve("org/teams/team-alpha");
        assertDirectoryExists(expectedPath);
        
        // Verify lake.yaml contains the prefix
        assertFileContains(expectedPath.resolve("lake.yaml"),
            "name: \"team-alpha\"",  // Just the lake ID
            "lake_prefix: \"org/teams\""
        );
    }
    
    @Test
    void testInitializeLakeWithCustomVersions() throws IOException {
        // Create lake with custom MODULE.bazel versions
        LakeConfig config = LakeConfig.newBuilder()
            .setModuleBazel(ModuleBazelConfig.newBuilder()
                .setProtobufVersion("28.3")
                .setGrpcVersion("1.65.0")
                .setRulesProtoGrpcVersion("5.1.0")
                .build())
            .build();
            
        Lake lake = createTestLake("versioned-lake", "Versioned Lake", "Lake with custom versions")
            .toBuilder()
            .setConfig(config)
            .build();
        
        // Initialize the lake
        Lake result = lakeInitializer.initializeLake(
            LakeUtil.extractLakeId(lake.getName()),
            lake.getDisplayName(),
            lake.getDescription(),
            lake.getConfig(),
            lake.getLakePrefix()
        );
        
        Path lakePath = LakeUtil.getLocalPath(result, basePath.toString());
        
        // Verify MODULE.bazel contains the custom versions
        assertFileContains(lakePath.resolve("MODULE.bazel"),
            "bazel_dep(name = \"protobuf\", version = \"28.3\"",  // protobuf version
            "bazel_dep(name = \"rules_proto_grpc\", version = \"5.1.0\"",  // rules_proto_grpc version
            "io.grpc:grpc-api:1.65.0"  // gRPC version in maven.install
        );
        
        // Verify lake.yaml was created
        assertFileExists(lakePath, "lake.yaml");
    }
    
    @Test
    void testInitializeLakeWithExistingDirectory() throws IOException {
        // Create a lake
        Lake lake = createTestLake("existing-lake", "Existing Lake", "Should fail");

        // Create the directory first with a lake.yaml to simulate an already-initialized lake
        Path lakePath = LakeUtil.getLocalPath(lake, basePath.toString());
        Files.createDirectories(lakePath);
        Files.writeString(lakePath.resolve("lake.yaml"), "name: existing-lake\n");

        // Try to initialize - should fail because lake.yaml already exists
        assertThatThrownBy(() -> lakeInitializer.initializeLake(
            LakeUtil.extractLakeId(lake.getName()),  // Pass just the lake ID, not the full resource name
            lake.getDisplayName(),
            lake.getDescription(),
            lake.getConfig(),
            lake.getLakePrefix()
        ))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("Lake already initialized");
    }
    
    @Test
    void testInitializeLakeCreatesTools() throws IOException {
        // Create a lake
        Lake lake = createTestLake("tools-lake", "Tools Lake", "Lake with tools");
        
        // Initialize the lake
        Lake result = lakeInitializer.initializeLake(
            LakeUtil.extractLakeId(lake.getName()),
            lake.getDisplayName(),
            lake.getDescription(),
            lake.getConfig(),
            lake.getLakePrefix()
        );
        
        Path lakePath = LakeUtil.getLocalPath(result, basePath.toString());
        Path toolsPath = lakePath.resolve("tools");
        
        // Verify all bundler tools
        assertExecutableFile(toolsPath.resolve("bundler/jar_bundler_generated.py"));
        assertExecutableFile(toolsPath.resolve("bundler/wheel_builder_generated.py"));
        assertExecutableFile(toolsPath.resolve("bundler/npm_bundler_generated.py"));

        // Verify all publishing tools — maven uses pom_generator (POM only); upload via maven_publish.
        assertExecutableFile(toolsPath.resolve("publish/pom_generator_generated.py"));
        assertExecutableFile(toolsPath.resolve("publish/pypi_publisher_generated.py"));
        assertExecutableFile(toolsPath.resolve("publish/npm_publisher_generated.py"));
        assertFileExists(toolsPath, "publish/publisher_utils_generated.py");

        // Verify utility scripts
        assertExecutableFile(toolsPath.resolve("gazelle_wrapper_generated.py"));
        
        // Verify proto bundle rules
        assertFileExists(toolsPath, "proto_bundle.bzl");
    }
    
    @Test
    void testInitializeLakeWithBufConfiguration() throws IOException {
        // Create a lake with validation enabled
        Lake lake = createTestLake("validated-lake", "Validated Lake", "Lake with buf validation");
        
        // Initialize the lake
        Lake result = lakeInitializer.initializeLake(
            LakeUtil.extractLakeId(lake.getName()),
            lake.getDisplayName(),
            lake.getDescription(),
            lake.getConfig(),
            lake.getLakePrefix()
        );
        
        Path lakePath = LakeUtil.getLocalPath(result, basePath.toString());
        
        // Verify buf configuration files
        assertFileExists(lakePath, "buf.yaml", "buf.gen.yaml");
        
        // Verify buf.yaml content
        assertFileContains(lakePath.resolve("buf.yaml"),
            "version: v1",
            "breaking:",
            "lint:"
        );
    }
    
    @Test
    void testCleanupOnFailure() throws IOException {
        // Test that cleanup happens when initialization fails AFTER directory creation
        // We do NOT cleanup pre-existing directories to avoid data loss
        
        // Create a lake that will fail during initialization
        Lake lake = createTestLake("fail-lake", "Fail Lake", "Should cleanup on failure");

        // Calculate the expected lake path
        Path lakePath = LakeUtil.getLocalPath(lake, basePath.toString());

        // Create a scenario where initialization fails after directory is created
        // by creating a lake.yaml to simulate an already-initialized lake
        Files.createDirectories(lakePath);
        Files.writeString(lakePath.resolve("lake.yaml"), "name: fail-lake\n");

        // Try to initialize - should fail because lake.yaml already exists
        assertThatThrownBy(() -> lakeInitializer.initializeLake(
            LakeUtil.extractLakeId(lake.getName()),
            lake.getDisplayName(),
            lake.getDescription(),
            lake.getConfig(),
            lake.getLakePrefix()
        ))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("Lake already initialized");

        // Verify the directory was NOT cleaned up (we don't delete pre-existing directories)
        assertThat(lakePath).exists();

        // Clean up for the test
        Files.delete(lakePath.resolve("lake.yaml"));
        Files.delete(lakePath);
    }
    
    @Test
    void testCleanupOnInitializationFailure() throws IOException {
        // Test that re-initializing an already-initialized lake is rejected
        // and existing content is preserved

        Lake lake = createTestLake("preserve-lake", "Preserve Lake", "Should not delete existing");
        Path lakePath = LakeUtil.getLocalPath(lake, basePath.toString());

        // Create existing directory with lake.yaml and some content
        Files.createDirectories(lakePath);
        Files.writeString(lakePath.resolve("lake.yaml"), "name: preserve-lake\n");
        Path existingFile = lakePath.resolve("important-data.txt");
        Files.writeString(existingFile, "This should not be deleted");

        // Try to initialize - should fail because lake.yaml already exists
        assertThatThrownBy(() -> lakeInitializer.initializeLake(
            LakeUtil.extractLakeId(lake.getName()),
            lake.getDisplayName(),
            lake.getDescription(),
            lake.getConfig(),
            lake.getLakePrefix()
        ))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("Lake already initialized");

        // Verify the existing content was preserved
        assertThat(lakePath).exists();
        assertThat(existingFile).exists();
        assertThat(Files.readString(existingFile)).isEqualTo("This should not be deleted");

        // Clean up
        Files.delete(existingFile);
        Files.delete(lakePath.resolve("lake.yaml"));
        Files.delete(lakePath);
    }
    
    // Helper method to create a test lake
    private Lake createTestLake(String name, String displayName, String description) {
        return Lake.newBuilder()
            .setName(LakeUtil.toResourceName(name))
            .setDisplayName(displayName)
            .setDescription(description)
            .setConfig(LakeConfig.getDefaultInstance())
            .setCreateTime(LakeUtil.toProtoTimestamp(Instant.now()))
            .setUpdateTime(LakeUtil.toProtoTimestamp(Instant.now()))
            .build();
    }
}
