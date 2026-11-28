package ru.bench.runner.git;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.bench.contract.CaseSpec;
import ru.bench.contract.SuiteSpec;
import ru.bench.runner.sandbox.FileOps;
import ru.bench.runner.sandbox.ProcessExecutor;

final class GitSnapshotBuilderTest {

    private final ProcessExecutor executor = new ProcessExecutor();
    private final GitSnapshotBuilder builder = new GitSnapshotBuilder("git", executor);

    @Test
    void fetchesByRepoUrlAndBranchArchivesCommitsDiffsTestsAndCapturesIndependentPatch(@TempDir Path tempDir)
            throws IOException, InterruptedException {
        Path originWork = tempDir.resolve("origin-work");
        Files.createDirectories(originWork.resolve("src/main/java"));
        Files.createDirectories(originWork.resolve("src/test/java"));
        Files.createDirectories(originWork.resolve("src/test/resources/scenarios/PAY-1"));

        git(originWork, "init", "-b", "release/1.0");
        git(originWork, "config", "user.name", "Tester");
        git(originWork, "config", "user.email", "tester@local");

        // Файл, добавленный с -f вопреки .gitignore, тоже должен сохраниться в чистом 1-коммитном git агента.
        Files.writeString(originWork.resolve(".gitignore"), "*.keep-ignored\n");
        Files.writeString(originWork.resolve("tracked.keep-ignored"), "must-stay\n");
        Files.writeString(originWork.resolve("src/main/java/App.java"), "class App { int calc() { return 0; } }\n");
        Files.writeString(
                originWork.resolve("src/test/resources/scenarios/PAY-1/scenario.json"),
                "{\"enabled\": false}\n");
        git(originWork, "add", "-A");
        git(originWork, "add", "-f", "tracked.keep-ignored");
        git(originWork, "commit", "-m", "base commit");
        String baseCommit = git(originWork, "rev-parse", "HEAD").trim();

        // Цепочка из 2 коммитов решения: dev-1 + solutionCommit (с новым unit-тестом и кириллическим именем).
        Files.writeString(originWork.resolve("src/main/java/App.java"), "class App { int calc() { return 42; } }\n");
        git(originWork, "add", "-A");
        git(originWork, "commit", "-m", "dev step 1");

        Files.writeString(originWork.resolve("src/test/java/NewUnitTest.java"), "class NewUnitTest {}\n");
        Files.writeString(originWork.resolve("src/test/resources/сценарий тест.json"), "{}\n");
        git(originWork, "add", "-A");
        git(originWork, "commit", "-m", "solution commit");
        String solutionCommit = git(originWork, "rev-parse", "HEAD").trim();

        // Готовим bare remote и проверяем авто-клонирование + fetch по repoUrl и branch.
        Path bareRemote = tempDir.resolve("remote-orders.git");
        git(tempDir, "clone", "--bare", originWork.toString(), bareRemote.toString());

        CaseSpec spec = new CaseSpec(
                1,
                "PAY-1",
                null,
                bareRemote.toUri().toString(),
                "release/1.0",
                baseCommit,
                solutionCommit,
                null,
                10,
                List.of(new SuiteSpec(
                        "unit", SuiteSpec.Source.SOLUTION, false, List.of(), null, null, null, "files", null,
                        List.of("test"), null, null, null)));

        GitSnapshotBuilder.ResolvedRepo resolved = builder.ensureRepoAndCommits(
                spec, null, tempDir.resolve("mirrors-cache"));
        assertEquals(baseCommit, resolved.baseCommit());
        assertEquals(solutionCommit, resolved.solutionCommit());

        // Перевёрнутые коммиты (solution раньше base) должны падать Fail Fast.
        CaseSpec badOrder = new CaseSpec(
                1, "PAY-1", null, bareRemote.toUri().toString(), "release/1.0",
                solutionCommit, baseCommit, null, 10, spec.suites());
        assertThrows(
                IOException.class,
                () -> builder.ensureRepoAndCommits(badOrder, null, tempDir.resolve("mirrors-cache")));

        // Проверяем diffPaths (-z) и filterTestPaths.
        GitSnapshotBuilder.CommitDiff testDiff = GitSnapshotBuilder.filterTestPaths(
                builder.diffPaths(resolved.mirrorDir(), baseCommit, solutionCommit));
        assertTrue(testDiff.addedOrModified().contains("src/test/java/NewUnitTest.java"));
        assertTrue(testDiff.addedOrModified().contains("src/test/resources/сценарий тест.json"));
        assertFalse(testDiff.addedOrModified().contains("src/main/java/App.java"));

        // Экспорт через git archive и сборка 1-коммитного чистого git агента.
        Path rawBase = tempDir.resolve("raw-base");
        Path agentRepo = tempDir.resolve("agent-repo");
        Path publicBase = tempDir.resolve("public-base");
        builder.exportCommitTree(resolved.mirrorDir(), baseCommit, rawBase);
        builder.buildCleanAgentRepo(
                rawBase,
                agentRepo,
                List.of(dir -> FileOps.deleteRecursively(dir.resolve("src/test/resources/scenarios/PAY-1"))),
                List.of("src/test/resources/scenarios/PAY-1"));
        FileOps.copyTree(agentRepo, publicBase, java.util.Set.of(".git"));

        assertEquals("1", git(agentRepo, "rev-list", "--all", "--count").trim());
        assertTrue(Files.isRegularFile(agentRepo.resolve("tracked.keep-ignored")));
        assertFalse(Files.exists(agentRepo.resolve("src/test/resources/scenarios/PAY-1")));
        assertFalse(Files.exists(agentRepo.resolve("src/test/java/NewUnitTest.java")));

        // Даже если агент сломает свой .git, captureCandidatePatch снимет независимый валидный diff.
        FileOps.deleteRecursively(agentRepo.resolve(".git"));
        Files.writeString(agentRepo.resolve("src/main/java/App.java"), "class App { int calc() { return 77; } }\n");
        Files.writeString(agentRepo.resolve("src/main/java/Added.java"), "class Added {\n    int x() { return 1; }\n}\n");

        String patch = builder.captureCandidatePatch(publicBase, agentRepo);
        assertTrue(patch.contains("return 77"));
        assertTrue(patch.contains("@@ -0,0 +1,3 @@"));
        assertTrue(patch.contains("+class Added {"));

        // Проверяем применение доверенных тестовых файлов из solutionCommit.
        Path evalDir = tempDir.resolve("eval-dir");
        FileOps.copyTree(rawBase, evalDir, java.util.Set.of(".git"));
        builder.applyPathsFromCommit(
                resolved.mirrorDir(), solutionCommit, evalDir, testDiff.addedOrModified(), testDiff.deleted());
        assertTrue(Files.isRegularFile(evalDir.resolve("src/test/java/NewUnitTest.java")));
        assertTrue(Files.isRegularFile(evalDir.resolve("src/test/resources/сценарий тест.json")));
    }

    private String git(Path dir, String... args) throws IOException, InterruptedException {
        List<String> cmd = new java.util.ArrayList<>(args.length + 1);
        cmd.add("git");
        cmd.addAll(List.of(args));
        ProcessExecutor.Result res = executor.run(cmd, dir, Map.of(), Duration.ofSeconds(30));
        assertEquals(0, res.exitCode(), () -> "git failed: " + res.stderr());
        return res.stdout();
    }
}
