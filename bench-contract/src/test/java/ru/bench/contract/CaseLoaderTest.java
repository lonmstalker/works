package ru.bench.contract;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class CaseLoaderTest {

    private final CaseLoader loader = new CaseLoader();

    @Test
    void loadsCompactCaseWithSmartDefaultsFromDirectoryName(@TempDir Path tempDir) throws IOException {
        Path caseDir = tempDir.resolve("PAY-42");
        Files.createDirectories(caseDir.resolve("unit"));
        Files.writeString(caseDir.resolve("case.json"), """
                {
                  "schemaVersion": 1,
                  "repoId": "payments",
                  "baseCommit": "abc123",
                  "shiftLeft": {
                    "adapterConfig": {
                      "scenarioPaths": ["src/test/resources/shift-left/PAY-42"],
                      "toggleFieldPath": "enabled"
                    },
                    "mavenArgs": ["test", "-Dtest=ShiftLeftRunnerTest"]
                  },
                  "unit": {
                    "assetsDir": "unit",
                    "mavenArgs": ["test", "-Dtest=OrderUnitTest"]
                  },
                  "baselineRed": [
                    {"test": {"scenario": "ru.demo.ShiftLeftRunnerTest#runAll"}, "messageContains": "LIMIT"}
                  ]
                }
                """);

        LoadedCase loaded = loader.load(caseDir);

        assertEquals("PAY-42", loaded.spec().requireJiraKey());
        assertEquals("files", loaded.spec().shiftLeftAdapter());
        assertEquals(CaseSpec.DEFAULT_TIMEOUT_MINUTES, loaded.spec().effectiveTimeoutMinutes());
        assertNull(loaded.shiftLeftAssets());
        assertNotNull(loaded.unitAssets());
        assertEquals(2, loaded.spec().shiftLeft().reports().size());
        assertEquals("surefire", loaded.spec().baselineRed().getFirst().test().execution());
    }

    @Test
    void rejectsUnknownFieldsWrongSchemaTraversalFractionalIntTrailingTokensAndUnsafeKey(@TempDir Path tempDir)
            throws IOException {
        assertFails(tempDir, "BAD-SCHEMA", """
                {"schemaVersion": 2, "repoId": "p", "baseCommit": "a", "unit": {"mavenArgs": ["test"]}}""");
        assertFails(tempDir, "UNKNOWN-FIELD", """
                {"schemaVersion": 1, "repoId": "p", "baseCommit": "a", "extra": 1, "unit": {"mavenArgs": ["test"]}}""");
        assertFails(tempDir, "TRAVERSAL", """
                {"schemaVersion": 1, "repoId": "p", "baseCommit": "a", "unit": {"assetsDir": "../x", "mavenArgs": ["test"]}}""");
        assertFails(tempDir, "FLOAT-VER", """
                {"schemaVersion": 1.5, "repoId": "p", "baseCommit": "a", "unit": {"mavenArgs": ["test"]}}""");
        assertFails(tempDir, "TRAILING", """
                {"schemaVersion": 1, "repoId": "p", "baseCommit": "a", "unit": {"mavenArgs": ["test"]}} {}""");
        assertFails(tempDir, "BAD-KEY", """
                {"schemaVersion": 1, "jiraKey": "../../evil", "repoId": "p", "baseCommit": "a", "unit": {"mavenArgs": ["test"]}}""");

        Path fileAsAssets = tempDir.resolve("FILE-ASSETS");
        Files.createDirectories(fileAsAssets);
        Files.writeString(fileAsAssets.resolve("unit"), "not-a-dir");
        Files.writeString(fileAsAssets.resolve("case.json"), """
                {"schemaVersion": 1, "repoId": "p", "baseCommit": "a", "unit": {"assetsDir": "unit", "mavenArgs": ["test"]}}""");
        assertThrows(IOException.class, () -> loader.load(fileAsAssets));
    }

    private void assertFails(Path root, String dirName, String json) throws IOException {
        Path dir = root.resolve(dirName);
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("case.json"), json);
        assertThrows(IOException.class, () -> loader.load(dir));
    }
}
