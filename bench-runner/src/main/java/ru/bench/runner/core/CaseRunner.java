package ru.bench.runner.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.Nullable;
import ru.bench.contract.CaseLoader;
import ru.bench.contract.CaseSpec;
import ru.bench.contract.LoadedCase;
import ru.bench.contract.SuiteSpec;
import ru.bench.runner.config.RepoEntry;
import ru.bench.runner.config.RunnerConfig;
import ru.bench.runner.git.GitSnapshotBuilder;
import ru.bench.runner.maven.MavenRunner;
import ru.bench.runner.model.AgentRun;
import ru.bench.runner.model.AgentTask;
import ru.bench.runner.model.CaseRun;
import ru.bench.runner.model.SandboxPolicy;
import ru.bench.runner.model.SuiteRun;
import ru.bench.runner.sandbox.FileOps;
import ru.bench.runner.sandbox.SandboxManager;
import ru.bench.runner.spi.AgentProvider;
import ru.bench.runner.spi.ReportWriter;
import ru.bench.runner.spi.TestSuitePreparer;
import ru.bench.runner.spi.TraceSink;

/**
 * Универсальный оркестратор прогона и валидации кейсов.
 * Работает одинаково для любых наборов тестов (unit, shift-left, integration),
 * переносит все изменения агента (включая pom.xml и миграции) и накатывает доверенные тесты поверх.
 */
public final class CaseRunner {

    @FunctionalInterface
    public interface TraceSinkFactory {
        TraceSink open(Path traceFile) throws IOException;
    }

    private static final DateTimeFormatter RUN_ID_FMT =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS").withZone(ZoneOffset.UTC);

    private final RunnerConfig config;
    private final CaseLoader caseLoader;
    private final Map<String, TestSuitePreparer> suitePreparers;
    private final GitSnapshotBuilder gitBuilder;
    private final SandboxManager sandboxManager;
    private final MavenRunner mavenRunner;
    private final BaselineValidator baselineValidator;
    private final TraceSinkFactory traceSinkFactory;
    private final List<ReportWriter> reportWriters;
    private final AtomicInteger runSeq = new AtomicInteger(0);

    public CaseRunner(
            RunnerConfig config,
            CaseLoader caseLoader,
            Map<String, TestSuitePreparer> suitePreparers,
            GitSnapshotBuilder gitBuilder,
            SandboxManager sandboxManager,
            MavenRunner mavenRunner,
            BaselineValidator baselineValidator,
            TraceSinkFactory traceSinkFactory,
            List<ReportWriter> reportWriters) {
        this.config = config;
        this.caseLoader = caseLoader;
        this.suitePreparers = Map.copyOf(suitePreparers);
        this.gitBuilder = gitBuilder;
        this.sandboxManager = sandboxManager;
        this.mavenRunner = mavenRunner;
        this.baselineValidator = baselineValidator;
        this.traceSinkFactory = traceSinkFactory;
        this.reportWriters = List.copyOf(reportWriters);
    }

    /**
     * Последовательно загружает и прогоняет пачку кейсов с агентом: один битый кейс не останавливает остальные.
     */
    public List<CaseRun> runBatchDirs(List<Path> caseDirs, AgentProvider provider, Path batchOutputDir)
            throws IOException {
        Files.createDirectories(batchOutputDir);
        List<CaseRun> results = new ArrayList<>(caseDirs.size());

        for (Path caseDir : caseDirs) {
            CaseRun run = executeCaseSafely(caseDir, provider, batchOutputDir, false);
            results.add(run);
            writeReports(results, batchOutputDir);
        }
        return results;
    }

    /**
     * Валидирует пачку кейсов без запуска агента:
     * проверяет красный Preflight на baseCommit, чистоту скрытия в 1-коммитном git и зелёный эталон на solutionCommit.
     */
    public List<CaseRun> validateBatchDirs(List<Path> caseDirs, Path batchOutputDir) throws IOException {
        Files.createDirectories(batchOutputDir);
        List<CaseRun> results = new ArrayList<>(caseDirs.size());

        for (Path caseDir : caseDirs) {
            CaseRun run = executeCaseSafely(caseDir, null, batchOutputDir, true);
            results.add(run);
            writeReports(results, batchOutputDir);
        }
        return results;
    }

