package ru.bench.runner.provider;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.Test;
import ru.bench.runner.model.TraceEvent;
import ru.bench.runner.trace.SecretScrubber;

final class QwenStreamJsonParserTest {

    private final QwenStreamJsonParser parser = new QwenStreamJsonParser();
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void extractsThinkingToolCallAndToolResultEvents() {
        String assistantLine = """
                {"type":"assistant","message":{"reasoning_content":"Думаю о лимите возврата","content":[
                  {"type":"tool_use","id":"t-1","name":"mcp__jira__get_issue","input":{"key":"PAY-42"}},
                  {"type":"text","text":"Иду читать тикет"}
                ]}}""";

        List<QwenStreamJsonParser.ParsedEvent> events = parser.parseLine(assistantLine);

        assertEquals(3, events.size());
        assertEquals(TraceEvent.Kind.THINKING_SUMMARY, events.get(0).kind());
        assertEquals(TraceEvent.Kind.TOOL_CALL, events.get(1).kind());
        assertEquals("t-1", events.get(1).callId());
        assertEquals(TraceEvent.Kind.MESSAGE, events.get(2).kind());

        String resultLine = """
                {"type":"user","message":{"content":[
                  {"type":"tool_result","tool_use_id":"t-1","content":"OK"}
                ]}}""";
        List<QwenStreamJsonParser.ParsedEvent> results = parser.parseLine(resultLine);
        assertEquals(1, results.size());
        assertEquals(TraceEvent.Kind.TOOL_RESULT, results.getFirst().kind());
        assertEquals("t-1", results.getFirst().callId());
    }

    @Test
    void scrubsBearerApiKeyNestedJsonAndEnvAssignmentsWithoutBreakingJson() throws Exception {
        String raw = "{\"authorization\":\"Bearer eyJhbGciOiJIUzI1NiJ9.secret\","
                + "\"api_key\":\"sk-123456789\","
                + "\"content\":\"{\\\"token\\\":\\\"nested-secret-42\\\"}\","
                + "\"stderr\":\"failed with JIRA_TOKEN=jira-secret-val\"}";
        String clean = SecretScrubber.scrub(raw);

        assertFalse(clean.contains("eyJhbGciOiJIUzI1NiJ9"));
        assertFalse(clean.contains("sk-123456789"));
        assertFalse(clean.contains("nested-secret-42"));
        assertFalse(clean.contains("jira-secret-val"));
        assertTrue(clean.contains("***REDACTED***"));

        // Проверяем, что экранирование во вложенной JSON-строке не сломало синтаксис JSON.
        JsonNode outer = mapper.readTree(clean);
        JsonNode nested = mapper.readTree(outer.path("content").asText());
        assertEquals("***REDACTED***", nested.path("token").asText());
    }
}
