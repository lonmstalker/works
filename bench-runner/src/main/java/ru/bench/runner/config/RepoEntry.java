package ru.bench.runner.config;

import java.nio.file.Path;
import java.util.List;
import org.jspecify.annotations.Nullable;
import ru.bench.contract.Strings;

/**
 * Необязательные локальные настройки конкретного репозитория в runner-config.json:
 * локальное зеркало (если не хотим клонировать по repoUrl), JDK, исполняемый файл Maven и settings.xml.
 */
public record RepoEntry(
        @Nullable Path mirrorPath,
        @Nullable Path javaHome,
        @Nullable String mavenExecutable,
        @Nullable Path mavenSettings,
        List<String> extraMavenArgs) {

    public RepoEntry {
        mirrorPath = mirrorPath == null ? null : mirrorPath.toAbsolutePath().normalize();
        javaHome = javaHome == null ? null : javaHome.toAbsolutePath().normalize();
        mavenExecutable = Strings.normalizeBlank(mavenExecutable);
        mavenSettings = mavenSettings == null ? null : mavenSettings.toAbsolutePath().normalize();
        extraMavenArgs = extraMavenArgs == null ? List.of() : List.copyOf(extraMavenArgs);
    }

    public static RepoEntry empty() {
        return new RepoEntry(null, null, null, null, List.of());
    }
}