    private void writeReports(List<CaseRun> results, Path batchOutputDir) throws IOException {
        for (ReportWriter writer : reportWriters) {
            writer.write(results, batchOutputDir);
        }
    }

    private CaseRun executeCaseSafely(
            Path caseDir, @Nullable AgentProvider provider, Path batchOutputDir, boolean validateOnly) {
        long startNanos = System.nanoTime();
        String folderLabel = caseDir.getFileName() == null ? "case" : caseDir.getFileName().toString();
        String safeLabel = folderLabel.replaceAll("[^A-Za-z0-9._-]", "_");
        String prefix = validateOnly ? "val-" : "run-";
        String runId = prefix + RUN_ID_FMT.format(Instant.now()) + "-" + runSeq.incrementAndGet() + "-" + safeLabel;
        Path artifactsDir = FileOps.resolveSafe(batchOutputDir.resolve("cases"), runId);
        String providerLabel = validateOnly ? "validate" : (provider == null ? "unknown" : provider.id());

        try {
            LoadedCase loaded = caseLoader.load(caseDir);
            return runOrValidateSingle(loaded, provider, providerLabel, runId, batchOutputDir, artifactsDir, startNanos, validateOnly);
        } catch (Exception ex) {
            long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            return new CaseRun(
                    folderLabel,
                    "unknown",
                    null,
                    runId,
                    providerLabel,
                    "",
                    null,
                    CaseRun.Status.EVAL_ERROR,
                    durationMs,
                    "Ошибка загрузки кейса: " + ex.getMessage(),
                    null,
                    List.of(),
                    artifactsDir);
        }
    }

