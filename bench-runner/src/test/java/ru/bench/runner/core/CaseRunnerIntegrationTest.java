package ru.bench.runner.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.bench.contract.CaseLoader;
import ru.bench.runner.config.RepoEntry;
import ru.bench.runner.config.RunnerConfig;
import ru.bench.runner.git.GitSnapshotBuilder;
import ru.bench.runner.maven.MavenRunner;
import ru.bench.runner.maven.SurefireXmlParser;
import ru.bench.runner.model.CaseRun;
import ru.bench.runner.model.SuiteRun;
import ru.bench.runner.provider.StubProvider;
import ru.bench.runner.report.HtmlReportWriter;
import ru.bench.runner.report.JsonReportWriter;
import ru.bench.runner.sandbox.ProcessExecutor;
import ru.bench.runner.sandbox.SandboxManager;
import ru.bench.runner.shiftleft.FileShiftLeftAdapter;
import ru.bench.runner.trace.NdjsonTraceSink;

/**
 * Сквозные интеграционные тесты CaseRunner на настоящем Git и настоящем Maven
 * с 1 Java-тестом shift-left поверх папки JSON и детерминированным StubProvider.
 */
final class CaseRunnerIntegrationTest {

    private final ProcessExecutor executor = new ProcessExecutor();

    @Test
    void runsBatchIsolatingBrokenCaseAndPassesValidCaseWithHiddenShiftLeftAndUnit(@TempDir Path tempDir)
            throws Exception {
        Path mirror = tempDir.resolve("mirror-payments");
        String baseCommit = createSampleMavenRepo(mirror, false);

        Path brokenCase = tempDir.resolve("cases/BROKEN-1");
        Files.createDirectories(brokenCase);
        Files.writeString(brokenCase.resolve("case.json"), "{ invalid json");

        Path validCase = createCompactCaseBundle(tempDir.resolve("cases/PAY-42"), baseCommit);
        Path solutionDir = tempDir.resolve("stub-solution");
        Files.createDirectories(solutionDir.resolve("src/main/java/ru/demo"));
        Files.writeString(solutionDir.resolve("src/main/java/ru/demo/DiscountService.java"), """
                package ru.demo;

                public final class DiscountService {
                    public int applyLimit(int amount) {
                        return Math.min(amount, 100);
                    }

                    public int bonusFor(int amount) {
                        return amount >= 100 ? 10 : 0;
                    }
                }
                """);

        Path outDir = tempDir.resolve("out");
        CaseRunner runner = buildRunner(tempDir, mirror);

        List<CaseRun> runs = runner.runBatchDirs(List.of(brokenCase, validCase), new StubProvider(solutionDir), outDir);

        assertEquals(2, runs.size());
        assertEquals(CaseRun.Status.EVAL_ERROR, runs.get(0).status());

        CaseRun run = runs.get(1);
        assertEquals(CaseRun.Status.PASSED, run.status());
        assertNotNull(run.agent());
        assertEquals(3, run.suites().size());
        assertEquals(SuiteRun.Status.TESTS_FAILED, findPhase(run, SuiteRun.Phase.PREFLIGHT_SHIFT_LEFT).status());
        assertEquals(SuiteRun.Status.PASSED, findPhase(run, SuiteRun.Phase.EVAL_SHIFT_LEFT).status());
        assertEquals(SuiteRun.Status.PASSED, findPhase(run, SuiteRun.Phase.EVAL_UNIT).status());

        assertTrue(Files.isRegularFile(outDir.resolve("index.html")));
        assertTrue(Files.isRegularFile(outDir.resolve("summary.json")));
        assertTrue(Files.isRegularFile(run.artifactsDir().resolve("trace.ndjson")));
        assertTrue(Files.isRegularFile(run.artifactsDir().resolve("agent.patch")));
        assertTrue(Files.readString(outDir.resolve("index.html")).contains("PAY-42"));
    }

