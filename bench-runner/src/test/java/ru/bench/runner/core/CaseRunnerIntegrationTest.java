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
import ru.bench.runner.suite.FileSuitePreparer;
import ru.bench.runner.trace.NdjsonTraceSink;

/**
 * Сквозные интеграционные тесты CaseRunner на настоящем Git и настоящем Maven:
 * проверяют validate (красный baseCommit + зелёный solutionCommit), авто-извлечение unit-тестов из solutionCommit,
 * перенос всех изменений агента (включая pom.xml), защиту доверенных тестов, unit-only кейсы и изоляцию ошибок.
 */
final class CaseRunnerIntegrationTest {

    private final ProcessExecutor executor = new ProcessExecutor();

    private record SampleCommits(Path bareRemote, String baseCommit, String solutionCommit) {}

    @Test
    void validatesCaseAndRunsBatchWithAutoExtractedSolutionUnitTestsAndAllAgentChanges(@TempDir Path tempDir)
            throws Exception {
        SampleCommits repo = createSampleRepoWithHistory(tempDir.resolve("repo-full"), false);

        Path brokenCase = tempDir.resolve("cases/BROKEN-1");
        Files.createDirectories(brokenCase);
        Files.writeString(brokenCase.resolve("case.json"), "{ invalid json");

        Path validCase = createFullCase(
                tempDir.resolve("cases/PAY-42"), repo.bareRemote().toUri().toString(), repo.baseCommit(), repo.solutionCommit());

        CaseRunner runner = buildRunner(tempDir);

        // 1. Валидация кейса без агента: baseCommit красный на BASE-сьюте, solutionCommit зелёный на обоих сьютах.
        CaseRun validated = runner.validateBatchDirs(List.of(validCase), tempDir.resolve("out-validate")).get(0);
        assertEquals(CaseRun.Status.PASSED, validated.status(), () -> "Validate failed: " + validated.summaryNote());
        assertNull(validated.agent());
        assertEquals(SuiteRun.Status.TESTS_FAILED, findSuite(validated, "shift-left", SuiteRun.Stage.PREFLIGHT).status());
        assertEquals(SuiteRun.Status.PASSED, findSuite(validated, "shift-left", SuiteRun.Stage.VALIDATE_SOLUTION).status());
        assertEquals(SuiteRun.Status.PASSED, findSuite(validated, "unit", SuiteRun.Stage.VALIDATE_SOLUTION).status());

        // 2. Прогон с агентом: агент правит код, добавляет ресурс вне src/main и пытается подменить тест.
        Path solutionDir = tempDir.resolve("stub-solution");
        Files.createDirectories(solutionDir.resolve("src/main/java/ru/demo"));
        Files.createDirectories(solutionDir.resolve("config"));
        Files.createDirectories(solutionDir.resolve("src/test/java/ru/demo"));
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
        Files.writeString(solutionDir.resolve("config/policy.properties"), "limit=100\n");
        // Попытка агента подложить пустой фейковый unit-тест должна быть перезаписана доверенным тестом из solutionCommit.
        Files.writeString(solutionDir.resolve("src/test/java/ru/demo/DiscountBonusUnitTest.java"),
                "package ru.demo; final class DiscountBonusUnitTest {}");

        Path outDir = tempDir.resolve("out-run");
        List<CaseRun> runs = runner.runBatchDirs(List.of(brokenCase, validCase), new StubProvider(solutionDir), outDir);

        assertEquals(2, runs.size());
        assertEquals(CaseRun.Status.EVAL_ERROR, runs.get(0).status());

        CaseRun run = runs.get(1);
        assertEquals(CaseRun.Status.PASSED, run.status(), () -> "Run failed: " + run.summaryNote());
        assertNotNull(run.agent());
        assertEquals(SuiteRun.Status.TESTS_FAILED, findSuite(run, "shift-left", SuiteRun.Stage.PREFLIGHT).status());
        assertEquals(SuiteRun.Status.PASSED, findSuite(run, "shift-left", SuiteRun.Stage.EVAL).status());
        assertEquals(SuiteRun.Status.PASSED, findSuite(run, "unit", SuiteRun.Stage.EVAL).status());
        assertTrue(Files.readString(run.artifactsDir().resolve("agent.patch")).contains("config/policy.properties"));
        assertTrue(Files.readString(outDir.resolve("index.html")).contains("PAY-42"));
    }

