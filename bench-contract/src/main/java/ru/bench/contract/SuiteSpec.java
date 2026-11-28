package ru.bench.contract;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Описание одного тестового набора (unit, shift-left, integration и др.).
 *
 * - source=SOLUTION: тесты берутся из solutionCommit (автоматически по diff base..solution в src/test/** или по testPaths).
 * - source=BASE: тесты уже лежат в baseCommit (прячутся от агента, проверяются красными ДО агента по умолчанию).
 * - source=OVERLAY: тесты лежат локально в папке assetsDir внутри кейса.
 *
 * Идентификаторы в expected / baselineRed.test задаются строкой:
 * "ru.demo.FooTest#bar" или "module::ru.demo.FooTest#bar".
 */
public record SuiteSpec(
        String name,
        Source source,
        @Nullable Boolean checkRedBeforeAgent,
        List<String> testPaths,
        @Nullable String toggleJsonField,
        @Nullable JsonNode toggleValue,
        @Nullable String assetsDir,
        String preparer,
        @Nullable JsonNode preparerConfig,
        List<String> mavenArgs,
        List<ReportSource> reports,
        List<String> expected,
        List<ExpectedRed> baselineRed) {

    public enum Source {
        @JsonAlias({"base"})
        BASE,
        @JsonAlias({"solution"})
        SOLUTION,
        @JsonAlias({"overlay"})
        OVERLAY
    }

    public SuiteSpec {
        name = CaseSpec.requireSafeIdentifier(name, "suite.name");
        source = source == null ? Source.SOLUTION : source;
        checkRedBeforeAgent = checkRedBeforeAgent == null
                ? (source == Source.BASE)
                : checkRedBeforeAgent;
        testPaths = normalizeRelativePathList(testPaths, "testPaths");
        toggleJsonField = Strings.normalizeBlank(toggleJsonField);
        assetsDir = validateOptionalRelativePath(assetsDir, "assetsDir");
        if (source == Source.OVERLAY && assetsDir == null) {
            throw new IllegalArgumentException(
                    "Сьют '" + name + "' со source=OVERLAY обязан указывать assetsDir");
        }
        preparer = Strings.defaultIfBlank(preparer, "files");
        mavenArgs = List.copyOf(Objects.requireNonNull(mavenArgs, "mavenArgs не должен быть null"));
        if (mavenArgs.isEmpty()) {
            throw new IllegalArgumentException("mavenArgs не должен быть пустым в сьюте '" + name + "'");
        }
        reports = (reports == null || reports.isEmpty())
                ? List.of(ReportSource.DEFAULT_SUREFIRE, ReportSource.DEFAULT_FAILSAFE)
                : List.copyOf(reports);
        expected = normalizeExpectedList(expected);
        baselineRed = baselineRed == null ? List.of() : List.copyOf(baselineRed);
    }

    public boolean shouldCheckRedBeforeAgent() {
        return Boolean.TRUE.equals(checkRedBeforeAgent);
    }

    private static List<String> normalizeExpectedList(@Nullable List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        List<String> out = new ArrayList<>(raw.size());
        for (String item : raw) {
            out.add(Strings.normalizeTestId(item, "expected"));
        }
        return List.copyOf(out);
    }

    private static List<String> normalizeRelativePathList(@Nullable List<String> raw, String field) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        List<String> out = new ArrayList<>(raw.size());
        for (String item : raw) {
            String clean = validateOptionalRelativePath(item, field);
            if (clean != null) {
                out.add(clean);
            }
        }
        return List.copyOf(out);
    }

    private static @Nullable String validateOptionalRelativePath(@Nullable String raw, String field) {
        String trimmed = Strings.normalizeBlank(raw);
        if (trimmed == null) {
            return null;
        }
        String normalized = trimmed.replace('\\', '/');
        while (normalized.endsWith("/") && normalized.length() > 1) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        if (normalized.startsWith("/") || normalized.contains("..") || normalized.contains(":")) {
            throw new IllegalArgumentException(field + " должен быть безопасным относительным путём: " + raw);
        }
        return normalized;
    }
}
