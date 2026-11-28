package ru.bench.runner.config;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;
import ru.bench.contract.Strings;

/**
 * Конфигурация установки раннера.
 *
 * Может не передаваться вовсе (тогда используются дефолтные папки ./work/*, а репозитории
 * клонируются автоматически по repoUrl из case.json). Настройки провайдеров живут в providers.&lt;id&gt;.
 */
public record RunnerConfig(
        Path runnerPrivateRoot,
        Path agentRoot,
        Path evalRoot,
        @Nullable Path mavenRepoLocal,
        @Nullable Path agentMavenRepoLocal,
        @Nullable Path mavenSettings,
        List<String> mavenPassThroughEnv,
        List<String> extraMavenArgs,
        @Nullable Integer mavenTimeoutMinutes,
        String gitExecutable,
        List<String> deniedShellPatterns,
        Map<String, RepoEntry> repos,
        Map<String, JsonNode> providers) {

    public static final int DEFAULT_MAVEN_TIMEOUT_MINUTES = 15;

    public RunnerConfig {
        runnerPrivateRoot = normalizeRequired(runnerPrivateRoot, "runnerPrivateRoot");
        agentRoot = normalizeRequired(agentRoot, "agentRoot");
        evalRoot = normalizeRequired(evalRoot, "evalRoot");
        mavenRepoLocal = mavenRepoLocal == null ? null : mavenRepoLocal.toAbsolutePath().normalize();
        agentMavenRepoLocal = agentMavenRepoLocal == null ? null : agentMavenRepoLocal.toAbsolutePath().normalize();
        mavenSettings = mavenSettings == null ? null : mavenSettings.toAbsolutePath().normalize();
        mavenPassThroughEnv = mavenPassThroughEnv == null ? List.of() : List.copyOf(mavenPassThroughEnv);
        extraMavenArgs = extraMavenArgs == null ? List.of() : List.copyOf(extraMavenArgs);
        mavenTimeoutMinutes = (mavenTimeoutMinutes == null || mavenTimeoutMinutes <= 0)
                ? DEFAULT_MAVEN_TIMEOUT_MINUTES
                : mavenTimeoutMinutes;
        gitExecutable = Strings.defaultIfBlank(gitExecutable, "git");
        deniedShellPatterns = (deniedShellPatterns == null || deniedShellPatterns.isEmpty())
                ? List.of("rm -rf", "sudo")
                : List.copyOf(deniedShellPatterns);
        repos = repos == null ? Map.of() : Map.copyOf(repos);
        providers = providers == null ? Map.of() : Map.copyOf(providers);
    }

    public static RunnerConfig defaults() {
        return new RunnerConfig(
                Path.of("work/private"),
                Path.of("work/agent"),
                Path.of("work/eval"),
                null,
                null,
                null,
                List.of(),
                List.of(),
                DEFAULT_MAVEN_TIMEOUT_MINUTES,
                "git",
                List.of("rm -rf", "sudo"),
                Map.of(),
                Map.of());
    }

    public int effectiveMavenTimeoutMinutes() {
        return mavenTimeoutMinutes == null ? DEFAULT_MAVEN_TIMEOUT_MINUTES : mavenTimeoutMinutes;
    }

    public @Nullable RepoEntry findRepo(@Nullable String repoId) {
        return repoId == null ? null : repos.get(repoId);
    }

    public @Nullable JsonNode providerConfig(String providerId) {
        return providers.get(providerId);
    }

    public static RunnerConfig load(Path configFile) throws IOException {
        Path normalized = configFile.toAbsolutePath().normalize();
        if (!Files.isRegularFile(normalized)) {
            throw new IOException("Не найден конфиг раннера: " + normalized);
        }
        ObjectMapper mapper = new ObjectMapper()
                .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES);
        return mapper.readValue(normalized.toFile(), RunnerConfig.class);
    }

    private static Path normalizeRequired(Path path, String field) {
        return Objects.requireNonNull(path, field + " не должен быть null")
                .toAbsolutePath()
                .normalize();
    }
}