    @Test
    void skipsCaseWithoutStartingAgentWhenShiftLeftIsAlreadyGreenOnBase(@TempDir Path tempDir) throws Exception {
        Path mirror = tempDir.resolve("mirror-already-green");
        String baseCommit = createSampleMavenRepo(mirror, true);
        Path caseDir = createCompactCaseBundle(tempDir.resolve("cases/PAY-99"), baseCommit);

        CaseRun run = buildRunner(tempDir, mirror)
                .runBatchDirs(List.of(caseDir), new StubProvider(null), tempDir.resolve("out-skip"))
                .getFirst();

        assertEquals(CaseRun.Status.SKIPPED_BASELINE_NOT_RED, run.status());
        assertNull(run.agent(), "При зелёном Preflight агент не должен запускаться");
        assertEquals(1, run.suites().size());
        assertEquals(SuiteRun.Phase.PREFLIGHT_SHIFT_LEFT, run.suites().getFirst().phase());
    }

    @Test
    void isolatesUnitTestCompileErrorFromPassingShiftLeftSuite(@TempDir Path tempDir) throws Exception {
        Path mirror = tempDir.resolve("mirror-partial");
        String baseCommit = createSampleMavenRepo(mirror, false);
        Path caseDir = createCompactCaseBundle(tempDir.resolve("cases/PAY-77"), baseCommit);

        Path partialSolution = tempDir.resolve("partial-solution");
        Files.createDirectories(partialSolution.resolve("src/main/java/ru/demo"));
        Files.writeString(partialSolution.resolve("src/main/java/ru/demo/DiscountService.java"), """
                package ru.demo;

                public final class DiscountService {
                    public int applyLimit(int amount) {
                        return Math.min(amount, 100);
                    }
                }
                """);

        CaseRun run = buildRunner(tempDir, mirror)
                .runBatchDirs(List.of(caseDir), new StubProvider(partialSolution), tempDir.resolve("out-partial"))
                .getFirst();

        assertEquals(CaseRun.Status.FAILED, run.status());
        assertEquals(SuiteRun.Status.PASSED, findPhase(run, SuiteRun.Phase.EVAL_SHIFT_LEFT).status());
        assertEquals(SuiteRun.Status.TEST_COMPILE_ERROR, findPhase(run, SuiteRun.Phase.EVAL_UNIT).status());
    }

    private CaseRunner buildRunner(Path tempDir, Path mirror) {
        RunnerConfig config = new RunnerConfig(
                tempDir.resolve("runner-private"),
                tempDir.resolve("agent-work"),
                tempDir.resolve("eval-work"),
                null,
                null,
                "git",
                List.of("rm -rf", "sudo"),
                Map.of("payments", new RepoEntry(mirror, null, null)),
                Map.of());

        FileShiftLeftAdapter fileAdapter = new FileShiftLeftAdapter();
        return new CaseRunner(
                config,
                new CaseLoader(),
                Map.of(FileShiftLeftAdapter.ID, fileAdapter),
                new GitSnapshotBuilder("git", executor),
                new SandboxManager(),
                new MavenRunner(executor, Map.of(SurefireXmlParser.ID, new SurefireXmlParser())),
                new BaselineValidator(),
                NdjsonTraceSink::new,
                List.of(new JsonReportWriter(), new HtmlReportWriter()));
    }

