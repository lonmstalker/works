package ru.bench.runner.provider;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import ru.bench.runner.config.GigaCodeConfig;
import ru.bench.runner.config.PathResolver;
import ru.bench.runner.model.AgentRun;
import ru.bench.runner.model.AgentTask;
import ru.bench.runner.model.SandboxPolicy;
import ru.bench.runner.model.TraceEvent;
import ru.bench.runner.sandbox.FileOps;
import ru.bench.runner.spi.AgentProvider;
import ru.bench.runner.spi.TraceSink;

/**
 * Дефолтный провайдер GigaCode CLI (форк Qwen Code CLI).
 *
 * - Находит профиль: providers.gigacode.homeTemplate -> GIGACODE_HOME (без учёта регистра на Windows) -> ~/.gigacode.
 * - Копирует окружение целиком (skills/, rules/, agents/, GIGACODE.md, auth, settings.json), кроме сессий/памяти/кэша.
 * - Пробрасывает переменные окружения, на которые ссылаются mcpServers ($VAR / ${VAR}) и passThroughEnv.
 */
public final class GigaCodeProvider implements AgentProvider {

    public static final String ID = "gigacode";
    private static final Pattern ENV_REF = Pattern.compile("\\$(?:\\{([A-Za-z_][A-Za-z0-9_]*)}|([A-Za-z_][A-Za-z0-9_]*))");

    private final Map<String, String> hostEnv;
    private final String hostUserHome;
    private final ObjectMapper mapper;
    private final QwenStreamJsonParser streamParser;

    public GigaCodeProvider() {
        this(System.getenv(), System.getProperty("user.home", "."));
    }

    GigaCodeProvider(Map<String, String> hostEnv, String hostUserHome) {
        this.hostEnv = Map.copyOf(hostEnv);
        this.hostUserHome = hostUserHome;
        this.mapper = new ObjectMapper()
                .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .enable(SerializationFeature.INDENT_OUTPUT);
        this.streamParser = new QwenStreamJsonParser();
    }

    @Override
    public String id() {
        return ID;
    }

    @Override
    public Launch prepare(AgentTask task, SandboxPolicy policy, @Nullable JsonNode providerConfig) throws IOException {
        GigaCodeConfig config = parseConfig(providerConfig);

        // Убираем возможный проектный .gigacode/settings.json внутри репо, чтобы он не расширил права песочницы.
        Files.deleteIfExists(task.repo().resolve(".gigacode").resolve("settings.json"));

        Path sandboxGigaHome = task.home().resolve(".gigacode");
        Files.createDirectories(sandboxGigaHome);

        Path sourceHome = resolveHostGigaCodeHome(config);
        boolean explicitSource = config.homeTemplate() != null || findEnvIgnoreCase("GIGACODE_HOME") != null;
        if (sourceHome != null && Files.isDirectory(sourceHome)) {
            FileOps.copyTree(sourceHome, sandboxGigaHome, config.copyExcludeNames());
        } else if (explicitSource) {
            throw new IOException("Указанный GIGACODE_HOME / homeTemplate не найден: " + sourceHome);
        }

        Path settingsFile = sandboxGigaHome.resolve("settings.json");
        ObjectNode rewrittenSettings = rewriteSandboxSettings(settingsFile, policy, config);

        Map<String, String> providerEnv = collectMcpAndPassThroughEnv(rewrittenSettings, config);
        providerEnv.put("GIGACODE_HOME", sandboxGigaHome.toString());

        List<String> argv = new ArrayList<>();
        argv.add(config.executable());
        argv.add("-p");
        argv.add(task.prompt());
        argv.add("--output-format");
        argv.add("stream-json");
        argv.add("--approval-mode");
        argv.add(config.approvalMode());
        argv.addAll(config.extraArgs());

        return new Launch(argv, providerEnv);
    }

    @Override
    public AgentRun.TraceCoverage exchange(AgentTask task, AgentIO io, TraceSink trace)
            throws IOException, InterruptedException {
        io.stdin().close();

        boolean[] seenTools = {false};
        boolean[] seenThinking = {false};

        Thread stderrReader = Thread.ofVirtual().start(() -> readStderr(io, trace));
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(io.stdout(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                for (QwenStreamJsonParser.ParsedEvent parsed : streamParser.parseLine(line)) {
                    if (parsed.kind() == TraceEvent.Kind.TOOL_CALL || parsed.kind() == TraceEvent.Kind.TOOL_RESULT) {
                        seenTools[0] = true;
                    }
                    if (parsed.kind() == TraceEvent.Kind.THINKING_SUMMARY) {
                        seenThinking[0] = true;
                    }
                    trace.append(Instant.now(), ID, parsed.kind(), parsed.callId(), parsed.payloadJson());
                }
            }
        }
        stderrReader.join(5_000);

        return new AgentRun.TraceCoverage(
                seenTools[0] ? AgentRun.Availability.AVAILABLE : AgentRun.Availability.UNAVAILABLE,
                seenThinking[0] ? AgentRun.Availability.AVAILABLE : AgentRun.Availability.UNAVAILABLE);
    }

    private GigaCodeConfig parseConfig(@Nullable JsonNode node) throws IOException {
        if (node == null || node.isNull()) {
            return GigaCodeConfig.defaults();
        }
        return mapper.treeToValue(node, GigaCodeConfig.class);
    }

