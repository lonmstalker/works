package ru.bench.runner.model;

import java.nio.file.Path;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Полный результат прогона одного кейса.
 */
public record CaseRun(
        String jiraKey,
        String repoId,
        String runId,
        String providerId,
        String baseCommit,
        Status status,
        long durationMs,
        @Nullable String summaryNote,
        @Nullable AgentRun agent,
        List<SuiteRun> suites,
        Path artifactsDir) {

    public enum Status {
        PASSED,
        FAILED,
        SKIPPED_BASELINE_NOT_RED,
        PREFLIGHT_ERROR,
        AGENT_ERROR,
        EVAL_ERROR
    }

    public CaseRun {
        suites = List.copyOf(suites);
    }
}