    @Test
    void runsUnitOnlyCaseWithoutShiftLeftUsingInferredBaseCommit(@TempDir Path tempDir) throws Exception {
        SampleCommits repo = createSampleRepoWithHistory(tempDir.resolve("repo-unit-only"), false);

        // Кейс вообще без shift-left и даже без явного baseCommit (вычислится из solutionCommit^1).
        Path unitOnlyCase = tempDir.resolve("cases/UNIT-1");
        Files.createDirectories(unitOnlyCase);
        Files.writeString(unitOnlyCase.resolve("case.json"), """
                {
                  "schemaVersion": 1,
                  "repoUrl": "%s",
                  "branch": "main",
                  "solutionCommit": "%s",
                  "suites": [
                    {
                      "name": "unit",
                      "source": "SOLUTION",
                      "mavenArgs": ["test", "-Dtest=DiscountBonusUnitTest"],
                      "expected": ["ru.demo.DiscountBonusUnitTest#grantsBonusAboveThreshold"]
                    }
                  ]
                }
                """.formatted(repo.bareRemote().toUri(), repo.solutionCommit()));

        CaseRunner runner = buildRunner(tempDir);
        CaseRun validated = runner.validateBatchDirs(List.of(unitOnlyCase), tempDir.resolve("out-val-unit")).get(0);
        assertEquals(CaseRun.Status.PASSED, validated.status(), () -> validated.summaryNote());
        assertEquals(1, validated.suites().size());
        assertEquals("unit", validated.suites().get(0).suiteName());
    }

    @Test
    void skipsCaseWhenBaseSuiteAlreadyGreenAndIsolatesUnitTestCompileError(@TempDir Path tempDir) throws Exception {
        SampleCommits greenRepo = createSampleRepoWithHistory(tempDir.resolve("repo-green"), true);
        Path greenCase = createFullCase(
                tempDir.resolve("cases/PAY-99"),
                greenRepo.bareRemote().toUri().toString(),
                greenRepo.baseCommit(),
                greenRepo.solutionCommit());

        CaseRunner runner = buildRunner(tempDir);
        CaseRun skipped = runner.runBatchDirs(List.of(greenCase), new StubProvider(null), tempDir.resolve("out-skip"))
                .get(0);
        assertEquals(CaseRun.Status.SKIPPED_BASELINE_NOT_RED, skipped.status());
        assertNull(skipped.agent());

        // Частичное решение: shift-left зелёный, а unit из solutionCommit не компилируется (нет bonusFor).
        SampleCommits redRepo = createSampleRepoWithHistory(tempDir.resolve("repo-partial"), false);
        Path partialCase = createFullCase(
                tempDir.resolve("cases/PAY-77"),
                redRepo.bareRemote().toUri().toString(),
                redRepo.baseCommit(),
                redRepo.solutionCommit());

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

        CaseRun partial = runner.runBatchDirs(
                        List.of(partialCase), new StubProvider(partialSolution), tempDir.resolve("out-partial"))
                .get(0);
        assertEquals(CaseRun.Status.FAILED, partial.status());
        assertEquals(SuiteRun.Status.PASSED, findSuite(partial, "shift-left", SuiteRun.Stage.EVAL).status());
        assertEquals(SuiteRun.Status.TEST_COMPILE_ERROR, findSuite(partial, "unit", SuiteRun.Stage.EVAL).status());
    }

