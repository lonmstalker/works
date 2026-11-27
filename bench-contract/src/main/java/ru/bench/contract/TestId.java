package ru.bench.contract;

import java.util.Objects;

/**
 * Уникальный ключ тестового сценария (по умолчанию module=".", execution="surefire").
 * Сравнивается напрямую как record (без строковых ключей).
 */
public record TestId(String module, String execution, String scenario) {

    public TestId {
        module = (module == null || module.isBlank()) ? "." : module.replace('\\', '/').trim();
        execution = (execution == null || execution.isBlank()) ? "surefire" : execution.trim();
        scenario = requireNonBlank(scenario, "scenario");
    }

    private static String requireNonBlank(String value, String field) {
        Objects.requireNonNull(value, field + " не должен быть null");
        String trimmed = value.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException(field + " не должен быть пустым");
        }
        return trimmed;
    }
}
