package ru.bench.runner.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.bench.contract.ReportSource;
import ru.bench.contract.SuiteSpec;
import ru.bench.runner.config.RepoEntry;
import ru.bench.runner.config.RunnerConfig;
import ru.bench.runner.model.SuiteRun;
import ru.bench.runner.sandbox.ProcessExecutor;

final class MavenRunnerTest {

    @Test
    void doesNotAllowGreenNeighborModuleTestToSatisfyMissingTargetModuleTest(@TempDir Path tempDir) throws Exception {
        Path projectDir = tempDir.resolve("multi");
        Files.createDirectories(projectDir);
        Path fakeMvn = createFakeMavenWritingModuleBXml(tempDir);

        MavenRunner runner = new MavenRunner(new ProcessExecutor(), Map.of(SurefireXmlParser.ID, new SurefireXmlParser()));
        String expectedModuleA = "module-a::ru.demo.SameTest#works";
        RepoEntry repoEntry = new RepoEntry(tempDir, null, fakeMvn.toString(), null, List.of());
        RunnerConfig runnerConfig = RunnerConfig.defaults();

        SuiteSpec defaultReportsSuite = new SuiteSpec(
                "unit", SuiteSpec.Source.BASE, false, List.of(), null, null, null, "files", null,
                List.of("test"), null, List.of(expectedModuleA), null);
        SuiteRun defaultRes = runner.runSuite(
                SuiteRun.Stage.EVAL,
                projectDir,
                defaultReportsSuite,
                List.of(),
                repoEntry,
                runnerConfig,
                tempDir.resolve("maven-default.log"));
        assertEquals(SuiteRun.Status.INCOMPLETE, defaultRes.status());

        SuiteSpec explicitModuleASuite = new SuiteSpec(
                "unit", SuiteSpec.Source.BASE, false, List.of(), null, null, null, "files", null,
                List.of("test"),
                List.of(new ReportSource("module-a", "surefire", SurefireXmlParser.ID, "**/target/surefire-reports/TEST-*.xml")),
                List.of(expectedModuleA),
                null);
        SuiteRun explicitRes = runner.runSuite(
                SuiteRun.Stage.EVAL,
                projectDir,
                explicitModuleASuite,
                List.of(),
                repoEntry,
                runnerConfig,
                tempDir.resolve("maven-explicit.log"));
        assertEquals(SuiteRun.Status.NO_TESTS, explicitRes.status());
    }

    @Test
    void distinguishesMainCompileFailureInMultiModuleReactorFromTestCompileFailure(@TempDir Path tempDir)
            throws Exception {
        Path projectDir = tempDir.resolve("reactor");
        Files.createDirectories(projectDir);
        // Модуль A прошёл :testCompile, но модуль B упал на :compile — это BUILD_ERROR, а не TEST_COMPILE_ERROR.
        Path fakeMainCompileFail = createFakeMavenWithLog(tempDir, "main-fail", 1, """
                [INFO] --- compiler:3.14.0:testCompile (default-testCompile) @ module-a ---
                [INFO] --- compiler:3.14.0:compile (default-compile) @ module-b ---
                [ERROR] COMPILATION ERROR :
                [ERROR] Failed to execute goal org.apache.maven.plugins:maven-compiler-plugin:3.14.0:compile (default-compile) on project module-b: Compilation failure
                """);
        Path fakeKotlinTestCompileFail = createFakeMavenWithLog(tempDir, "kotlin-test-fail", 1, """
                [ERROR] Failed to execute goal org.jetbrains.kotlin:kotlin-maven-plugin:2.1.0:test-compile (test-compile) on project module-b: Compilation failure
                """);

        MavenRunner runner = new MavenRunner(new ProcessExecutor(), Map.of(SurefireXmlParser.ID, new SurefireXmlParser()));
        SuiteSpec suite = new SuiteSpec(
                "unit", SuiteSpec.Source.BASE, false, List.of(), null, null, null, "files", null,
                List.of("test"), null, List.of(), null);

        SuiteRun mainFail = runner.runSuite(
                SuiteRun.Stage.EVAL,
                projectDir,
                suite,
                List.of(),
                new RepoEntry(tempDir, null, fakeMainCompileFail.toString(), null, List.of()),
                RunnerConfig.defaults(),
                tempDir.resolve("main-fail.log"));
        assertEquals(SuiteRun.Status.BUILD_ERROR, mainFail.status());

        SuiteRun kotlinTestFail = runner.runSuite(
                SuiteRun.Stage.EVAL,
                projectDir,
                suite,
                List.of(),
                new RepoEntry(tempDir, null, fakeKotlinTestCompileFail.toString(), null, List.of()),
                RunnerConfig.defaults(),
                tempDir.resolve("kotlin-test-fail.log"));
        assertEquals(SuiteRun.Status.TEST_COMPILE_ERROR, kotlinTestFail.status());
    }

    private static Path createFakeMavenWritingModuleBXml(Path dir) throws Exception {
        if (ProcessExecutor.isWindows()) {
            Path script = dir.resolve("fake-mvn-ok.cmd");
            Files.writeString(script, """
                    @echo off
                    mkdir module-b\\target\\surefire-reports 2>nul
                    echo ^<testsuite name="ru.demo.SameTest" tests="1"^>^<testcase classname="ru.demo.SameTest" name="works"/^>^</testsuite^> > module-b\\target\\surefire-reports\\TEST-SameTest.xml
                    exit /b 0
                    """);
            return script;
        }
        Path script = dir.resolve("fake-mvn-ok.sh");
        Files.writeString(script, """
                #!/bin/sh
                mkdir -p module-b/target/surefire-reports
                cat << 'EOF' > module-b/target/surefire-reports/TEST-SameTest.xml
                <testsuite name="ru.demo.SameTest" tests="1"><testcase classname="ru.demo.SameTest" name="works"/></testsuite>
                EOF
                exit 0
                """);
        script.toFile().setExecutable(true);
        return script;
    }

    private static Path createFakeMavenWithLog(Path dir, String name, int exitCode, String log) throws Exception {
        Path logFile = dir.resolve(name + "-out.txt");
        Files.writeString(logFile, log);
        if (ProcessExecutor.isWindows()) {
            Path script = dir.resolve("fake-mvn-" + name + ".cmd");
            Files.writeString(script, "@echo off\ntype \"" + logFile + "\"\nexit /b " + exitCode + "\n");
            return script;
        }
        Path script = dir.resolve("fake-mvn-" + name + ".sh");
        Files.writeString(script, "#!/bin/sh\ncat '" + logFile + "'\nexit " + exitCode + "\n");
        script.toFile().setExecutable(true);
        return script;
    }
}
