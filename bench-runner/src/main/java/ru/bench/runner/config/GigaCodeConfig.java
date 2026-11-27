package ru.bench.runner.config;

import java.util.List;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * Эксплуатационные настройки GigaCode CLI (раздел providers.gigacode в runner-config.json).
 *
 * Если homeTemplate не задан, GigaCodeProvider сам берёт переменную GIGACODE_HOME, а затем ~/.gigacode.
 */
public record GigaCodeConfig(
        @Nullable String homeTemplate,
        String executable,
        String approvalMode,
        List<String> extraArgs,
        @Nullable Boolean trustMcps,
        List<String> allowedMcps,
        List<String> excludedMcps,
        List<String> extraDeniedPermissions,
        List<String> passThroughEnv,
        Set<String> copyExcludeNames) {

    public static final Set<String> DEFAULT_COPY_EXCLUDES = Set.of(
            "sessions", "threads", "chats", "history", "memory",
            "tmp", "cache", "logs", "GIGACODE.local.md");

    public GigaCodeConfig {
        homeTemplate = (homeTemplate == null || homeTemplate.isBlank()) ? null : homeTemplate.trim();
        executable = (executable == null || executable.isBlank()) ? "gigacode" : executable.trim();
        approvalMode = (approvalMode == null || approvalMode.isBlank()) ? "yolo" : approvalMode.trim();
        extraArgs = extraArgs == null ? List.of() : List.copyOf(extraArgs);
        trustMcps = trustMcps == null ? Boolean.TRUE : trustMcps;
        allowedMcps = allowedMcps == null ? List.of() : List.copyOf(allowedMcps);
        excludedMcps = excludedMcps == null ? List.of() : List.copyOf(excludedMcps);
        extraDeniedPermissions = extraDeniedPermissions == null ? List.of() : List.copyOf(extraDeniedPermissions);
        passThroughEnv = passThroughEnv == null ? List.of() : List.copyOf(passThroughEnv);
        copyExcludeNames = (copyExcludeNames == null || copyExcludeNames.isEmpty())
                ? DEFAULT_COPY_EXCLUDES
                : Set.copyOf(copyExcludeNames);
    }

    public static GigaCodeConfig defaults() {
        return new GigaCodeConfig(null, null, null, null, null, null, null, null, null, null);
    }
}
