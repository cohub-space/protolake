package space.cohub.vdp.protolake.pipeline;

import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import protolake.v1.Lake;
import protolake.v1.LakeConfig;
import protolake.v1.RemoteCacheConfig;
import space.cohub.vdp.protolake.initializer.WorkspaceInitializer;
import space.cohub.vdp.protolake.util.LakeUtil;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The selection over lakes ProtoLake itself writes: {@code ci} follows lake.yaml's remote cache
 * through the {@code .bazelrc.remote-cache} it renders, and the project cache's import line is
 * the one the {@code .bazelrc} template holds.
 */
@QuarkusTest
class BazelConfigSelectionLakeTest {

    @Inject
    WorkspaceInitializer workspaceInitializer;

    // The base path the test profile configures (application.properties).
    private final Path basePath = Paths.get(System.getProperty("java.io.tmpdir"), "proto-lake-test");

    @BeforeEach
    void setup() throws IOException {
        deleteRecursively(basePath);
        Files.createDirectories(basePath);
    }

    @AfterEach
    void cleanup() throws IOException {
        deleteRecursively(basePath);
    }

    @Test
    void ci_isLeftOutWhileLakeYamlConfiguresNoRemoteCache_andPassedOnceItDoes() throws IOException {
        Path lakePath = Files.createDirectories(basePath.resolve("ci-lake"));
        workspaceInitializer.initializeWorkspace(lake("ci-lake", LakeConfig.getDefaultInstance()));

        BazelConfigSelection.Result without = BazelConfigSelection.select("ci", lakePath, Map.of());
        assertThat(without.options()).isEmpty();
        assertThat(without.warnings()).singleElement().asString()
                .contains("set config.remote_cache's provider and bucket in lake.yaml");

        // The remedy as printed: lake.yaml gains a remote cache, and the next build's render defines ci.
        workspaceInitializer.initializeWorkspace(lake("ci-lake", LakeConfig.newBuilder()
                .setRemoteCache(RemoteCacheConfig.newBuilder().setProvider("gcs").setBucket("own-cache"))
                .build()));
        assertThat(BazelConfigSelection.select("ci", lakePath, Map.of()))
                .isEqualTo(new BazelConfigSelection.Result(List.of("--config=ci"), List.of()));
    }

    @Test
    void aLakeBornFromTheTemplate_importsTheRenderedFile_theWayTheRunnerReadsIt() throws IOException {
        Path lakePath = Files.createDirectories(basePath.resolve("project-cache-lake"));
        workspaceInitializer.initializeWorkspace(lake("project-cache-lake", LakeConfig.getDefaultInstance()));

        // Before the engine's render lands, every project-cache selection is left out.
        assertThat(BazelConfigSelection.select("cohub-cache-write@b-cache", lakePath, Map.of()).warnings())
                .singleElement().asString().contains(".bazelrc.cohub-cache is not in the lake");

        Files.writeString(lakePath.resolve(".bazelrc.cohub-cache"), BazelConfigSelectionTest.rendered("b-cache"));
        assertThat(BazelConfigSelection.select("cohub-cache-write@b-cache", lakePath, Map.of()).options())
                .isEqualTo(BazelConfigSelectionTest.passed("cohub-cache-write", "b-cache"));
        assertThat(BazelConfigSelection.select("cohub-cache", lakePath, Map.of()).options())
                .containsExactly("--config=cohub-cache");
    }

    private static Lake lake(String name, LakeConfig config) {
        return Lake.newBuilder()
                .setName(LakeUtil.toResourceName(name))
                .setDisplayName("Test Lake")
                .setConfig(config)
                .build();
    }

    private static void deleteRecursively(Path path) throws IOException {
        if (!Files.exists(path)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(path)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }
}
