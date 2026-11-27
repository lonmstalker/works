package ru.bench.contract;

import java.util.Objects;

/**
 * Описание источника отчётов тестов для конкретного модуля и плагина Maven.
 */
public record ReportSource(String module, String execution, String parser, String glob) {

    public static final ReportSource DEFAULT_SUREFIRE = new ReportSource(
            ".", "surefire", "surefire-xml", "**/target/surefire-reports/TEST-*.xml");
    public static final ReportSource DEFAULT_FAILSAFE = new ReportSource(
            ".", "failsafe", "surefire-xml", "**/target/failsafe-reports/TEST-*.xml");

    public ReportSource {
        module = (module == null || module.isBlank()) ? "." : module.replace('\\', '/').trim();
        execution = (execution == null || execution.isBlank()) ? "surefire" : execution.trim();
        parser = (parser == null || parser.isBlank()) ? "surefire-xml" : parser.trim();
        glob = requireNonBlank(glob, "glob").replace('\\', '/');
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