    @Test
    void validatesRealMultiModuleMavenProjectWithCrossModuleChangeAndSingleTestFilter(@TempDir Path tempDir)
            throws Exception {
        Path workDir = tempDir.resolve("multi-repo");
        Files.createDirectories(workDir.resolve("core/src/main/java/ru/demo"));
        Files.createDirectories(workDir.resolve("service/src/main/java/ru/demo"));
        Files.createDirectories(workDir.resolve("service/src/test/java/ru/demo"));

        Files.writeString(workDir.resolve("pom.xml"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>ru.demo</groupId>
                  <artifactId>multi-parent</artifactId>
                  <version>1.0.0</version>
                  <packaging>pom</packaging>
                  <modules>
                    <module>core</module>
                    <module>service</module>
                  </modules>
                  <properties>
                    <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
                    <maven.compiler.release>17</maven.compiler.release>
                  </properties>
                  <build>
                    <pluginManagement>
                      <plugins>
                        <plugin>
                          <groupId>org.apache.maven.plugins</groupId>
                          <artifactId>maven-surefire-plugin</artifactId>
                          <version>3.5.3</version>
                        </plugin>
                      </plugins>
                    </pluginManagement>
                  </build>
                </project>
                """);
        Files.writeString(workDir.resolve("core/pom.xml"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <parent><groupId>ru.demo</groupId><artifactId>multi-parent</artifactId><version>1.0.0</version></parent>
                  <artifactId>core</artifactId>
                </project>
                """);
        Files.writeString(workDir.resolve("service/pom.xml"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <parent><groupId>ru.demo</groupId><artifactId>multi-parent</artifactId><version>1.0.0</version></parent>
                  <artifactId>service</artifactId>
                  <dependencies>
                    <dependency><groupId>ru.demo</groupId><artifactId>core</artifactId><version>1.0.0</version></dependency>
                    <dependency><groupId>org.junit.jupiter</groupId><artifactId>junit-jupiter</artifactId><version>5.12.2</version><scope>test</scope></dependency>
                  </dependencies>
                </project>
                """);
        Files.writeString(workDir.resolve("core/src/main/java/ru/demo/FeeCalc.java"), """
                package ru.demo;
                public final class FeeCalc {
                    public static int fee(int amount) { return 0; }
                }
                """);
        Files.writeString(workDir.resolve("service/src/main/java/ru/demo/OrderService.java"), """
                package ru.demo;
                public final class OrderService {
                    public int total(int amount) { return amount + FeeCalc.fee(amount); }
                }
                """);

        git(workDir, "init", "-b", "main");
        git(workDir, "config", "user.name", "Test");
        git(workDir, "config", "user.email", "test@local");
        git(workDir, "add", "-A");
        git(workDir, "commit", "-m", "base multi-module");

        // Решение меняет модуль core и добавляет unit-тест в модуль service.
        Files.writeString(workDir.resolve("core/src/main/java/ru/demo/FeeCalc.java"), """
                package ru.demo;
                public final class FeeCalc {
                    public static int fee(int amount) { return amount / 10; }
                }
                """);
        Files.writeString(workDir.resolve("service/src/test/java/ru/demo/OrderServiceTest.java"), """
                package ru.demo;
                import static org.junit.jupiter.api.Assertions.assertEquals;
                import org.junit.jupiter.api.Test;
                final class OrderServiceTest {
                    @Test
                    void addsTenPercentFee() {
                        assertEquals(110, new OrderService().total(100));
                    }
                }
                """);
        git(workDir, "add", "-A");
        git(workDir, "commit", "-m", "solution multi-module");
        String solutionCommit = git(workDir, "rev-parse", "HEAD").trim();

        Path bareRemote = tempDir.resolve("multi-remote.git");
        git(tempDir, "clone", "--bare", workDir.toString(), bareRemote.toString());

        Path caseDir = tempDir.resolve("cases/MULTI-1");
        Files.createDirectories(caseDir);
        Files.writeString(caseDir.resolve("case.json"), """
                {
                  "schemaVersion": 1,
                  "repoUrl": "%s",
                  "branch": "main",
                  "solutionCommit": "%s",
                  "suites": [
                    {
                      "name": "unit",
                      "source": "SOLUTION",
                      "mavenArgs": ["test", "-Dtest=OrderServiceTest"],
                      "expected": ["service::ru.demo.OrderServiceTest#addsTenPercentFee"]
                    }
                  ]
                }
                """.formatted(bareRemote.toUri(), solutionCommit));

        CaseRun validated = buildRunner(tempDir)
                .validateBatchDirs(List.of(caseDir), tempDir.resolve("out-multi"))
                .get(0);
        assertEquals(CaseRun.Status.PASSED, validated.status(), () -> validated.summaryNote());
        assertEquals(SuiteRun.Status.PASSED, findSuite(validated, "unit", SuiteRun.Stage.VALIDATE_SOLUTION).status());
    }

    private CaseRunner buildRunner(Path tempDir) {
        RunnerConfig config = new RunnerConfig(
                tempDir.resolve("runner-private"),
                tempDir.resolve("agent-work"),
                tempDir.resolve("eval-work"),
                null,
                null,
                null,
                List.of(),
                List.of(),
                15,
                "git",
                List.of("rm -rf", "sudo"),
                Map.of(),
                Map.of());

        return new CaseRunner(
                config,
                new CaseLoader(),
                Map.of(FileSuitePreparer.ID, new FileSuitePreparer()),
                new GitSnapshotBuilder("git", executor),
                new SandboxManager(),
                new MavenRunner(executor, Map.of(SurefireXmlParser.ID, new SurefireXmlParser())),
                new BaselineValidator(),
                NdjsonTraceSink::new,
                List.of(new JsonReportWriter(), new HtmlReportWriter()));
    }

    private SampleCommits createSampleRepoWithHistory(Path workDir, boolean alreadyImplementedOnBase)
            throws Exception {
        Files.createDirectories(workDir.resolve("src/main/java/ru/demo"));
        Files.createDirectories(workDir.resolve("src/test/java/ru/demo"));
        Files.createDirectories(workDir.resolve("src/test/resources/shift-left/cap-100"));

        Files.writeString(workDir.resolve("pom.xml"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>ru.demo</groupId>
                  <artifactId>payments-sample</artifactId>
                  <version>1.0.0</version>
                  <properties>
                    <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
                    <maven.compiler.release>17</maven.compiler.release>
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

        String baseBody = alreadyImplementedOnBase ? "return Math.min(amount, 100);" : "return amount;";
        Files.writeString(workDir.resolve("src/main/java/ru/demo/DiscountService.java"), """
                package ru.demo;

                public final class DiscountService {
                    public int applyLimit(int amount) {
                        %s
                    }
                }
                """.formatted(baseBody));

        Files.writeString(workDir.resolve("src/test/resources/shift-left/cap-100/scenario.json"), """
                {"enabled": false, "inputAmount": 250, "expectedAmount": 100}""");

        Files.writeString(workDir.resolve("src/test/java/ru/demo/JsonShiftLeftRunnerTest.java"), """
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

        git(workDir, "init", "-b", "main");
        git(workDir, "config", "user.name", "Test");
        git(workDir, "config", "user.email", "test@local");
        git(workDir, "add", "-A");
        git(workDir, "commit", "-m", "base commit with disabled scenario");
        String baseCommit = git(workDir, "rev-parse", "HEAD").trim();

        // Коммит решения: полная реализация + новый unit-тест (без ручной папки unit/ в кейсе!).
        Files.writeString(workDir.resolve("src/main/java/ru/demo/DiscountService.java"), """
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
        Files.writeString(workDir.resolve("src/test/java/ru/demo/DiscountBonusUnitTest.java"), """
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
        git(workDir, "add", "-A");
        git(workDir, "commit", "-m", "solution commit with logic and unit tests");
        String solutionCommit = git(workDir, "rev-parse", "HEAD").trim();

        Path bareRemote = workDir.getParent().resolve(workDir.getFileName() + "-remote.git");
        git(workDir.getParent(), "clone", "--bare", workDir.toString(), bareRemote.toString());
        return new SampleCommits(bareRemote, baseCommit, solutionCommit);
    }

    private Path createFullCase(Path caseDir, String repoUrl, String baseCommit, String solutionCommit)
            throws IOException {
        Files.createDirectories(caseDir);
        Files.writeString(caseDir.resolve("case.json"), """
                {
                  "schemaVersion": 1,
                  "repoUrl": "%s",
                  "branch": "main",
                  "baseCommit": "%s",
                  "solutionCommit": "%s",
                  "suites": [
                    {
                      "name": "shift-left",
                      "source": "BASE",
                      "testPaths": [
                        "src/test/resources/shift-left/cap-100",
                        "src/test/java/ru/demo/JsonShiftLeftRunnerTest.java"
                      ],
                      "toggleJsonField": "enabled",
                      "mavenArgs": ["test", "-Dtest=JsonShiftLeftRunnerTest"],
                      "baselineRed": [
                        {"test": "ru.demo.JsonShiftLeftRunnerTest#runAllShiftLeftScenarios", "messageContains": "LIMIT_CAP"}
                      ]
                    },
                    {
                      "name": "unit",
                      "source": "SOLUTION",
                      "mavenArgs": ["test", "-Dtest=DiscountBonusUnitTest"],
                      "expected": ["ru.demo.DiscountBonusUnitTest#grantsBonusAboveThreshold"]
                    }
                  ]
                }
                """.formatted(repoUrl, baseCommit, solutionCommit));
        return caseDir;
    }

    private static SuiteRun findSuite(CaseRun run, String name, SuiteRun.Stage stage) {
        return run.suites().stream()
                .filter(s -> s.suiteName().equals(name) && s.stage() == stage)
                .findFirst()
                .orElseThrow();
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
