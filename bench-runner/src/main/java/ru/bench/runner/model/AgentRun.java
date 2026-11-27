package ru.bench.runner.model;

import org.jspecify.annotations.Nullable;

/**
 * Итог запуска CLI-агента (отдельно от исхода тестов).
 */
public record AgentRun(
        @Nullable Integer exitCode,
        boolean timedOut,
        long durationMs,
        TraceCoverage trace,
        @Nullable String errorMessage) {

    public enum Availability {
        AVAILABLE,
        UNAVAILABLE
    }

    public record TraceCoverage(Availability toolCalls, Availability thinkingSummary) {}
}
