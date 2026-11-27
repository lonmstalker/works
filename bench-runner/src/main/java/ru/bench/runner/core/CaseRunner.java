package ru.bench.runner.core;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.Nullable;
import ru.bench.contract.CaseLoader;
import ru.bench.contract.CaseSpec;
import ru.bench.contract.LoadedCase;
import ru.bench.contract.TestId;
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
import ru.bench.runner.spi.ShiftLeftTestAdapter;
import ru.bench.runner.spi.TraceSink;

/**
 * Основной оркестратор прогона кейсов: последовательно загружает и запускает пачку задач
 * (в разных рабочих папках и репозиториях), изолируя сбой одного кейса от остальных.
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
    private final Map<String, ShiftLeftTestAdapter> shiftLeftAdapters;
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
            Map<String, ShiftLeftTestAdapter> shiftLeftAdapters,
            GitSnapshotBuilder gitBuilder,
            SandboxManager sandboxManager,
            MavenRunner mavenRunner,
            BaselineValidator baselineValidator,
            TraceSinkFactory traceSinkFactory,
            List<ReportWriter> reportWriters) {
        this.config = config;
        this.caseLoader = caseLoader;
        this.shiftLeftAdapters = Map.copyOf(shiftLeftAdapters);
        this.gitBuilder = gitBuilder;
        this.sandboxManager = sandboxManager;
        this.mavenRunner = mavenRunner;
        this.baselineValidator = baselineValidator;
        this.traceSinkFactory = traceSinkFactory;
        this.reportWriters = List.copyOf(reportWriters);
    }

    /**
     * Загружает и запускает кейсы по каталогам по одному: один битый case.json не роняет всю пачку.
     */
    public List<CaseRun> runBatchDirs(List<Path> caseDirs, AgentProvider provider, Path batchOutputDir)
            throws IOException {
        Files.createDirectories(batchOutputDir);
        List<CaseRun> results = new ArrayList<>(caseDirs.size());

        for (Path caseDir : caseDirs) {
            CaseRun run = loadAndRunSafely(caseDir, provider, batchOutputDir);
            results.add(run);
            for (ReportWriter writer : reportWriters) {
                writer.write(results, batchOutputDir);
            }
        }
        return results;
    }

    private CaseRun loadAndRunSafely(Path caseDir, AgentProvider provider, Path batchOutputDir) {
        long startNanos = System.nanoTime();
        String folderLabel = caseDir.getFileName() == null ? "case" : caseDir.getFileName().toString();
        String safeLabel = folderLabel.replaceAll("[^A-Za-z0-9._-]", "_");
        String runId = "run-" + RUN_ID_FMT.format(Instant.now()) + "-" + runSeq.incrementAndGet() + "-" + safeLabel;
        Path artifactsDir = FileOps.resolveSafe(batchOutputDir.resolve("cases"), runId);

        try {
            LoadedCase loaded = caseLoader.load(caseDir);
            return runSingle(loaded, provider, runId, batchOutputDir, artifactsDir, startNanos);
        } catch (Exception ex) {
            long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            return new CaseRun(
                    folderLabel,
                    "unknown",
                    runId,
                    provider.id(),
                    "",
                    CaseRun.Status.EVAL_ERROR,
                    durationMs,
                    "Ошибка загрузки/запуска кейса: " + ex.getMessage(),
                    null,
                    List.of(),
                    artifactsDir);
        }
    }

    private CaseRun runSingle(
            LoadedCase loadedCase,
            AgentProvider provider,
            String runId,
            Path batchOutputDir,
            Path artifactsDir,
            long startNanos) throws IOException, InterruptedException {
        CaseSpec spec = loadedCase.spec();
        String jiraKey = spec.requireJiraKey();
        RepoEntry repoEntry = config.requireRepo(spec.repoId());
        @Nullable ShiftLeftTestAdapter shiftLeftAdapter = spec.shiftLeft() == null
                ? null
                : requireShiftLeftAdapter(spec.shiftLeftAdapter());
        @Nullable Path shiftLeftAssets = loadedCase.shiftLeftAssets();
        @Nullable JsonNode shiftLeftCfg = spec.shiftLeft() == null ? null : spec.shiftLeft().adapterConfig();

        Files.createDirectories(artifactsDir);

        Path evalRunRoot = config.evalRoot().resolve(runId);
        Path agentRunRoot = config.agentRoot().resolve(runId);
        Path rawBaseTree = evalRunRoot.resolve("raw-base");
        Path publicBaseTree = evalRunRoot.resolve("public-base");
        Path preflightTree = evalRunRoot.resolve("preflight");
        Path evalShiftLeftTree = evalRunRoot.resolve("eval-shift-left");
        Path evalUnitTree = evalRunRoot.resolve("eval-unit");
        Path agentRepo = agentRunRoot.resolve("repo");
        Path agentHome = agentRunRoot.resolve("home");
        Path agentTemp = agentRunRoot.resolve("tmp");

        List<SuiteRun> suites = new ArrayList<>();
        @Nullable AgentRun agentRun = null;

        try {
            // Шаг 1. Экспортируем точный baseCommit из закрытого зеркала.
            gitBuilder.exportRawBaseCommit(repoEntry.mirrorPath(), spec.baseCommit(), rawBaseTree);

            // Шаг 2. Preflight ДО агента: включаем shift-left и проверяем, что без логики они реально красные.
            List<TestId> requiredAfterAgentShiftLeft = List.of();
            if (spec.shiftLeft() != null && shiftLeftAdapter != null) {
                FileOps.copyTree(rawBaseTree, preflightTree, Set.of(".git"));
                shiftLeftAdapter.enable(preflightTree, shiftLeftAssets, shiftLeftCfg);

                SuiteRun preflight = mavenRunner.runSuite(
                        SuiteRun.Phase.PREFLIGHT_SHIFT_LEFT,
                        preflightTree,
                        spec.shiftLeft(),
                        List.of(),
                        repoEntry,
                        config.mavenRepoLocal(),
                        artifactsDir.resolve("maven-preflight.log"));
                suites.add(preflight);

                BaselineValidator.ValidationResult validation = baselineValidator.validate(spec, preflight);
                if (validation.decision() != BaselineValidator.Decision.PROCEED_TO_AGENT) {
                    CaseRun.Status skipOrErr = validation.decision() == BaselineValidator.Decision.SKIP_NOT_RED
                            ? CaseRun.Status.SKIPPED_BASELINE_NOT_RED
                            : CaseRun.Status.PREFLIGHT_ERROR;
                    String cleanupNote = cleanupRootsWithWarning(agentRunRoot, evalRunRoot);
                    String reason = appendNote(validation.reason(), cleanupNote);
                    long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
                    return new CaseRun(
                            jiraKey, spec.repoId(), runId, provider.id(), spec.baseCommit(),
                            skipOrErr, elapsed, reason, null, suites, artifactsDir);
                }
                requiredAfterAgentShiftLeft = validation.requiredAfterAgentTests();
            }

            // Шаг 3. Чистый 1-коммитный настоящий git агента (без истории решения и без shift-left тестов).
            String baseHeadSha = gitBuilder.buildCleanAgentRepo(
                    rawBaseTree, agentRepo, shiftLeftAdapter, shiftLeftAssets, shiftLeftCfg);
            FileOps.copyTree(agentRepo, publicBaseTree, Set.of(".git"));

            // Шаг 4. Запуск агента в песочнице с полным списком закрытых путей (cases, зеркало, eval, out).
            AgentTask agentTask = new AgentTask(jiraKey, spec.effectivePrompt(), agentRepo, agentHome, agentTemp);
            SandboxPolicy policy = new SandboxPolicy(
                    List.of(
                            config.runnerPrivateRoot(),
                            config.evalRoot(),
                            loadedCase.caseDir(),
                            repoEntry.mirrorPath(),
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

            capturePatchBestEffort(agentRepo, baseHeadSha, artifactsDir.resolve("agent.patch"));

            // Шаг 5. Два независимых Maven-прогона ПОСЛЕ агента (shift-left и unit изолированы друг от друга).
            SuiteRun shiftLeftAfter = null;
            if (spec.shiftLeft() != null && shiftLeftAdapter != null) {
                FileOps.copyTree(rawBaseTree, evalShiftLeftTree, Set.of(".git"));
                FileOps.syncAllowedSolutionChanges(publicBaseTree, agentRepo, evalShiftLeftTree, spec.solutionPaths());
                shiftLeftAdapter.enable(evalShiftLeftTree, shiftLeftAssets, shiftLeftCfg);

                shiftLeftAfter = mavenRunner.runSuite(
                        SuiteRun.Phase.EVAL_SHIFT_LEFT,
                        evalShiftLeftTree,
                        spec.shiftLeft(),
                        requiredAfterAgentShiftLeft,
                        repoEntry,
                        config.mavenRepoLocal(),
                        artifactsDir.resolve("maven-eval-shift-left.log"));
                suites.add(shiftLeftAfter);
            }

            SuiteRun unitAfter = null;
            if (spec.unit() != null) {
                // Строим unit-дерево из rawBaseTree (без агентского hidden-overlay), затем переносим только дельту кандидата.
                FileOps.copyTree(rawBaseTree, evalUnitTree, Set.of(".git"));
                FileOps.syncAllowedSolutionChanges(publicBaseTree, agentRepo, evalUnitTree, spec.solutionPaths());
                Path unitAssets = loadedCase.unitAssets();
                if (unitAssets != null) {
                    FileOps.applyOverlay(unitAssets, evalUnitTree);
                }

                unitAfter = mavenRunner.runSuite(
                        SuiteRun.Phase.EVAL_UNIT,
                        evalUnitTree,
                        spec.unit(),
                        List.of(),
                        repoEntry,
                        config.mavenRepoLocal(),
                        artifactsDir.resolve("maven-eval-unit.log"));
                suites.add(unitAfter);
            }

            CaseRun.Status verdict = computeFinalVerdict(agentRun, shiftLeftAfter, unitAfter);
            String cleanupNote = cleanupRootsWithWarning(agentRunRoot, evalRunRoot);
            String note = appendNote(buildSummaryNote(agentRun, shiftLeftAfter, unitAfter), cleanupNote);
            long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

            return new CaseRun(
                    jiraKey, spec.repoId(), runId, provider.id(), spec.baseCommit(),
                    verdict, elapsed, note, agentRun, suites, artifactsDir);
        } catch (Exception ex) {
            if (ex instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            String cleanupNote = cleanupRootsWithWarning(agentRunRoot, evalRunRoot);
            String note = appendNote("Ошибка выполнения кейса: " + ex.getMessage(), cleanupNote);
            long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            return new CaseRun(
                    jiraKey, spec.repoId(), runId, provider.id(), spec.baseCommit(),
                    CaseRun.Status.EVAL_ERROR, elapsed, note, agentRun, suites, artifactsDir);
        } finally {
            // Страховочная уборка скопированного профиля с авторизацией и временных деревьев оценки.
            cleanupQuietly(agentRunRoot);
            cleanupQuietly(evalRunRoot);
        }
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

    private void capturePatchBestEffort(Path agentRepo, String baseHeadSha, Path patchFile) {
        try {
            String patch = gitBuilder.captureCandidatePatch(agentRepo, baseHeadSha);
            Files.writeString(patchFile, patch, StandardCharsets.UTF_8);
        } catch (Exception ex) {
            // Сбой снятия диагностического diff не должен срывать оценку решения в Maven.
            try {
                Files.writeString(patchFile, "# Не удалось снять diff: " + ex.getMessage(), StandardCharsets.UTF_8);
            } catch (IOException ignored) {
                // Игнорируем вторичную ошибку записи диагностического файла.
            }
        }
    }

    private ShiftLeftTestAdapter requireShiftLeftAdapter(String id) {
        ShiftLeftTestAdapter adapter = shiftLeftAdapters.get(id);
        if (adapter == null) {
            throw new IllegalArgumentException(
                    "Неизвестный shiftLeftAdapter '" + id + "'. Доступны: " + shiftLeftAdapters.keySet());
        }
        return adapter;
    }

    private static CaseRun.Status computeFinalVerdict(
            AgentRun agentRun, @Nullable SuiteRun shiftLeftAfter, @Nullable SuiteRun unitAfter) {
        if (isInfraFailure(shiftLeftAfter) || isInfraFailure(unitAfter)) {
            return CaseRun.Status.EVAL_ERROR;
        }
        boolean shiftLeftOk = shiftLeftAfter == null || shiftLeftAfter.status() == SuiteRun.Status.PASSED;
        boolean unitOk = unitAfter == null || unitAfter.status() == SuiteRun.Status.PASSED;
        if (shiftLeftOk && unitOk) {
            return CaseRun.Status.PASSED;
        }
        if (agentRun.timedOut() || (agentRun.exitCode() != null && agentRun.exitCode() != 0)) {
            return CaseRun.Status.AGENT_ERROR;
        }
        return CaseRun.Status.FAILED;
    }

    private static boolean isInfraFailure(@Nullable SuiteRun run) {
        return run != null && (run.status() == SuiteRun.Status.REPORT_ERROR || run.status() == SuiteRun.Status.TIMEOUT);
    }

    private static String buildSummaryNote(
            AgentRun agent, @Nullable SuiteRun shiftLeft, @Nullable SuiteRun unit) {
        List<String> parts = new ArrayList<>();
        if (agent.timedOut()) {
            parts.add("Агент остановлен по таймауту (проверили частичный результат)");
        } else if (agent.exitCode() != null && agent.exitCode() != 0) {
            parts.add("CLI агента завершился с кодом " + agent.exitCode());
        }
        if (agent.errorMessage() != null && !agent.errorMessage().isBlank()) {
            parts.add("ошибка чтения потока агента: " + agent.errorMessage());
        }
        if (shiftLeft != null) {
            parts.add("shift-left: " + shiftLeft.status());
        }
        if (unit != null) {
            parts.add("unit: " + unit.status());
        }
        return String.join("; ", parts);
    }
}
