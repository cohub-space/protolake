package space.cohub.vdp.protolake.initializer;

import io.quarkus.qute.Engine;
import io.quarkus.qute.ResultNode;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

class TemplateParsingTest {

    @Test
    void everyTemplateResourceParsesDuringBuildAnalysis() throws IOException {
        // QuteProcessor.analyzeTemplates supplies a no-op helper for unknown sections.
        Engine engine = Engine.builder().addDefaultSectionHelpers()
                .computeSectionHelper(name -> context -> resolution -> ResultNode.NOOP)
                .build();
        Path root = Path.of("src/main/resources/templates");
        try (var paths = Files.walk(root)) {
            for (Path file : paths.filter(Files::isRegularFile).sorted().toList()) {
                String id = root.relativize(file).toString();
                String content = Files.readString(file);
                assertDoesNotThrow(() -> engine.parse(content, null, id), id);
            }
        }
    }
}
