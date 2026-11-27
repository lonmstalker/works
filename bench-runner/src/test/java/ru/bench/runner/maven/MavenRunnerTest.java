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
import ru.bench.contract.TestId;
import ru.bench.runner.config.RepoEntry;
import ru.bench.runner.model.SuiteRun;
import ru.bench.runner.sandbox.ProcessExecutor;

final class MavenRunnerTest {

    @Test
    void doesNotAllowGreenNeighborModuleTestToSatisfyMissingTargetModuleTest(@TempDir Path tempDir) throws Exception {
        // Имитируем многомодульный проект: есть XML только в module-b, а целевой тест ждали в module-a
        // (проверяем как с дефолтным ReportSource(".", ...), так и с явным ReportSource("module-a", ...)).
        Path projectDir = tempDir.resolve("multi");
        Files.createDirectories(projectDir);
        Path fakeMvn = createFakeMavenWritingModuleBXml(tempDir);

        MavenRunner runner = new MavenRunner(new ProcessExecutor(), Map.of(SurefireXmlParser.ID, new SurefireXmlParser()));
        TestId expectedModuleA = new TestId("module-a", "surefire", "ru.demo.SameTest#works");

        SuiteSpec defaultReportsSuite = new SuiteSpec(null, null, List.of("test"), null, List.of(expectedModuleA));
        SuiteRun defaultRes = runner.runSuite(
                SuiteRun.Phase.EVAL_SHIFT_LEFT,
                projectDir,
                defaultReportsSuite,
                List.of(),
                new RepoEntry(tempDir, null, fakeMvn.toString()),
                null,
                tempDir.resolve("maven-default.log"));
        assertEquals(SuiteRun.Status.INCOMPLETE, defaultRes.status());

        SuiteSpec explicitModuleASuite = new SuiteSpec(
                null,
                null,
                List.of("test"),
                List.of(new ReportSource("module-a", "surefire", SurefireXmlParser.ID, "**/target/surefire-reports/TEST-*.xml")),
                List.of(expectedModuleA));
        SuiteRun explicitRes = runner.runSuite(
                SuiteRun.Phase.EVAL_SHIFT_LEFT,
                projectDir,
                explicitModuleASuite,
                List.of(),
                new RepoEntry(tempDir, null, fakeMvn.toString()),
                null,
                tempDir.resolve("maven-explicit.log"));
        assertEquals(SuiteRun.Status.NO_TESTS, explicitRes.status());
    }

    @Test
    void classifiesNonZeroMavenExitWithoutXmlAsBuildErrorEvenWithExpectedTests(@TempDir Path tempDir) throws Exception {
        Path projectDir = tempDir.resolve("broken");
        Files.createDirectories(projectDir);
        Path fakeMvn = createFakeFailingMaven(tempDir);

        MavenRunner runner = new MavenRunner(new ProcessExecutor(), Map.of(SurefireXmlParser.ID, new SurefireXmlParser()));
        SuiteSpec suite = new SuiteSpec(
                null,
                null,
                List.of("test"),
                null,
                List.of(new TestId(".", "surefire", "ru.demo.ShiftLeft#run")));

        SuiteRun result = runner.runSuite(
                SuiteRun.Phase.PREFLIGHT_SHIFT_LEFT,
                projectDir,
                suite,
                List.of(),
                new RepoEntry(tempDir, null, fakeMvn.toString()),
                null,
                tempDir.resolve("maven-fail.log"));

        assertEquals(SuiteRun.Status.BUILD_ERROR, result.status());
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

    private static Path createFakeFailingMaven(Path dir) throws Exception {
        if (ProcessExecutor.isWindows()) {
            Path script = dir.resolve("fake-mvn-fail.cmd");
            Files.writeString(script, """
                    @echo off
                    echo [ERROR] Could not resolve dependencies
                    exit /b 1
                    """);
            return script;
        }
        Path script = dir.resolve("fake-mvn-fail.sh");
        Files.writeString(script, """
                #!/bin/sh
                echo '[ERROR] Could not resolve dependencies'
                exit 1
                """);
        script.toFile().setExecutable(true);
        return script;
    }
}
