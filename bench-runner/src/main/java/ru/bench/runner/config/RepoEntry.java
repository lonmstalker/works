package ru.bench.runner.config;

import java.nio.file.Path;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Описание локального зеркала одного git-репозитория и его инструментов сборки.
 */
public record RepoEntry(
        Path mirrorPath,
        @Nullable Path javaHome,
        @Nullable String mavenExecutable) {

    public RepoEntry {
        mirrorPath = Objects.requireNonNull(mirrorPath, "mirrorPath не должен быть null")
                .toAbsolutePath()
                .normalize();
        javaHome = javaHome == null ? null : javaHome.toAbsolutePath().normalize();
        mavenExecutable = (mavenExecutable == null || mavenExecutable.isBlank())
                ? null
                : mavenExecutable.trim();
    }
}
