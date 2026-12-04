package space.cohub.vdp.protolake.initializer;

import io.quarkus.qute.Engine;
import io.quarkus.qute.TemplateInstance;
import org.jboss.logmanager.formatters.PatternFormatter;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import protolake.v1.Lake;
import protolake.v1.LakeConfig;
import protolake.v1.ModuleBazelConfig;
import space.cohub.vdp.protolake.util.LakeUtil;
import space.cohub.vdp.protolake.util.template.TemplateEngine;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.logging.StreamHandler;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * MODULE.bazel's maven.install names the lake's rules_jvm_external lock exactly
 * when {@code maven_install.json} in the lake root is a regular file or a link
 * to one, and otherwise renders as it did before the lock existed. An empty
 * lock or no lock gets one warning. Renders MODULE.bazel without a Quarkus boot,
 * through a plain Qute engine: the strict rendering and standalone-line removal
 * it defaults to are also Quarkus's defaults, which protolake leaves unset.
 */
class WorkspaceInitializerMavenLockTest {

    private static final String LOCK_LINES = "    lock_file = \"//:maven_install.json\",\n"
            + "    fail_if_repin_required = True,\n"
            + "    repin_instructions = \" ./protolakew pin\\nfrom the lake root, then commit the lock changes"
            + " listed by pin.\\n\",\n";

    @TempDir
    Path tmp;

    @ParameterizedTest(name = "module_bazel versions set: {0}")
    @ValueSource(booleans = {false, true})
    void mavenInstallCarriesTheLockLinesExactlyWhenTheLockExists(boolean customVersions) throws Exception {
        LakeConfig config = customVersions
                ? LakeConfig.newBuilder().setModuleBazel(ModuleBazelConfig.newBuilder()
                        .setProtobufVersion("28.3").setGrpcVersion("1.65.0").setRulesProtoGrpcVersion("5.1.0")).build()
                : LakeConfig.getDefaultInstance();
        Lake lake = Lake.newBuilder().setName(LakeUtil.toResourceName("demo")).setConfig(config).build();
        Path lakeRoot = Files.createDirectories(tmp.resolve("demo"));
        WorkspaceInitializer initializer = initializer();
        String grpcJava = customVersions ? "1.65.0" : "1.78.0";

        initializer.createModuleBazel(lake);
        String unlocked = Files.readString(lakeRoot.resolve("MODULE.bazel"));
        Files.writeString(lakeRoot.resolve(WorkspaceInitializer.MAVEN_LOCK_FILE), "{\"version\": \"3\"}\n");
        initializer.createModuleBazel(lake);
        String locked = Files.readString(lakeRoot.resolve("MODULE.bazel"));

        assertThat(mavenInstall(unlocked)).isEqualTo(baseMavenInstall("4.33.5", grpcJava, ""));
        assertThat(mavenInstall(locked)).isEqualTo(baseMavenInstall("4.33.5", grpcJava, LOCK_LINES));
        // Byte for byte, the lock lines are the only difference.
        assertThat(locked.replace(LOCK_LINES, "")).isEqualTo(unlocked);
        assertThat(unlocked).contains("# The wheel step builds with this toolchain's own setuptools"
                + " (pip --no-build-isolation --no-index).\npython.toolchain(\n");
    }

