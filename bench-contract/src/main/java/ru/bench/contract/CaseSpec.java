package ru.bench.contract;

import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Контракт одного тесткейса /cases/&lt;task&gt;/case.json.
 * Если jiraKey не задан в файле, CaseLoader подставляет его из имени каталога кейса.
 */
public record CaseSpec(
        int schemaVersion,
        @Nullable String jiraKey,
        String repoId,
        String baseCommit,
        @Nullable String prompt,
        String shiftLeftAdapter,
        List<String> solutionPaths,
        @Nullable Integer timeoutMinutes,
        @Nullable SuiteSpec shiftLeft,
        @Nullable SuiteSpec unit,
        List<ExpectedRed> baselineRed) {

    public static final int CURRENT_SCHEMA_VERSION = 1;
    public static final int DEFAULT_TIMEOUT_MINUTES = 20;
    private static final Pattern SAFE_KEY_PATTERN = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");

    public CaseSpec {
        if (schemaVersion != CURRENT_SCHEMA_VERSION) {
            throw new IllegalArgumentException(
                    "Неподдерживаемая schemaVersion=" + schemaVersion + ", ожидается " + CURRENT_SCHEMA_VERSION);
        }
        jiraKey = (jiraKey == null || jiraKey.isBlank()) ? null : requireSafeIdentifier(jiraKey, "jiraKey");
        repoId = requireSafeIdentifier(repoId, "repoId");
        baseCommit = requireNonBlank(baseCommit, "baseCommit");
        prompt = (prompt == null || prompt.isBlank()) ? null : prompt.trim();
        shiftLeftAdapter = (shiftLeftAdapter == null || shiftLeftAdapter.isBlank())
                ? "files"
                : shiftLeftAdapter.trim();
        solutionPaths = (solutionPaths == null || solutionPaths.isEmpty())
                ? List.of("src/main/**", "**/src/main/**")
                : List.copyOf(solutionPaths);
        timeoutMinutes = (timeoutMinutes == null || timeoutMinutes <= 0)
                ? DEFAULT_TIMEOUT_MINUTES
                : timeoutMinutes;
        if (shiftLeft == null && unit == null) {
            throw new IllegalArgumentException("Кейс обязан задавать хотя бы один набор тестов: shiftLeft или unit");
        }
        baselineRed = baselineRed == null ? List.of() : List.copyOf(baselineRed);
    }

    public CaseSpec withJiraKey(String resolvedKey) {
        return new CaseSpec(
                schemaVersion, resolvedKey, repoId, baseCommit, prompt, shiftLeftAdapter,
                solutionPaths, timeoutMinutes, shiftLeft, unit, baselineRed);
    }

    public String requireJiraKey() {
        if (jiraKey == null) {
            throw new IllegalStateException("jiraKey не задан");
        }
        return jiraKey;
    }

    public int effectiveTimeoutMinutes() {
        return timeoutMinutes == null ? DEFAULT_TIMEOUT_MINUTES : timeoutMinutes;
    }

    public String effectivePrompt() {
        if (prompt != null) {
            return prompt;
        }
        return "Реализуй задачу " + requireJiraKey()
                + ". Используй постановку Jira и репозиторий аналитики как источники требований.";
    }

    public static String requireSafeIdentifier(String value, String field) {
        String trimmed = requireNonBlank(value, field);
        if (!SAFE_KEY_PATTERN.matcher(trimmed).matches() || trimmed.contains("..")) {
            throw new IllegalArgumentException(
                    field + " должен содержать только безопасные символы [A-Za-z0-9._-]: " + value);
        }
        return trimmed;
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
