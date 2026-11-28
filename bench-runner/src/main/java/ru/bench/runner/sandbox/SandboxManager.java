package ru.bench.runner.sandbox;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.Nullable;
import ru.bench.runner.model.AgentRun;
import ru.bench.runner.model.AgentTask;
import ru.bench.runner.model.SandboxPolicy;
import ru.bench.runner.spi.AgentProvider;
import ru.bench.runner.spi.TraceSink;

/**
 * Владеет изолированными директориями агента, переменными окружения Windows/Linux, запуском CLI и таймаутом.
 */
public final class SandboxManager {

    private static final Set<String> RESERVED_ENV_KEYS = Set.of(
            "HOME", "USERPROFILE", "APPDATA", "LOCALAPPDATA", "TMPDIR", "TEMP", "TMP",
            "XDG_CONFIG_HOME", "XDG_CACHE_HOME", "XDG_DATA_HOME", "PATH");

    public AgentRun runAgent(
            AgentProvider provider,
            AgentTask task,
            SandboxPolicy policy,
            @Nullable JsonNode providerConfig,
            @Nullable Path agentMavenRepoLocal,
            Duration timeout,
            TraceSink trace) throws IOException, InterruptedException {
        Files.createDirectories(task.home());
        Files.createDirectories(task.temp());

        AgentProvider.Launch launch = provider.prepare(task, policy, providerConfig);
        Map<String, String> env = buildSandboxEnv(task, launch.providerEnv(), agentMavenRepoLocal);

        ProcessBuilder pb = new ProcessBuilder(ProcessExecutor.adaptCommandForOs(launch.argv(), env));
        pb.directory(task.repo().toFile());
        pb.environment().clear();
        pb.environment().putAll(env);

        long startNanos = System.nanoTime();
        Process process = pb.start();
        AgentProvider.AgentIO io = new AgentProvider.AgentIO(
                process.getOutputStream(), process.getInputStream(), process.getErrorStream());

        AgentRun.TraceCoverage[] coverageHolder = {
                new AgentRun.TraceCoverage(AgentRun.Availability.UNAVAILABLE, AgentRun.Availability.UNAVAILABLE)
        };
        Exception[] exchangeError = {null};
        Thread exchangeThread = ProcessExecutor.startDaemon("agent-exchange", () -> {
            try {
                coverageHolder[0] = provider.exchange(task, io, trace);
            } catch (Exception ex) {
                exchangeError[0] = ex;
            }
        });

        boolean timedOut = false;
        try {
            boolean finished = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
            timedOut = !finished;
            if (timedOut) {
                ProcessExecutor.killProcessTree(process);
                process.waitFor(5, TimeUnit.SECONDS);
            }
        } catch (InterruptedException ex) {
            ProcessExecutor.killProcessTree(process);
            Thread.currentThread().interrupt();
            throw ex;
        } finally {
            // Всегда подчищаем оставшихся потомков (например, дочерние MCP-процессы), даже после штатного выхода CLI.
            ProcessExecutor.killProcessTree(process);
            exchangeThread.join(10_000);
            if (exchangeThread.isAlive()) {
                closeQuietly(io.stdout());
                closeQuietly(io.stderr());
                exchangeThread.interrupt();
                exchangeThread.join(2_000);
            }
        }

        long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        Integer exitCode = timedOut ? null : process.exitValue();
        String errorMessage = exchangeError[0] == null ? null : exchangeError[0].getMessage();
        return new AgentRun(exitCode, timedOut, durationMs, coverageHolder[0], errorMessage);
    }

    private static Map<String, String> buildSandboxEnv(
            AgentTask task,
            Map<String, String> providerEnv,
            @Nullable Path agentMavenRepoLocal) {
        Map<String, String> result = new HashMap<>();

        // Хостовые GIGACODE_HOME / CODEX_HOME намеренно не наследуются — их выставляет сам провайдер.
        for (String key : new String[] {
                "PATH", "SystemRoot", "COMSPEC", "PATHEXT", "JAVA_HOME",
                "LANG", "LC_ALL", "HTTP_PROXY", "HTTPS_PROXY", "NO_PROXY",
                "SSL_CERT_FILE", "NODE_EXTRA_CA_CERTS"}) {
            String value = System.getenv(key);
            if (value != null && !value.isBlank()) {
                result.put(key, value);
            }
        }

        for (Map.Entry<String, String> entry : providerEnv.entrySet()) {
            if (!RESERVED_ENV_KEYS.contains(entry.getKey().toUpperCase(Locale.ROOT))) {
                result.put(entry.getKey(), entry.getValue());
            }
        }

        String homeStr = task.home().toString();
        String tmpStr = task.temp().toString();
        result.put("HOME", homeStr);
        result.put("USERPROFILE", homeStr);
        result.put("APPDATA", task.home().resolve("AppData").resolve("Roaming").toString());
        result.put("LOCALAPPDATA", task.home().resolve("AppData").resolve("Local").toString());
        result.put("XDG_CONFIG_HOME", task.home().resolve(".config").toString());
        result.put("XDG_CACHE_HOME", task.home().resolve(".cache").toString());
        result.put("XDG_DATA_HOME", task.home().resolve(".local").resolve("share").toString());
        result.put("TMPDIR", tmpStr);
        result.put("TEMP", tmpStr);
        result.put("TMP", tmpStr);
        result.put("GIT_TERMINAL_PROMPT", "0");

        if (agentMavenRepoLocal != null) {
            String repoStr = agentMavenRepoLocal.toString();
            String repoOpt = repoStr.contains(" ")
                    ? "\"-Dmaven.repo.local=" + repoStr + "\""
                    : "-Dmaven.repo.local=" + repoStr;
            result.put("MAVEN_OPTS", repoOpt);
        }
        return result;
    }

    private static void closeQuietly(java.io.Closeable closeable) {
        try {
            closeable.close();
        } catch (IOException ignored) {
            // Поток уже закрыт при завершении процесса.
        }
    }
}