    private @Nullable Path resolveHostGigaCodeHome(GigaCodeConfig config) {
        if (config.homeTemplate() != null) {
            return PathResolver.resolveOptional(config.homeTemplate(), hostEnv, hostUserHome);
        }
        String envGigaHome = findEnvIgnoreCase("GIGACODE_HOME");
        if (envGigaHome != null) {
            return PathResolver.resolveOptional(envGigaHome, hostEnv, hostUserHome);
        }
        return Path.of(hostUserHome).resolve(".gigacode").toAbsolutePath().normalize();
    }

    private @Nullable String findEnvIgnoreCase(String key) {
        String direct = hostEnv.get(key);
        if (direct != null && !direct.isBlank()) {
            return direct;
        }
        for (Map.Entry<String, String> entry : hostEnv.entrySet()) {
            if (entry.getKey().equalsIgnoreCase(key) && entry.getValue() != null && !entry.getValue().isBlank()) {
                return entry.getValue();
            }
        }
        return null;
    }

    /**
     * Пробрасывает переменные из passThroughEnv и те $VAR/${VAR}, на которые ссылаются активные mcpServers
     * (с учётом allowedMcps/excludedMcps), чтобы реальные MCP могли авторизоваться без утечки токенов отключённых серверов.
     */
    private Map<String, String> collectMcpAndPassThroughEnv(ObjectNode settings, GigaCodeConfig config) {
        Set<String> envNames = new LinkedHashSet<>(config.passThroughEnv());
        if (settings.get("mcpServers") instanceof ObjectNode mcpServers) {
            mcpServers.properties().forEach(entry -> {
                if (!isMcpServerEnabled(entry.getKey(), config)) {
                    return;
                }
                Matcher matcher = ENV_REF.matcher(entry.getValue().toString());
                while (matcher.find()) {
                    String name = matcher.group(1) != null ? matcher.group(1) : matcher.group(2);
                    if (name != null) {
                        envNames.add(name);
                    }
                }
            });
        }
        Map<String, String> env = new HashMap<>();
        for (String name : envNames) {
            String value = findEnvIgnoreCase(name);
            if (value != null) {
                env.put(name, value);
            }
        }
        return env;
    }

    private static boolean isMcpServerEnabled(String serverName, GigaCodeConfig config) {
        if (!config.allowedMcps().isEmpty() && !config.allowedMcps().contains(serverName)) {
            return false;
        }
        return !config.excludedMcps().contains(serverName);
    }

    private void readStderr(AgentIO io, TraceSink trace) {
        try (BufferedReader err = new BufferedReader(
                new InputStreamReader(io.stderr(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = err.readLine()) != null) {
                if (!line.isBlank()) {
                    ObjectNode payload = mapper.createObjectNode();
                    payload.put("stderr", line);
                    trace.append(Instant.now(), ID + ":stderr", TraceEvent.Kind.ERROR, null, payload.toString());
                }
            }
        } catch (IOException ignored) {
            // Поток может закрыться при завершении процесса по таймауту.
        }
    }

    private ObjectNode rewriteSandboxSettings(Path settingsFile, SandboxPolicy policy, GigaCodeConfig config)
            throws IOException {
        ObjectNode root = readSettingsOrEmpty(settingsFile);

        root.withObject("context").set("includeDirectories", mapper.createArrayNode());
        root.put("chatRecording", true);

        boolean trustValue = Boolean.TRUE.equals(config.trustMcps());
        if (root.get("mcpServers") instanceof ObjectNode mcpServers) {
            mcpServers.properties().forEach(entry -> {
                if (isMcpServerEnabled(entry.getKey(), config) && entry.getValue() instanceof ObjectNode serverCfg) {
                    serverCfg.put("trust", trustValue);
                }
            });
        }

        if (!config.allowedMcps().isEmpty() || !config.excludedMcps().isEmpty()) {
            ObjectNode mcpPolicy = root.withObject("mcp");
            if (!config.allowedMcps().isEmpty()) {
                ArrayNode allowed = mapper.createArrayNode();
                config.allowedMcps().forEach(allowed::add);
                mcpPolicy.set("allowed", allowed);
            }
            if (!config.excludedMcps().isEmpty()) {
                ArrayNode excluded = mapper.createArrayNode();
                config.excludedMcps().forEach(excluded::add);
                mcpPolicy.set("excluded", excluded);
            }
        }

        ObjectNode permissions = root.withObject("permissions");
        Set<String> mergedDenies = new LinkedHashSet<>();
        JsonNode existingDeny = permissions.get("deny");
        if (existingDeny != null && existingDeny.isArray()) {
            for (JsonNode item : existingDeny) {
                String value = item.asText("").trim();
                if (!value.isEmpty()) {
                    mergedDenies.add(value);
                }
            }
        }
        for (String shellPattern : policy.deniedShellPatterns()) {
            mergedDenies.add("run_shell_command(" + shellPattern + ")");
        }
        for (Path deniedPath : policy.deniedPaths()) {
            String normalized = deniedPath.toString().replace('\\', '/');
            mergedDenies.add("read_file(" + normalized + "/**)");
            mergedDenies.add("list_directory(" + normalized + "/**)");
        }
        mergedDenies.addAll(config.extraDeniedPermissions());

        ArrayNode deny = mapper.createArrayNode();
        mergedDenies.forEach(deny::add);
        permissions.set("deny", deny);

        mapper.writeValue(settingsFile.toFile(), root);
        return root;
    }

    private ObjectNode readSettingsOrEmpty(Path settingsFile) throws IOException {
        if (!Files.isRegularFile(settingsFile)) {
            return mapper.createObjectNode();
        }
        JsonNode parsed = mapper.readTree(settingsFile.toFile());
        return parsed instanceof ObjectNode obj ? obj : mapper.createObjectNode();
    }
}
