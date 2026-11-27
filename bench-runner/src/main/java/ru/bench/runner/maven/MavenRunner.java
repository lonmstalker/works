package ru.bench.runner.maven;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.Nullable;
import ru.bench.contract.ReportSource;
import ru.bench.contract.SuiteSpec;
import ru.bench.contract.TestId;
import ru.bench.runner.config.RepoEntry;
import ru.bench.runner.model.SuiteRun;
import ru.bench.runner.model.TestRow;
import ru.bench.runner.sandbox.ProcessExecutor;
import ru.bench.runner.spi.TestReportParser;

/**
 * Запускает Maven для конкретной фазы (Preflight / Eval Shift-Left / Eval Unit) и собирает SuiteRun.
 */
public final class MavenRunner {

    private static final Duration DEFAULT_MAVEN_TIMEOUT = Duration.ofMinutes(15);

    private final ProcessExecutor executor;
    private final Map<String, TestReportParser> parsers;

    public MavenRunner(ProcessExecutor executor, Map<String, TestReportParser> parsers) {
        this.executor = executor;
        this.parsers = Map.copyOf(parsers);
    }

    public SuiteRun runSuite(
            SuiteRun.Phase phase,
            Path projectDir,
            SuiteSpec suite,
            List<TestId> extraRequiredTests,
            RepoEntry repoEntry,
            @Nullable Path mavenRepoLocal,
            Path mavenLogFile) throws IOException, InterruptedException {
        Set<TestId> allExpected = new LinkedHashSet<>(suite.expected());
        allExpected.addAll(extraRequiredTests);

        cleanPreviousReportFiles(projectDir, suite.reports());

        List<String> cmd = buildCommand(projectDir, suite, repoEntry, mavenRepoLocal);
        Map<String, String> env = new HashMap<>();
        if (repoEntry.javaHome() != null) {
            env.put("JAVA_HOME", repoEntry.javaHome().toString());
        }

        long startNanos = System.nanoTime();
        ProcessExecutor.Result res = executor.run(cmd, projectDir, env, DEFAULT_MAVEN_TIMEOUT);
        long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

        String combinedLog = res.stdout() + (res.stderr().isBlank() ? "" : "\n--- STDERR ---\n" + res.stderr());
        Files.createDirectories(mavenLogFile.getParent());
        Files.writeString(mavenLogFile, combinedLog, StandardCharsets.UTF_8);

        if (res.timedOut()) {
            return new SuiteRun(
                    phase,
                    SuiteRun.Status.TIMEOUT,
                    null,
                    durationMs,
                    allExpected.stream().map(id -> notRunRow(id, "Превышен таймаут сборки Maven")).toList(),
                    mavenLogFile,
                    "Превышен таймаут запуска Maven");
        }

        List<TestRow> observed = new ArrayList<>();
        Set<Path> parsedFiles = new HashSet<>();
        try {
            for (ReportSource source : suite.reports()) {
                TestReportParser parser = requireParser(source.parser());
                for (Path file : findMatchingFiles(projectDir, source.glob())) {
                    Path canonical = file.toAbsolutePath().normalize();
                    ReportSource effectiveSource = resolveModuleForFile(projectDir, canonical, source);
                    if (effectiveSource == null || !parsedFiles.add(canonical)) {
                        continue;
                    }
                    observed.addAll(parser.read(effectiveSource, canonical));
                }
            }
        } catch (IOException parseError) {
            return new SuiteRun(
                    phase,
                    SuiteRun.Status.REPORT_ERROR,
                    res.exitCode(),
                    durationMs,
                    observed,
                    mavenLogFile,
                    parseError.getMessage());
        }

        boolean testCompileError = isTestCompileFailure(combinedLog);
        boolean mainCompileError = !testCompileError && combinedLog.contains("COMPILATION ERROR");

        List<TestRow> finalRows = appendMissingExpected(observed, allExpected, testCompileError, mainCompileError);
        SuiteRun.Status status = classifySuiteStatus(
                res.exitCode(), testCompileError, mainCompileError, observed.isEmpty(), finalRows);
        return new SuiteRun(
                phase, status, res.exitCode(), durationMs, finalRows, mavenLogFile, extractShortDetail(status, combinedLog));
    }

    /**
     * Выводит имя Maven-модуля из пути отчёта (например, orders/target/surefire-reports/TEST-X.xml -> "orders")
     * и отбрасывает чужие модули при явно заданном source.module(), чтобы XML соседа не подменил целевой модуль.
     */
    private static @Nullable ReportSource resolveModuleForFile(Path projectDir, Path reportFile, ReportSource source) {
        String rel = projectDir.toAbsolutePath().normalize().relativize(reportFile).toString().replace('\\', '/');
        int targetIdx = rel.indexOf("/target/");
        String actualModule = targetIdx > 0 ? rel.substring(0, targetIdx) : ".";
        if (".".equals(source.module())) {
            return targetIdx > 0
                    ? new ReportSource(actualModule, source.execution(), source.parser(), source.glob())
                    : source;
        }
        String normalizedSourceModule = source.module().replace('\\', '/');
        if (targetIdx > 0) {
            return normalizedSourceModule.equals(actualModule) ? source : null;
        }
        return rel.startsWith(normalizedSourceModule + "/") ? source : null;
    }

    private static boolean isTestCompileFailure(String log) {
        return log.contains("COMPILATION ERROR")
                && (log.contains(":testCompile") || log.contains("Failed to execute goal") && log.contains("testCompile"));
    }

