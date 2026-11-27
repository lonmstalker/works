package ru.bench.runner.shiftleft;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class FileShiftLeftAdapterTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final FileShiftLeftAdapter adapter = new FileShiftLeftAdapter();

    @Test
    void hidesScenarioFoldersAndJavaWrapperAndTogglesOnlyMetadataJson(@TempDir Path tempDir) throws IOException {
        Path scenarioDir = tempDir.resolve("src/test/resources/shift-left/PAY-42");
        Path wrapper = tempDir.resolve("src/test/java/ru/demo/ShiftLeftRunnerTest.java");
        Files.createDirectories(scenarioDir);
        Files.createDirectories(wrapper.getParent());

        Path metaJson = scenarioDir.resolve("scenario.json");
        Files.writeString(metaJson, """
                {"name": "rejects over limit", "meta": {"enabled": false}}""");
        Path payloadJson = scenarioDir.resolve("request.json");
        Files.writeString(payloadJson, """
                {"amount": 250}""");
        Files.writeString(wrapper, "class ShiftLeftRunnerTest {}");

        JsonNode cfg = mapper.readTree("""
                {
                  "hidePaths": ["src/test/java/ru/demo/ShiftLeftRunnerTest.java"],
                  "scenarioPaths": ["src/test/resources/shift-left/PAY-42"],
                  "toggleFieldPath": "meta.enabled",
                  "enabledValue": true
                }
                """);

        adapter.enable(tempDir, null, cfg);
        assertTrue(mapper.readTree(metaJson.toFile()).path("meta").path("enabled").asBoolean());
        assertFalse(mapper.readTree(payloadJson.toFile()).has("meta"));
        assertEquals(250, mapper.readTree(payloadJson.toFile()).path("amount").asInt());

        adapter.hide(tempDir, null, cfg);
        assertFalse(Files.exists(scenarioDir));
        assertFalse(Files.exists(wrapper));

        assertThrows(IllegalArgumentException.class, () -> adapter.hide(tempDir, null, null));
    }
}