    private CaseRun runOrValidateSingle(
            LoadedCase loadedCase,
            @Nullable AgentProvider provider,
            String providerLabel,
            String runId,
            Path batchOutputDir,
            Path artifactsDir,
            long startNanos,
            boolean validateOnly) {
        CaseSpec spec = loadedCase.spec();
        String jiraKey = spec.requireJiraKey();
        String repoLabel = spec.effectiveRepoLabel();
        RepoEntry repoEntry = resolveRepoEntry(spec);

        Path evalRunRoot = config.evalRoot().resolve(runId);
        Path agentRunRoot = config.agentRoot().resolve(runId);
        Path mirrorsCacheRoot = config.runnerPrivateRoot().resolve("mirrors");
        Path rawBaseTree = evalRunRoot.resolve("raw-base");
        Path publicBaseTree = evalRunRoot.resolve("public-base");
        Path solutionTree = evalRunRoot.resolve("solution-base");
        Path agentRepo = agentRunRoot.resolve("repo");
        Path agentHome = agentRunRoot.resolve("home");
        Path agentTemp = agentRunRoot.resolve("tmp");

        List<SuiteRun> suiteRuns = new ArrayList<>();
        @Nullable AgentRun agentRun = null;
        String resolvedBaseCommit = spec.baseCommit() == null ? "" : spec.baseCommit();
        @Nullable String resolvedSolutionCommit = spec.solutionCommit();

        try {
            Files.createDirectories(artifactsDir);

            if (validateOnly && spec.solutionCommit() == null) {
                throw new IllegalArgumentException(
                        "Для команды validate кейс обязан указывать solutionCommit в case.json");
            }

            // Шаг 1. Подготавливаем git-зеркало (локальное или авто-кэш по repoUrl + branch) и проверяем коммиты.
            GitSnapshotBuilder.ResolvedRepo repo = gitBuilder.ensureRepoAndCommits(spec, repoEntry, mirrorsCacheRoot);
            resolvedBaseCommit = repo.baseCommit();
            resolvedSolutionCommit = repo.solutionCommit();

            GitSnapshotBuilder.CommitDiff testDiff = resolvedSolutionCommit != null
                    ? GitSnapshotBuilder.filterTestPaths(
                            gitBuilder.diffPaths(repo.mirrorDir(), resolvedBaseCommit, resolvedSolutionCommit))
                    : new GitSnapshotBuilder.CommitDiff(List.of(), List.of());

            // Шаг 2. Экспортируем чистое дерево baseCommit через git archive.
            gitBuilder.exportCommitTree(repo.mirrorDir(), resolvedBaseCommit, rawBaseTree);

            // Шаг 3. Preflight на baseCommit для всех сьютов с checkRedBeforeAgent=true.
            Map<String, List<String>> requiredAfterAgentBySuite = new HashMap<>();
            for (SuiteSpec suite : spec.suites()) {
                if (!suite.shouldCheckRedBeforeAgent()) {
                    continue;
                }
                TestSuitePreparer preparer = requirePreparer(suite.preparer());
                Path assetsDir = loadedCase.suiteAssets(suite);
                Path preflightTree = evalRunRoot.resolve("preflight-" + suite.name());
                FileOps.copyTree(rawBaseTree, preflightTree, Set.of(".git"));

                if (suite.source() == SuiteSpec.Source.SOLUTION && resolvedSolutionCommit != null) {
                    applySolutionSuiteTests(repo.mirrorDir(), resolvedSolutionCommit, preflightTree, suite, testDiff);
                }
                preparer.prepareForRun(preflightTree, suite, assetsDir);

                SuiteRun preflight = mavenRunner.runSuite(
                        SuiteRun.Stage.PREFLIGHT,
                        preflightTree,
                        suite,
                        List.of(),
                        repoEntry,
                        config,
                        artifactsDir.resolve("maven-preflight-" + suite.name() + ".log"));
                suiteRuns.add(preflight);

                BaselineValidator.ValidationResult validation = baselineValidator.validate(suite, preflight);
                if (validation.decision() != BaselineValidator.Decision.PROCEED_TO_AGENT) {
                    CaseRun.Status skipOrErr = validation.decision() == BaselineValidator.Decision.SKIP_NOT_RED
                            ? CaseRun.Status.SKIPPED_BASELINE_NOT_RED
                            : CaseRun.Status.PREFLIGHT_ERROR;
                    String cleanupNote = cleanupRootsWithWarning(agentRunRoot, evalRunRoot);
                    long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
                    return new CaseRun(
                            jiraKey, repoLabel, spec.branch(), runId, providerLabel,
                            resolvedBaseCommit, resolvedSolutionCommit, skipOrErr, elapsed,
                            appendNote(validation.reason(), cleanupNote), null, suiteRuns, artifactsDir);
                }
                requiredAfterAgentBySuite.put(suite.name(), validation.requiredAfterAgentTests());
            }

            // Шаг 4. Собираем чистый 1-коммитный git агента (без цепочки решения и без тестов из baseCommit).
            Map<String, List<String>> baseHidePathsBySuite = new HashMap<>();
            List<GitSnapshotBuilder.HideHook> hideHooks = new ArrayList<>();
            Set<String> allMustBeAbsent = new LinkedHashSet<>();

            for (SuiteSpec suite : spec.suites()) {
                if (suite.source() != SuiteSpec.Source.BASE) {
                    continue;
                }
                TestSuitePreparer preparer = requirePreparer(suite.preparer());
                Path assetsDir = loadedCase.suiteAssets(suite);
                List<String> hidePaths = resolveBasePaths(suite, rawBaseTree, testDiff);
                baseHidePathsBySuite.put(suite.name(), hidePaths);
                allMustBeAbsent.addAll(hidePaths);
                hideHooks.add(dir -> preparer.hideFromAgent(dir, suite, assetsDir, hidePaths));
            }

            gitBuilder.buildCleanAgentRepo(rawBaseTree, agentRepo, hideHooks, allMustBeAbsent);

            // Режим validate: вместо агента прогоняем ВСЕ сьюты на эталонном solutionCommit.
            if (validateOnly && resolvedSolutionCommit != null) {
                gitBuilder.exportCommitTree(repo.mirrorDir(), resolvedSolutionCommit, solutionTree);
                List<SuiteRun> solutionSuites = new ArrayList<>();
                for (SuiteSpec suite : spec.suites()) {
                    TestSuitePreparer preparer = requirePreparer(suite.preparer());
                    Path assetsDir = loadedCase.suiteAssets(suite);
                    Path valTree = evalRunRoot.resolve("validate-" + suite.name());
                    FileOps.copyTree(solutionTree, valTree, Set.of(".git"));
                    preparer.prepareForRun(valTree, suite, assetsDir);

                    SuiteRun valRun = mavenRunner.runSuite(
                            SuiteRun.Stage.VALIDATE_SOLUTION,
                            valTree,
                            suite,
                            requiredAfterAgentBySuite.getOrDefault(suite.name(), List.of()),
                            repoEntry,
                            config,
                            artifactsDir.resolve("maven-validate-" + suite.name() + ".log"));
                    suiteRuns.add(valRun);
                    solutionSuites.add(valRun);
                }
                CaseRun.Status verdict = computeValidateVerdict(solutionSuites);
                String cleanupNote = cleanupRootsWithWarning(agentRunRoot, evalRunRoot);
                String note = appendNote(buildValidateNote(solutionSuites), cleanupNote);
                long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
                return new CaseRun(
                        jiraKey, repoLabel, spec.branch(), runId, providerLabel,
                        resolvedBaseCommit, resolvedSolutionCommit, verdict, elapsed, note, null, suiteRuns, artifactsDir);
            }

            if (provider == null) {
                throw new IllegalStateException("Для режима run требуется AgentProvider");
            }

            FileOps.copyTree(agentRepo, publicBaseTree, Set.of(".git"));

            // Шаг 5. Запуск агента в песочнице.
            AgentTask agentTask = new AgentTask(jiraKey, spec.effectivePrompt(), agentRepo, agentHome, agentTemp);
            SandboxPolicy policy = new SandboxPolicy(
                    List.of(
                            config.runnerPrivateRoot(),
                            config.evalRoot(),
                            loadedCase.caseDir(),
                            repo.mirrorDir(),
                            batchOutputDir),
                    config.deniedShellPatterns());

            try (TraceSink traceSink = traceSinkFactory.open(artifactsDir.resolve("trace.ndjson"))) {
                agentRun = sandboxManager.runAgent(
                        provider,
                        agentTask,
                        policy,
                        config.providerConfig(provider.id()),
                        config.agentMavenRepoLocal(),
                        Duration.ofMinutes(spec.effectiveTimeoutMinutes()),
                        traceSink);
            }

            capturePatchBestEffort(publicBaseTree, agentRepo, artifactsDir.resolve("agent.patch"));

            // Шаг 6. Независимая оценка каждого сьюта поверх ВСЕХ изменений агента + доверенных тестов.
            List<SuiteRun> evalSuites = new ArrayList<>();
            for (SuiteSpec suite : spec.suites()) {
                TestSuitePreparer preparer = requirePreparer(suite.preparer());
                Path assetsDir = loadedCase.suiteAssets(suite);
                Path evalSuiteTree = evalRunRoot.resolve("eval-" + suite.name());

                FileOps.copyTree(rawBaseTree, evalSuiteTree, Set.of(".git"));
                FileOps.syncAllCandidateChanges(publicBaseTree, agentRepo, evalSuiteTree);

                switch (suite.source()) {
                    case BASE -> {
                        List<String> trustedPaths = baseHidePathsBySuite.getOrDefault(suite.name(), List.of());
                        FileOps.restoreTrustedPaths(rawBaseTree, evalSuiteTree, trustedPaths);
                        preparer.prepareForRun(evalSuiteTree, suite, assetsDir);
                    }
                    case SOLUTION -> {
                        if (resolvedSolutionCommit == null) {
                            throw new IllegalStateException("solutionCommit отсутствует для сьюта " + suite.name());
                        }
                        applySolutionSuiteTests(repo.mirrorDir(), resolvedSolutionCommit, evalSuiteTree, suite, testDiff);
                        preparer.prepareForRun(evalSuiteTree, suite, assetsDir);
                    }
                    case OVERLAY -> preparer.prepareForRun(evalSuiteTree, suite, assetsDir);
                }

                SuiteRun evalRun = mavenRunner.runSuite(
                        SuiteRun.Stage.EVAL,
                        evalSuiteTree,
                        suite,
                        requiredAfterAgentBySuite.getOrDefault(suite.name(), List.of()),
                        repoEntry,
                        config,
                        artifactsDir.resolve("maven-eval-" + suite.name() + ".log"));
                suiteRuns.add(evalRun);
                evalSuites.add(evalRun);
            }

            CaseRun.Status verdict = computeFinalVerdict(agentRun, evalSuites);
            String cleanupNote = cleanupRootsWithWarning(agentRunRoot, evalRunRoot);
            String note = appendNote(buildSummaryNote(agentRun, evalSuites), cleanupNote);
            long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

            return new CaseRun(
                    jiraKey, repoLabel, spec.branch(), runId, providerLabel,
                    resolvedBaseCommit, resolvedSolutionCommit, verdict, elapsed, note, agentRun, suiteRuns, artifactsDir);
        } catch (Exception ex) {
            if (ex instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            String cleanupNote = cleanupRootsWithWarning(agentRunRoot, evalRunRoot);
            String note = appendNote("Ошибка выполнения кейса: " + ex.getMessage(), cleanupNote);
            long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            return new CaseRun(
                    jiraKey, repoLabel, spec.branch(), runId, providerLabel,
                    resolvedBaseCommit, resolvedSolutionCommit, CaseRun.Status.EVAL_ERROR, elapsed,
                    note, agentRun, suiteRuns, artifactsDir);
        } finally {
            cleanupQuietly(agentRunRoot);
            cleanupQuietly(evalRunRoot);
        }
    }

    private RepoEntry resolveRepoEntry(CaseSpec spec) {
        RepoEntry found = config.findRepo(spec.repoId());
        if (found != null) {
            return found;
        }
        if (spec.repoUrl() != null) {
            return RepoEntry.empty();
        }
        throw new IllegalArgumentException(
                "Репозиторий '" + spec.repoId() + "' не зарегистрирован в runner-config.json и в кейсе не задан repoUrl");
    }

    private List<String> resolveBasePaths(
            SuiteSpec suite, Path rawBaseTree, GitSnapshotBuilder.CommitDiff testDiff) {
        if (!suite.testPaths().isEmpty()) {
            return suite.testPaths();
        }
        List<String> inferred = new ArrayList<>();
        for (String rel : testDiff.allPaths()) {
            if (Files.exists(FileOps.resolveSafe(rawBaseTree, rel))) {
                inferred.add(rel);
            }
        }
        return inferred;
    }

    private void applySolutionSuiteTests(
            Path mirrorDir,
            String solutionCommit,
            Path targetDir,
            SuiteSpec suite,
            GitSnapshotBuilder.CommitDiff testDiff) throws IOException, InterruptedException {
        if (!suite.testPaths().isEmpty()) {
            gitBuilder.applyPathsFromCommit(mirrorDir, solutionCommit, targetDir, suite.testPaths(), List.of());
            return;
        }
        if (testDiff.allPaths().isEmpty()) {
            throw new IllegalStateException("В сьюте '" + suite.name()
                    + "' (source=SOLUTION) не указаны testPaths, а в diff baseCommit..solutionCommit "
                    + "не найдено изменений в src/test/**");
        }
        gitBuilder.applyPathsFromCommit(
                mirrorDir, solutionCommit, targetDir, testDiff.addedOrModified(), testDiff.deleted());
    }

    private TestSuitePreparer requirePreparer(String id) {
        TestSuitePreparer preparer = suitePreparers.get(id);
        if (preparer == null) {
            throw new IllegalArgumentException(
                    "Неизвестный TestSuitePreparer '" + id + "'. Доступны: " + suitePreparers.keySet());
        }
        return preparer;
    }

    private void capturePatchBestEffort(Path publicBaseTree, Path agentRepo, Path patchFile) {
        try {
            String patch = gitBuilder.captureCandidatePatch(publicBaseTree, agentRepo);
            Files.writeString(patchFile, patch, StandardCharsets.UTF_8);
        } catch (Exception ex) {
            try {
                Files.writeString(patchFile, "# Не удалось снять diff: " + ex.getMessage(), StandardCharsets.UTF_8);
            } catch (IOException ignored) {
                // Игнорируем вторичную ошибку записи диагностического файла.
            }
        }
    }

    private static CaseRun.Status computeValidateVerdict(List<SuiteRun> solutionSuites) {
        if (solutionSuites.stream().anyMatch(CaseRunner::isInfraFailure)) {
            return CaseRun.Status.EVAL_ERROR;
        }
        boolean allPassed = !solutionSuites.isEmpty()
                && solutionSuites.stream().allMatch(s -> s.status() == SuiteRun.Status.PASSED);
        return allPassed ? CaseRun.Status.PASSED : CaseRun.Status.FAILED;
    }

    private static CaseRun.Status computeFinalVerdict(AgentRun agentRun, List<SuiteRun> evalSuites) {
        if (evalSuites.stream().anyMatch(CaseRunner::isInfraFailure)) {
            return CaseRun.Status.EVAL_ERROR;
        }
        boolean allPassed = !evalSuites.isEmpty()
                && evalSuites.stream().allMatch(s -> s.status() == SuiteRun.Status.PASSED);
        if (allPassed) {
            return CaseRun.Status.PASSED;
        }
        if (agentRun.timedOut() || (agentRun.exitCode() != null && agentRun.exitCode() != 0)) {
            return CaseRun.Status.AGENT_ERROR;
        }
        return CaseRun.Status.FAILED;
    }

    private static boolean isInfraFailure(SuiteRun run) {
        return run.status() == SuiteRun.Status.REPORT_ERROR || run.status() == SuiteRun.Status.TIMEOUT;
    }

    private static String buildValidateNote(List<SuiteRun> solutionSuites) {
        List<String> parts = new ArrayList<>();
        for (SuiteRun s : solutionSuites) {
            parts.add(s.suiteName() + " (solution): " + s.status());
        }
        return String.join("; ", parts);
    }

    private static String buildSummaryNote(AgentRun agent, List<SuiteRun> evalSuites) {
        List<String> parts = new ArrayList<>();
        if (agent.timedOut()) {
            parts.add("Агент остановлен по таймауту (проверили частичный результат)");
        } else if (agent.exitCode() != null && agent.exitCode() != 0) {
            parts.add("CLI агента завершился с кодом " + agent.exitCode());
        }
        if (agent.errorMessage() != null && !agent.errorMessage().isBlank()) {
            parts.add("ошибка чтения потока агента: " + agent.errorMessage());
        }
        for (SuiteRun s : evalSuites) {
            parts.add(s.suiteName() + ": " + s.status());
        }
        return String.join("; ", parts);
    }

    private static @Nullable String cleanupRootsWithWarning(Path agentRunRoot, Path evalRunRoot) {
        List<String> failed = new ArrayList<>();
        for (Path dir : List.of(agentRunRoot, evalRunRoot)) {
            try {
                FileOps.deleteRecursively(dir);
            } catch (IOException ex) {
                failed.add(dir.getFileName() + " (" + ex.getMessage() + ")");
            }
        }
        return failed.isEmpty() ? null : "Не удалось удалить временные папки: " + String.join(", ", failed);
    }

    private static String appendNote(String primary, @Nullable String extra) {
        if (extra == null || extra.isBlank()) {
            return primary;
        }
        return primary.isBlank() ? extra : primary + "; " + extra;
    }

    private static void cleanupQuietly(Path dir) {
        try {
            FileOps.deleteRecursively(dir);
        } catch (IOException ignored) {
            // Основная попытка уже отражена в cleanupRootsWithWarning.
        }
    }
}
