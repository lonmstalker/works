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

/**
 * Конфигурация установки раннера.
 *
 * Настройки конкретных провайдеров (пути домашних директорий, пермишшны, MCP-конфиги, флаги CLI)
 * живут в карте providers.&lt;providerId&gt; — у каждого провайдера своя схема и свой формат конфига.
 */
public record RunnerConfig(
        Path runnerPrivateRoot,
        Path agentRoot,
        Path evalRoot,
        @Nullable Path mavenRepoLocal,
        @Nullable Path agentMavenRepoLocal,
        String gitExecutable,
        List<String> deniedShellPatterns,
        Map<String, RepoEntry> repos,
        Map<String, JsonNode> providers) {

    public RunnerConfig {
        runnerPrivateRoot = normalizeRequired(runnerPrivateRoot, "runnerPrivateRoot");
        agentRoot = normalizeRequired(agentRoot, "agentRoot");
        evalRoot = normalizeRequired(evalRoot, "evalRoot");
        mavenRepoLocal = mavenRepoLocal == null ? null : mavenRepoLocal.toAbsolutePath().normalize();
        agentMavenRepoLocal = agentMavenRepoLocal == null ? null : agentMavenRepoLocal.toAbsolutePath().normalize();
        gitExecutable = (gitExecutable == null || gitExecutable.isBlank()) ? "git" : gitExecutable.trim();
        deniedShellPatterns = (deniedShellPatterns == null || deniedShellPatterns.isEmpty())
                ? List.of("rm -rf", "sudo")
                : List.copyOf(deniedShellPatterns);
        repos = repos == null ? Map.of() : Map.copyOf(repos);
        providers = providers == null ? Map.of() : Map.copyOf(providers);
    }

    public RepoEntry requireRepo(String repoId) {
        RepoEntry entry = repos.get(repoId);
        if (entry == null) {
            throw new IllegalArgumentException("Репозиторий '" + repoId + "' не зарегистрирован в runner-config.json");
        }
        return entry;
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
                .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        return mapper.readValue(normalized.toFile(), RunnerConfig.class);
    }

    private static Path normalizeRequired(Path path, String field) {
        return Objects.requireNonNull(path, field + " не должен быть null")
                .toAbsolutePath()
                .normalize();
    }
}
