package ru.bench.runner.model;

import java.util.List;
import org.jspecify.annotations.Nullable;
import ru.bench.contract.TestId;

/**
 * Результат одного тестового сценария (включая все попытки и ошибки) для отчёта.
 */
public record TestRow(
        TestId id,
        String displayName,
        Status status,
        double durationSec,
        List<Attempt> attempts) {

    public enum Status {
        PASSED,
        FAILED,
        ERROR,
        CONTAINER_ERROR,
        SKIPPED,
        FLAKY,
        NOT_RUN
    }

    public record Attempt(
            Status status,
            @Nullable String errorType,
            @Nullable String message,
            @Nullable String stack) {}

    public TestRow {
        attempts = List.copyOf(attempts);
    }
}
