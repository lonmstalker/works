package ru.bench.runner.spi;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import ru.bench.runner.model.AgentRun;
import ru.bench.runner.model.AgentTask;
import ru.bench.runner.model.SandboxPolicy;

/**
 * Точка расширения #1: провайдер CLI-агента (GigaCode CLI, Codex CLI, Claude Code, Stub).
 *
 * Каждый провайдер сам разбирает свой блок providerConfig (свои пути профилей, пермишшны и MCP-формат)
 * и переводит общий SandboxPolicy в родные настройки своего CLI.
 * Процесс запускает и ограничивает SandboxManager.
 */
public interface AgentProvider {

    record Launch(List<String> argv, Map<String, String> providerEnv) {
        public Launch {
            argv = List.copyOf(argv);
            providerEnv = Map.copyOf(providerEnv);
        }
    }

    record AgentIO(OutputStream stdin, InputStream stdout, InputStream stderr) {}

    String id();

    Launch prepare(AgentTask task, SandboxPolicy policy, @Nullable JsonNode providerConfig) throws IOException;

    AgentRun.TraceCoverage exchange(AgentTask task, AgentIO io, TraceSink trace)
            throws IOException, InterruptedException;
}
