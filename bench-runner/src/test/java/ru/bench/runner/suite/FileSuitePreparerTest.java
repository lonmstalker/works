package ru.bench.runner.suite;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.bench.contract.SuiteSpec;

final class FileSuitePreparerTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final FileSuitePreparer preparer = new FileSuitePreparer();

    @Test
    void hidesBaseSuitePathsTogglesOnlyMatchingJsonAndFailsFastWithoutHidePaths(@TempDir Path tempDir)
            throws IOException {
        Path scenarioDir = tempDir.resolve("src/test/resources/scenarios/PAY-42");
        Path wrapper = tempDir.resolve("src/test/java/ru/demo/ScenarioRunnerTest.java");
        Files.createDirectories(scenarioDir);
        Files.createDirectories(wrapper.getParent());

        Path metaJson = scenarioDir.resolve("scenario.json");
        Files.writeString(metaJson, """
                {"name": "rejects over limit", "meta": {"enabled": false}}""");
        Path payloadJson = scenarioDir.resolve("request.json");
        Files.writeString(payloadJson, """
                {"amount": 250}""");
        Files.writeString(wrapper, "class ScenarioRunnerTest {}");

        SuiteSpec suite = new SuiteSpec(
                "scenarios",
                SuiteSpec.Source.BASE,
                true,
                List.of("src/test/resources/scenarios/PAY-42", "src/test/java/ru/demo/ScenarioRunnerTest.java"),
                "meta.enabled",
                mapper.getNodeFactory().booleanNode(true),
                null,
                "files",
                null,
                List.of("test"),
                null,
                null,
                null);

        preparer.prepareForRun(tempDir, suite, null);
        assertTrue(mapper.readTree(metaJson.toFile()).path("meta").path("enabled").asBoolean());
        assertFalse(mapper.readTree(payloadJson.toFile()).has("meta"));
        assertEquals(250, mapper.readTree(payloadJson.toFile()).path("amount").asInt());

        preparer.hideFromAgent(tempDir, suite, null, suite.testPaths());
        assertFalse(Files.exists(scenarioDir));
        assertFalse(Files.exists(wrapper));

        assertThrows(
                IllegalArgumentException.class,
                () -> preparer.hideFromAgent(tempDir, suite, null, List.of()));
    }
}