    private String createSampleMavenRepo(Path repoDir, boolean alreadyImplemented) throws Exception {
        Files.createDirectories(repoDir.resolve("src/main/java/ru/demo"));
        Files.createDirectories(repoDir.resolve("src/test/java/ru/demo"));
        Files.createDirectories(repoDir.resolve("src/test/resources/shift-left/cap-100"));

        Files.writeString(repoDir.resolve("pom.xml"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>ru.demo</groupId>
                  <artifactId>payments-sample</artifactId>
                  <version>1.0.0</version>
                  <properties>
                    <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
                    <maven.compiler.release>21</maven.compiler.release>
                  </properties>
                  <dependencies>
                    <dependency>
                      <groupId>org.junit.jupiter</groupId>
                      <artifactId>junit-jupiter</artifactId>
                      <version>5.12.2</version>
                      <scope>test</scope>
                    </dependency>
                  </dependencies>
                  <build>
                    <plugins>
                      <plugin>
                        <groupId>org.apache.maven.plugins</groupId>
                        <artifactId>maven-surefire-plugin</artifactId>
                        <version>3.5.3</version>
                      </plugin>
                    </plugins>
                  </build>
                </project>
                """);

        String body = alreadyImplemented ? "return Math.min(amount, 100);" : "return amount;";
        Files.writeString(repoDir.resolve("src/main/java/ru/demo/DiscountService.java"), """
                package ru.demo;

                public final class DiscountService {
                    public int applyLimit(int amount) {
                        %s
                    }
                }
                """.formatted(body));

        Files.writeString(repoDir.resolve("src/test/resources/shift-left/cap-100/scenario.json"), """
                {"enabled": false, "inputAmount": 250, "expectedAmount": 100}""");

        // 1 Java-тест, который гоняет JSON-сценарии и падает, если нужного сценария нет.
        Files.writeString(repoDir.resolve("src/test/java/ru/demo/JsonShiftLeftRunnerTest.java"), """
                package ru.demo;

                import static org.junit.jupiter.api.Assertions.assertEquals;
                import static org.junit.jupiter.api.Assertions.assertTrue;
                import java.nio.file.Files;
                import java.nio.file.Path;
                import org.junit.jupiter.api.Test;

                final class JsonShiftLeftRunnerTest {
                    @Test
                    void runAllShiftLeftScenarios() throws Exception {
                        Path file = Path.of("src/test/resources/shift-left/cap-100/scenario.json");
                        assertTrue(Files.isRegularFile(file), "Сценарий отсутствует");
                        String json = Files.readString(file);
                        if (!json.contains("\\"enabled\\" : true") && !json.contains("\\"enabled\\": true")) {
                            return;
                        }
                        assertEquals(100, new DiscountService().applyLimit(250), "LIMIT_CAP");
                    }
                }
                """);

        git(repoDir, "init", "-b", "main");
        git(repoDir, "config", "user.name", "Test");
        git(repoDir, "config", "user.email", "test@local");
        git(repoDir, "add", "-A");
        git(repoDir, "commit", "-m", "base with disabled json shift-left folder");
        return git(repoDir, "rev-parse", "HEAD").trim();
    }

    private Path createCompactCaseBundle(Path caseDir, String baseCommit) throws IOException {
        Path unitDir = caseDir.resolve("unit/src/test/java/ru/demo");
        Files.createDirectories(unitDir);

        Files.writeString(unitDir.resolve("DiscountBonusUnitTest.java"), """
                package ru.demo;

                import static org.junit.jupiter.api.Assertions.assertEquals;
                import org.junit.jupiter.api.Test;

                final class DiscountBonusUnitTest {
                    @Test
                    void grantsBonusAboveThreshold() {
                        assertEquals(10, new DiscountService().bonusFor(120));
                        assertEquals(0, new DiscountService().bonusFor(50));
                    }
                }
                """);

        // Короткий ~20-строчный case.json: прячет и JSON-папку, и Java-обёртку shift-left от агента.
        Files.writeString(caseDir.resolve("case.json"), """
                {
                  "schemaVersion": 1,
                  "repoId": "payments",
                  "baseCommit": "%s",
                  "shiftLeft": {
                    "adapterConfig": {
                      "hidePaths": [
                        "src/test/resources/shift-left/cap-100",
                        "src/test/java/ru/demo/JsonShiftLeftRunnerTest.java"
                      ],
                      "scenarioPaths": ["src/test/resources/shift-left/cap-100"],
                      "toggleFieldPath": "enabled"
                    },
                    "mavenArgs": ["test", "-Dtest=JsonShiftLeftRunnerTest"]
                  },
                  "unit": {
                    "assetsDir": "unit",
                    "mavenArgs": ["test", "-Dtest=DiscountBonusUnitTest"],
                    "expected": [{"scenario": "ru.demo.DiscountBonusUnitTest#grantsBonusAboveThreshold"}]
                  },
                  "baselineRed": [
                    {"test": {"scenario": "ru.demo.JsonShiftLeftRunnerTest#runAllShiftLeftScenarios"}, "messageContains": "LIMIT_CAP"}
                  ]
                }
                """.formatted(baseCommit));

        return caseDir;
    }

    private static SuiteRun findPhase(CaseRun run, SuiteRun.Phase phase) {
        return run.suites().stream().filter(s -> s.phase() == phase).findFirst().orElseThrow();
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
