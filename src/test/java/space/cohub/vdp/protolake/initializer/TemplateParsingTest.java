package space.cohub.vdp.protolake.initializer;

import io.quarkus.qute.Engine;
import io.quarkus.qute.ResultNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TemplateParsingTest {

    @Test
    void everyTemplateResourceParsesDuringBuildAnalysis() throws IOException {
        parseTemplates(Path.of("src/main/resources/templates"));
    }

    @Test
    void anEmptyTemplateDirectoryFailsAnalysis(@TempDir Path empty) {
        AssertionError failure = assertThrows(AssertionError.class, () -> parseTemplates(empty));
        assertTrue(failure.getMessage().contains("No templates found under " + empty));
    }

    private static void parseTemplates(Path root) throws IOException {
        // QuteProcessor.analyzeTemplates supplies a no-op helper for unknown sections.
        Engine engine = Engine.builder().addDefaultSectionHelpers()
                .computeSectionHelper(name -> context -> resolution -> ResultNode.NOOP)
                .build();
        try (var paths = Files.walk(root)) {
            var templates = paths.filter(Files::isRegularFile).sorted().toList();
            assertFalse(templates.isEmpty(), "No templates found under " + root);
            for (Path file : templates) {
                String id = root.relativize(file).toString();
                String content = Files.readString(file);
                assertDoesNotThrow(() -> engine.parse(content, null, id), id);
            }
        }
    }
}
