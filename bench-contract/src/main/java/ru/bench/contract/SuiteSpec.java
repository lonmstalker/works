package ru.bench.contract;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Настройки одного тестового набора (shift-left или unit).
 * Если reports не указан, автоматически используются стандартные отчёты Surefire и Failsafe XML.
 */
public record SuiteSpec(
        @Nullable String assetsDir,
        @Nullable JsonNode adapterConfig,
        List<String> mavenArgs,
        List<ReportSource> reports,
        List<TestId> expected) {

    public SuiteSpec {
        assetsDir = validateOptionalRelativePath(assetsDir, "assetsDir");
        mavenArgs = List.copyOf(Objects.requireNonNull(mavenArgs, "mavenArgs не должен быть null"));
        if (mavenArgs.isEmpty()) {
            throw new IllegalArgumentException("mavenArgs не должен быть пустым");
        }
        reports = (reports == null || reports.isEmpty())
                ? List.of(ReportSource.DEFAULT_SUREFIRE, ReportSource.DEFAULT_FAILSAFE)
                : List.copyOf(reports);
        expected = expected == null ? List.of() : List.copyOf(expected);
    }

    private static @Nullable String validateOptionalRelativePath(@Nullable String raw, String field) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.replace('\\', '/').trim();
        if (normalized.startsWith("/") || normalized.contains("..")) {
            throw new IllegalArgumentException(field + " должен быть безопасным относительным путём: " + raw);
        }
        return normalized;
    }
}