    private TestReportParser requireParser(String id) {
        TestReportParser parser = parsers.get(id);
        if (parser == null) {
            throw new IllegalArgumentException("Неизвестный TestReportParser '" + id + "'. Доступны: " + parsers.keySet());
        }
        return parser;
    }

    private List<String> buildCommand(
            Path projectDir, SuiteSpec suite, RepoEntry repoEntry, @Nullable Path mavenRepoLocal) {
        List<String> cmd = new ArrayList<>();
        cmd.add(resolveMavenExecutable(projectDir, repoEntry));
        cmd.add("-B");
        cmd.add("-Dsurefire.rerunFailingTestsCount=0");
        cmd.add("-Dfailsafe.rerunFailingTestsCount=0");
        if (mavenRepoLocal != null) {
            cmd.add("-Dmaven.repo.local=" + mavenRepoLocal);
        }
        cmd.addAll(suite.mavenArgs());
        return cmd;
    }

    private static String resolveMavenExecutable(Path projectDir, RepoEntry repoEntry) {
        if (repoEntry.mavenExecutable() != null) {
            return repoEntry.mavenExecutable();
        }
        boolean win = ProcessExecutor.isWindows();
        Path wrapper = projectDir.resolve(win ? "mvnw.cmd" : "mvnw");
        return Files.isRegularFile(wrapper) ? wrapper.toAbsolutePath().toString() : (win ? "mvn.cmd" : "mvn");
    }

    private static SuiteRun.Status classifySuiteStatus(
            int exitCode,
            boolean testCompileError,
            boolean mainCompileError,
            boolean noObservedReports,
            List<TestRow> rows) {
        if (testCompileError) {
            return SuiteRun.Status.TEST_COMPILE_ERROR;
        }
        if (mainCompileError) {
            return SuiteRun.Status.BUILD_ERROR;
        }
        if (noObservedReports) {
            return exitCode == 0 ? SuiteRun.Status.NO_TESTS : SuiteRun.Status.BUILD_ERROR;
        }
        boolean anyFailed = rows.stream().anyMatch(r ->
                r.status() == TestRow.Status.FAILED
                        || r.status() == TestRow.Status.ERROR
                        || r.status() == TestRow.Status.CONTAINER_ERROR);
        if (anyFailed) {
            return SuiteRun.Status.TESTS_FAILED;
        }
        boolean allPassed = rows.stream().allMatch(r -> r.status() == TestRow.Status.PASSED);
        if (!allPassed) {
            return SuiteRun.Status.INCOMPLETE;
        }
        return exitCode == 0 ? SuiteRun.Status.PASSED : SuiteRun.Status.BUILD_ERROR;
    }

    private static List<TestRow> appendMissingExpected(
            List<TestRow> observed, Set<TestId> expected, boolean testCompileError, boolean mainCompileError) {
        if (expected.isEmpty()) {
            return observed;
        }
        Set<TestId> seen = new HashSet<>();
        for (TestRow row : observed) {
            seen.add(row.id());
        }
        List<TestRow> merged = new ArrayList<>(observed);
        String reason = testCompileError
                ? "Тест не запускался: ошибка компиляции тестов (testCompile)"
                : mainCompileError
                        ? "Тест не запускался: ошибка компиляции проекта"
                        : "Ожидаемый тест отсутствует в отчётах Maven";
        for (TestId exp : expected) {
            if (!seen.contains(exp)) {
                merged.add(notRunRow(exp, reason));
            }
        }
        return merged;
    }

    private static TestRow notRunRow(TestId id, String reason) {
        return new TestRow(
                id,
                id.scenario(),
                TestRow.Status.NOT_RUN,
                0.0,
                List.of(new TestRow.Attempt(TestRow.Status.NOT_RUN, null, reason, null)));
    }

    private static void cleanPreviousReportFiles(Path projectDir, List<ReportSource> sources) throws IOException {
        for (ReportSource source : sources) {
            for (Path existing : findMatchingFiles(projectDir, source.glob())) {
                Files.deleteIfExists(existing);
            }
        }
    }

    private static List<Path> findMatchingFiles(Path projectDir, String glob) throws IOException {
        Path normalizedRoot = projectDir.toAbsolutePath().normalize();
        String normGlob = glob.replace('\\', '/');
        FileSystem fs = FileSystems.getDefault();
        PathMatcher primary = fs.getPathMatcher("glob:" + normGlob);
        // В Java NIO glob '**/...' требует хотя бы один каталог; добавляем второй матчер для корня (0 уровней).
        @Nullable PathMatcher rootFallback = normGlob.startsWith("**/")
                ? fs.getPathMatcher("glob:" + normGlob.substring(3))
                : null;
        List<Path> found = new ArrayList<>();
        Files.walkFileTree(normalizedRoot, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                if (!dir.equals(normalizedRoot) && ".git".equals(dir.getFileName().toString())) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                Path rel = normalizedRoot.relativize(file);
                if (primary.matches(rel) || (rootFallback != null && rootFallback.matches(rel))) {
                    found.add(file);
                }
                return FileVisitResult.CONTINUE;
            }
        });
        found.sort(Comparator.naturalOrder());
        return found;
    }

    private static @Nullable String extractShortDetail(SuiteRun.Status status, String log) {
        if (status == SuiteRun.Status.PASSED) {
            return null;
        }
        for (String line : log.split("\\R")) {
            if (line.startsWith("[ERROR]") && (line.contains("cannot find symbol")
                    || line.contains("COMPILATION ERROR")
                    || line.contains("Failed to execute goal"))) {
                return line.replace("[ERROR]", "").trim();
            }
        }
        return status.name();
    }
}
