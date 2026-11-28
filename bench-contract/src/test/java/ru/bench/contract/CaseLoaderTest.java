package ru.bench.contract;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class CaseLoaderTest {

    private final CaseLoader loader = new CaseLoader();

    @Test
    void loadsCompactUniversalCaseWithRepoUrlBranchSolutionCommitAndSuites(@TempDir Path tempDir) throws IOException {
        Path caseDir = tempDir.resolve("PAY-42");
        Files.createDirectories(caseDir);
        Files.writeString(caseDir.resolve("case.json"), """
                {
                  "schemaVersion": 1,
                  "repoUrl": "https://git.corp.local/scm/pay/orders-service.git",
                  "branch": "master",
                  "baseCommit": "aaa111",
                  "solutionCommit": "bbb222",
                  "suites": [
                    {
                      "name": "shift-left",
                      "source": "BASE",
                      "testPaths": ["src/test/resources/shift-left/PAY-42"],
                      "toggleJsonField": "enabled",
                      "mavenArgs": ["test", "-Dtest=ShiftLeftRunnerTest"],
                      "baselineRed": [
                        {"test": "ru.demo.ShiftLeftRunnerTest#runAll", "messageContains": "LIMIT"}
                      ]
                    },
                    {
                      "name": "unit",
                      "source": "SOLUTION",
                      "mavenArgs": ["test", "-Dtest=OrderUnitTest"],
                      "expected": ["service::ru.demo.OrderUnitTest#ok", ".::ru.demo.RootTest#ok"]
                    }
                  ]
                }
                """);

        LoadedCase loaded = loader.load(caseDir);
        CaseSpec spec = loaded.spec();

        assertEquals("PAY-42", spec.requireJiraKey());
        assertEquals("orders-service", spec.effectiveRepoLabel());
        assertEquals("master", spec.branch());
        assertEquals("aaa111", spec.baseCommit());
        assertEquals("bbb222", spec.solutionCommit());
        assertEquals(CaseSpec.DEFAULT_TIMEOUT_MINUTES, spec.effectiveTimeoutMinutes());
        assertEquals(2, spec.suites().size());

        SuiteSpec first = spec.suites().get(0);
        assertEquals("shift-left", first.name());
        assertEquals(SuiteSpec.Source.BASE, first.source());
        assertTrue(first.shouldCheckRedBeforeAgent());
        assertEquals("files", first.preparer());
        assertNull(loaded.suiteAssets(first));
        assertEquals(2, first.reports().size());
        assertEquals("ru.demo.ShiftLeftRunnerTest#runAll", first.baselineRed().get(0).test());

        SuiteSpec second = spec.suites().get(1);
        assertEquals("unit", second.name());
        assertEquals(SuiteSpec.Source.SOLUTION, second.source());
        assertFalse(second.shouldCheckRedBeforeAgent());
        assertEquals(java.util.List.of("service::ru.demo.OrderUnitTest#ok", "ru.demo.RootTest#ok"), second.expected());
    }

    @Test
    void rejectsInvalidSchemaUnknownFieldsTraversalDuplicateSuiteNamesAndMissingSolutionCommit(@TempDir Path tempDir)
            throws IOException {
        assertFails(tempDir, "BAD-SCHEMA", """
                {"schemaVersion": 2, "repoId": "p", "baseCommit": "a", "suites": [{"name": "u", "source": "BASE", "mavenArgs": ["test"]}]}""");
        assertFails(tempDir, "UNKNOWN-FIELD", """
                {"schemaVersion": 1, "repoId": "p", "baseCommit": "a", "extra": 1, "suites": [{"name": "u", "source": "BASE", "mavenArgs": ["test"]}]}""");
        assertFails(tempDir, "NO-REPO", """
                {"schemaVersion": 1, "baseCommit": "a", "suites": [{"name": "u", "source": "BASE", "mavenArgs": ["test"]}]}""");
        assertFails(tempDir, "SOLUTION-WITHOUT-COMMIT", """
                {"schemaVersion": 1, "repoId": "p", "baseCommit": "a", "suites": [{"name": "u", "source": "SOLUTION", "mavenArgs": ["test"]}]}""");
        assertFails(tempDir, "TRAVERSAL", """
                {"schemaVersion": 1, "repoId": "p", "baseCommit": "a", "suites": [{"name": "u", "source": "OVERLAY", "assetsDir": "../x", "mavenArgs": ["test"]}]}""");
        assertFails(tempDir, "FLOAT-VER", """
                {"schemaVersion": 1.5, "repoId": "p", "baseCommit": "a", "suites": [{"name": "u", "source": "BASE", "mavenArgs": ["test"]}]}""");
        assertFails(tempDir, "TRAILING", """
                {"schemaVersion": 1, "repoId": "p", "baseCommit": "a", "suites": [{"name": "u", "source": "BASE", "mavenArgs": ["test"]}]} {}""");
        assertFails(tempDir, "DUP-SUITE", """
                {"schemaVersion": 1, "repoId": "p", "baseCommit": "a", "suites": [
                  {"name": "unit", "source": "BASE", "mavenArgs": ["test"]},
                  {"name": "unit", "source": "BASE", "mavenArgs": ["test"]}
                ]}""");
        assertFails(tempDir, "BAD-KEY", """
                {"schemaVersion": 1, "jiraKey": "../../evil", "repoId": "p", "baseCommit": "a", "suites": [{"name": "u", "source": "BASE", "mavenArgs": ["test"]}]}""");

        Path fileAsAssets = tempDir.resolve("FILE-ASSETS");
        Files.createDirectories(fileAsAssets);
        Files.writeString(fileAsAssets.resolve("unit"), "not-a-dir");
        Files.writeString(fileAsAssets.resolve("case.json"), """
                {"schemaVersion": 1, "repoId": "p", "baseCommit": "a", "suites": [{"name": "u", "source": "OVERLAY", "assetsDir": "unit", "mavenArgs": ["test"]}]}""");
        assertThrows(IOException.class, () -> loader.load(fileAsAssets));
    }

    private void assertFails(Path root, String dirName, String json) throws IOException {
        Path dir = root.resolve(dirName);
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("case.json"), json);
        assertThrows(IOException.class, () -> loader.load(dir));
    }
}
