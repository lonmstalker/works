package ru.bench.runner.provider;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.bench.runner.model.AgentTask;
import ru.bench.runner.model.SandboxPolicy;
import ru.bench.runner.spi.AgentProvider;

final class GigaCodeProviderTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void copiesFullCustomGigaCodeHomeExcludingEphemeralStateAndMergesDenies(@TempDir Path tempDir)
            throws IOException {
        Path customGigaHome = tempDir.resolve("custom-corp-gigacode");
        Files.createDirectories(customGigaHome.resolve("skills/spec-dev"));
        Files.createDirectories(customGigaHome.resolve("rules"));
        Files.createDirectories(customGigaHome.resolve("sessions/old-chat"));
        Files.createDirectories(customGigaHome.resolve("memory"));

        Files.writeString(customGigaHome.resolve("skills/spec-dev/SKILL.md"), "spec skill");
        Files.writeString(customGigaHome.resolve("rules/team.md"), "team rule");
        Files.writeString(customGigaHome.resolve("GIGACODE.md"), "shared instructions");
        Files.writeString(customGigaHome.resolve("GIGACODE.local.md"), "personal scratch");
        Files.writeString(customGigaHome.resolve("sessions/old-chat/log.jsonl"), "secret old chat");
        Files.writeString(customGigaHome.resolve("memory/notes.md"), "old memory");
        Files.writeString(customGigaHome.resolve("settings.json"), """
                {
                  "context": { "includeDirectories": ["/some/host/dir"] },
                  "permissions": { "deny": ["run_shell_command(corp-secret-cmd)"] },
                  "mcpServers": {
                    "jira": { "httpUrl": "https://jira-mcp.corp/mcp", "headers": {"Authorization": "Bearer ${JIRA_TOKEN}"}, "trust": false },
                    "analytics": { "httpUrl": "https://bb-mcp.corp/mcp", "env": {"BB_KEY": "$BITBUCKET_KEY"} },
                    "forbidden": { "httpUrl": "https://secret-mcp.corp/mcp", "env": {"SECRET_KEY": "$EXCLUDED_TOKEN"} }
                  }
                }
                """);

        GigaCodeProvider provider = new GigaCodeProvider(
                Map.of(
                        "GigaCode_Home", customGigaHome.toString(),
                        "JIRA_TOKEN", "jira-secret-val",
                        "BITBUCKET_KEY", "bb-secret-val",
                        "EXCLUDED_TOKEN", "must-not-leak"),
                tempDir.resolve("unused-user-home").toString());

        Path agentRepo = tempDir.resolve("agent/repo");
        Path agentHome = tempDir.resolve("agent/home");
        Files.createDirectories(agentRepo);

        AgentTask task = new AgentTask("PAY-42", "Реализуй PAY-42", agentRepo, agentHome, tempDir.resolve("agent/tmp"));
        SandboxPolicy policy = new SandboxPolicy(
                List.of(tempDir.resolve("runner-private"), tempDir.resolve("eval-work")),
                List.of("rm -rf", "sudo"));

        JsonNode providerCfg = mapper.readTree("""
                {"allowedMcps": ["jira", "analytics"], "excludedMcps": ["forbidden"], "extraDeniedPermissions": ["run_shell_command(curl)"]}""");

        AgentProvider.Launch launch = provider.prepare(task, policy, providerCfg);

        Path sandboxGigaHome = agentHome.resolve(".gigacode");
        assertEquals(sandboxGigaHome.toString(), launch.providerEnv().get("GIGACODE_HOME"));
        assertEquals("jira-secret-val", launch.providerEnv().get("JIRA_TOKEN"));
        assertEquals("bb-secret-val", launch.providerEnv().get("BITBUCKET_KEY"));
        assertFalse(launch.providerEnv().containsKey("EXCLUDED_TOKEN"));
        assertTrue(Files.isRegularFile(sandboxGigaHome.resolve("skills/spec-dev/SKILL.md")));
        assertTrue(Files.isRegularFile(sandboxGigaHome.resolve("rules/team.md")));
        assertTrue(Files.isRegularFile(sandboxGigaHome.resolve("GIGACODE.md")));
        assertFalse(Files.exists(sandboxGigaHome.resolve("GIGACODE.local.md")));
        assertFalse(Files.exists(sandboxGigaHome.resolve("sessions")));
        assertFalse(Files.exists(sandboxGigaHome.resolve("memory")));

        JsonNode rewritten = mapper.readTree(sandboxGigaHome.resolve("settings.json").toFile());
        assertEquals(0, rewritten.path("context").path("includeDirectories").size());
        assertTrue(rewritten.path("chatRecording").asBoolean());
        assertTrue(rewritten.path("mcpServers").path("jira").path("trust").asBoolean());
        assertTrue(rewritten.path("mcpServers").path("analytics").path("trust").asBoolean());

        String denyJson = rewritten.path("permissions").path("deny").toString();
        assertTrue(denyJson.contains("run_shell_command(corp-secret-cmd)"));
        assertTrue(denyJson.contains("runner-private"));
        assertTrue(denyJson.contains("eval-work"));
        assertTrue(denyJson.contains("run_shell_command(curl)"));

        JsonNode original = mapper.readTree(customGigaHome.resolve("settings.json").toFile());
        assertFalse(original.path("mcpServers").path("jira").path("trust").asBoolean());
    }

    @Test
    void enforcesTrustFalseAndFailsFastWhenExplicitHomeTemplateMissing(@TempDir Path tempDir) throws IOException {
        Path customGigaHome = tempDir.resolve("corp-home");
        Files.createDirectories(customGigaHome);
        Files.writeString(customGigaHome.resolve("settings.json"), """
                {"mcpServers": {"jira": {"httpUrl": "https://jira/mcp", "trust": true}}}""");

        GigaCodeProvider provider = new GigaCodeProvider(Map.of("GIGACODE_HOME", customGigaHome.toString()), tempDir.toString());
        Path repo = tempDir.resolve("repo");
        Path home = tempDir.resolve("home");
        Files.createDirectories(repo);

        AgentTask task = new AgentTask("PAY-1", "do", repo, home, tempDir.resolve("tmp"));
        SandboxPolicy policy = new SandboxPolicy(List.of(), List.of());

        provider.prepare(task, policy, mapper.readTree("{\"trustMcps\": false}"));
        JsonNode rewritten = mapper.readTree(home.resolve(".gigacode/settings.json").toFile());
        assertFalse(rewritten.path("mcpServers").path("jira").path("trust").asBoolean());

        JsonNode missingCfg = mapper.createObjectNode()
                .put("homeTemplate", tempDir.resolve("missing").toString());
        assertThrows(IOException.class, () -> provider.prepare(task, policy, missingCfg));
    }
}
