package ru.bench.runner.provider;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import ru.bench.runner.model.AgentRun;
import ru.bench.runner.model.AgentTask;
import ru.bench.runner.model.SandboxPolicy;
import ru.bench.runner.sandbox.FileOps;
import ru.bench.runner.spi.AgentProvider;
import ru.bench.runner.spi.TraceSink;

/**
 * Детерминированный провайдер-заглушка для тестирования bench-runner на Windows/Linux без живой LLM.
 */
public final class StubProvider implements AgentProvider {

    public static final String ID = "stub";

    private final @Nullable Path cliSolutionOverlayDir;
    private final QwenStreamJsonParser parser = new QwenStreamJsonParser();
    private volatile @Nullable Path activeSolutionDir;

    public StubProvider(@Nullable Path cliSolutionOverlayDir) {
        this.cliSolutionOverlayDir = cliSolutionOverlayDir;
    }

    @Override
    public String id() {
        return ID;
    }

    @Override
    public Launch prepare(AgentTask task, SandboxPolicy policy, @Nullable JsonNode providerConfig) throws IOException {
        Files.createDirectories(task.home().resolve(".stub"));
        this.activeSolutionDir = resolveSolutionDir(providerConfig);
        String javaBin = ProcessHandle.current().info().command().orElse("java");
        return new Launch(List.of(javaBin, "-version"), Map.of("BENCH_STUB_TASK", task.jiraKey()));
    }

    @Override
    public AgentRun.TraceCoverage exchange(AgentTask task, AgentIO io, TraceSink trace) throws IOException {
        io.stdin().close();
        io.stdout().readAllBytes();
        io.stderr().readAllBytes();

        emit(trace, """
                {"type":"assistant","message":{"content":[
                  {"type":"thinking","thinking":"Анализирую задачу %s через Jira и аналитику."},
                  {"type":"tool_use","id":"call-1","name":"mcp__jira__get_issue","input":{"key":"%s"}}
                ]}}""".formatted(task.jiraKey(), task.jiraKey()));
        emit(trace, """
                {"type":"user","message":{"content":[
                  {"type":"tool_result","tool_use_id":"call-1","content":"OK"}
                ]}}""");

        Path solutionDir = activeSolutionDir;
        if (solutionDir != null && Files.isDirectory(solutionDir)) {
            FileOps.applyOverlay(solutionDir, task.repo());
            emit(trace, """
                    {"type":"assistant","message":{"content":[
                      {"type":"tool_use","id":"call-2","name":"write_file","input":{"source":"stub-solution"}},
                      {"type":"text","text":"Реализация применена."}
                    ]}}""");
        }
        return new AgentRun.TraceCoverage(AgentRun.Availability.AVAILABLE, AgentRun.Availability.AVAILABLE);
    }

    private @Nullable Path resolveSolutionDir(@Nullable JsonNode cfg) {
        if (cliSolutionOverlayDir != null) {
            return cliSolutionOverlayDir;
        }
        if (cfg != null && cfg.hasNonNull("solutionDir")) {
            String raw = cfg.get("solutionDir").asText("").trim();
            if (!raw.isEmpty()) {
                return Path.of(raw).toAbsolutePath().normalize();
            }
        }
        return null;
    }

    private void emit(TraceSink trace, String jsonLine) throws IOException {
        for (QwenStreamJsonParser.ParsedEvent event : parser.parseLine(jsonLine.replace('\n', ' '))) {
            trace.append(Instant.now(), ID, event.kind(), event.callId(), event.payloadJson());
        }
    }
}