    @ParameterizedTest
    @ValueSource(strings = {"absent", "directory", "dangling link", "looping link", "regular file", "empty file",
            "link to a regular file", "link to an empty file"})
    void renderReportsMissingAndEmptyLocks(String state) throws Exception {
        Path root = Files.createDirectories(tmp.resolve("demo"));
        Path lock = root.resolve(WorkspaceInitializer.MAVEN_LOCK_FILE);
        switch (state) {
            case "directory" -> Files.createDirectory(lock);
            case "dangling link" -> Files.createSymbolicLink(lock, root.resolve("missing"));
            case "looping link" -> Files.createSymbolicLink(lock, lock.getFileName());
            case "regular file" -> Files.writeString(lock, "{\"version\": \"3\"}\n");
            case "empty file" -> Files.createFile(lock);
            case "link to a regular file", "link to an empty file" -> {
                Path linked = Files.createDirectory(root.resolve("pins")).resolve("current.json");
                Files.writeString(linked, state.endsWith("empty file") ? "" : "{\"version\": \"3\"}\n");
                Files.createSymbolicLink(lock, root.relativize(linked));
            }
        }
        Lake lake = Lake.newBuilder().setName(LakeUtil.toResourceName("demo")).build();
        Logger logger = Logger.getLogger(WorkspaceInitializer.class.getName());
        ByteArrayOutputStream warnings = new ByteArrayOutputStream();
        StreamHandler handler = new StreamHandler(warnings, new PatternFormatter("%s%n"));
        handler.setFilter(record -> record.getLevel().intValue() == Level.WARNING.intValue());
        logger.addHandler(handler);
        try {
            initializer().createModuleBazel(lake);
        } finally {
            logger.removeHandler(handler);
            handler.close();
        }

        String block = mavenInstall(Files.readString(root.resolve("MODULE.bazel")));
        // The render follows a link at the lock's path: a linked lock renders as its target does.
        if (state.endsWith("regular file")) {
            assertThat(block).contains(LOCK_LINES);
            assertThat(warnings.size()).isZero();
        } else if (state.endsWith("empty file")) {
            assertThat(block).isEqualTo(baseMavenInstall("4.33.5", "1.78.0", LOCK_LINES));
            assertThat(warnings.toString(StandardCharsets.UTF_8).lines().toList()).containsExactly(
                    "Lake demo: maven_install.json is empty, so its Maven artifacts are not pinned yet."
                            + " ./protolakew pin fills it. An interrupted pin can leave it empty.");
        } else {
            assertThat(block).isEqualTo(baseMavenInstall("4.33.5", "1.78.0", ""));
            assertThat(warnings.toString(StandardCharsets.UTF_8).lines().toList()).containsExactly(
                    "Lake demo: its Maven artifacts resolve without hashes because protolake could not confirm that "
                            + "maven_install.json in the lake root is a regular file. "
                            + "Move aside any entry blocking that path. "
                            + "If a buf module has no .proto file, add one first (create-bundle adds one in a new lake). "
                            + "Then run ./protolakew pin from the lake root and commit the lock changes it lists.");
        }
    }

    /** maven.install as the template rendered it before the lock, with {@code extra} before its close. */
    private static String baseMavenInstall(String protobufJava, String grpcJava, String extra) {
        return "maven.install(\n"
                + "    artifacts = [\n"
                + "        \"com.google.protobuf:protobuf-java:" + protobufJava + "\",\n"
                + "        \"io.grpc:grpc-api:" + grpcJava + "\",\n"
                + "        \"io.grpc:grpc-stub:" + grpcJava + "\",\n"
                + "        \"io.grpc:grpc-protobuf:" + grpcJava + "\",\n"
                + "        \"io.grpc:grpc-netty-shaded:" + grpcJava + "\",\n"
                + "        \"io.smallrye:jandex:3.1.8\",\n"
                + "    ],\n"
                + "    repositories = [\n"
                + "        \"https://repo1.maven.org/maven2\",\n"
                + "    ],\n"
                + extra
                + ")\n";
    }

    private static String mavenInstall(String moduleBazel) {
        int start = moduleBazel.indexOf("maven.install(\n");
        assertThat(start).as("maven.install( in:\n%s", moduleBazel).isNotNegative();
        int end = moduleBazel.indexOf("\n)\n", start);
        return moduleBazel.substring(start, end + 3);
    }

    private WorkspaceInitializer initializer() {
        WorkspaceInitializer initializer = new WorkspaceInitializer();
        initializer.templateEngine = new PlainQuteTemplateEngine();
        initializer.cohubApiModule = new CohubApiModule("/opt/protolake/bazel/cohub_api");
        initializer.basePath = tmp.toString();
        return initializer;
    }

    /** The template engine with a plain Qute engine in place of the one Quarkus injects. */
    private static final class PlainQuteTemplateEngine extends TemplateEngine {
        private final Engine engine = Engine.builder().addDefaults().build();

        @Override
        public String renderString(String template, Map<String, Object> context) {
            TemplateInstance instance = engine.parse(template).instance();
            context.forEach(instance::data);
            return instance.render();
        }
    }
}
