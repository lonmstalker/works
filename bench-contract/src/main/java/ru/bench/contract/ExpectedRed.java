package ru.bench.contract;

import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Ожидаемое падение shift-left теста на базовом коммите ДО запуска агента.
 * Помогает отличить предметный красный тест от инфраструктурного сбоя.
 */
public record ExpectedRed(
        TestId test,
        @Nullable String errorType,
        @Nullable String messageContains) {

    public ExpectedRed {
        Objects.requireNonNull(test, "test не должен быть null");
        errorType = normalizeBlank(errorType);
        messageContains = normalizeBlank(messageContains);
    }

    private static @Nullable String normalizeBlank(@Nullable String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }
}
