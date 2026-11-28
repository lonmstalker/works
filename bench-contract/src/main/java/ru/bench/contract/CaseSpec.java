package ru.bench.contract;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Контракт одного тесткейса /cases/&lt;task&gt;/case.json.
 *
 * Универсален для любых наборов тестов (unit, shift-left, integration) и самодостаточен:
 * содержит ссылку на git-репозиторий, ветку, baseCommit (или вычисляет его из solutionCommit^1)
 * и solutionCommit (эталон для извлечения тестов и команды validate).
 */
public record CaseSpec(
        int schemaVersion,
        @Nullable String jiraKey,
        @Nullable String repoId,
        @Nullable String repoUrl,
        @Nullable String branch,
        @Nullable String baseCommit,
        @Nullable String solutionCommit,
        @Nullable String prompt,
        @Nullable Integer timeoutMinutes,
        List<SuiteSpec> suites) {

    public static final int CURRENT_SCHEMA_VERSION = 1;
    public static final int DEFAULT_TIMEOUT_MINUTES = 20;
    private static final Pattern SAFE_KEY_PATTERN = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");

    public CaseSpec {
        if (schemaVersion != CURRENT_SCHEMA_VERSION) {
            throw new IllegalArgumentException(
                    "Неподдерживаемая schemaVersion=" + schemaVersion + ", ожидается " + CURRENT_SCHEMA_VERSION);
        }
        jiraKey = Strings.normalizeBlank(jiraKey) == null ? null : requireSafeIdentifier(jiraKey, "jiraKey");
        repoId = Strings.normalizeBlank(repoId) == null ? null : requireSafeIdentifier(repoId, "repoId");
        repoUrl = Strings.normalizeBlank(repoUrl);
        if (repoId == null && repoUrl == null) {
            throw new IllegalArgumentException("Кейс обязан задавать repoUrl или repoId");
        }
        branch = Strings.normalizeBlank(branch);
        baseCommit = Strings.normalizeBlank(baseCommit);
        solutionCommit = Strings.normalizeBlank(solutionCommit);
        if (baseCommit == null && solutionCommit == null) {
            throw new IllegalArgumentException("Кейс обязан задавать baseCommit и/или solutionCommit");
        }
        prompt = Strings.normalizeBlank(prompt);
        timeoutMinutes = (timeoutMinutes == null || timeoutMinutes <= 0)
                ? DEFAULT_TIMEOUT_MINUTES
                : timeoutMinutes;

        Objects.requireNonNull(suites, "suites не должен быть null");
        if (suites.isEmpty()) {
            throw new IllegalArgumentException("Кейс обязан задавать хотя бы один тестовый набор в suites");
        }
        Set<String> seenNames = new HashSet<>();
        for (SuiteSpec suite : suites) {
            Objects.requireNonNull(suite, "Элемент suites не должен быть null");
            if (!seenNames.add(suite.name())) {
                throw new IllegalArgumentException("Повторяющееся имя тестового набора: " + suite.name());
            }
            if (suite.source() == SuiteSpec.Source.SOLUTION && solutionCommit == null) {
                throw new IllegalArgumentException(
                        "Сьют '" + suite.name() + "' со source=SOLUTION требует указания solutionCommit");
            }
        }
        suites = List.copyOf(suites);
    }

    public CaseSpec withJiraKey(String resolvedKey) {
        return new CaseSpec(
                schemaVersion, resolvedKey, repoId, repoUrl, branch, baseCommit,
                solutionCommit, prompt, timeoutMinutes, suites);
    }

    public String requireJiraKey() {
        if (jiraKey == null) {
            throw new IllegalStateException("jiraKey не задан");
        }
        return jiraKey;
    }

    public String effectiveRepoLabel() {
        if (repoId != null) {
            return repoId;
        }
        if (repoUrl == null) {
            return "unknown";
        }
        String trimmed = repoUrl.replace('\\', '/');
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        int slash = trimmed.lastIndexOf('/');
        String last = slash >= 0 ? trimmed.substring(slash + 1) : trimmed;
        if (last.endsWith(".git")) {
            last = last.substring(0, last.length() - 4);
        }
        return last.isBlank() ? "repo" : last;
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
        String trimmed = Strings.requireNonBlank(value, field);
        if (!SAFE_KEY_PATTERN.matcher(trimmed).matches() || trimmed.contains("..")) {
            throw new IllegalArgumentException(
                    field + " должен содержать только безопасные символы [A-Za-z0-9._-]: " + value);
        }
        return trimmed;
    }
}
