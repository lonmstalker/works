package ru.bench.runner.model;

import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Результат одного тестового сценария (включая все попытки и ошибки) для отчёта.
 * Поле id имеет строковый формат "ru.demo.FooTest#bar" или "module::ru.demo.FooTest#bar".
 */
public record TestRow(
        String id,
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
