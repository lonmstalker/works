package ru.bench.runner.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;
import ru.bench.runner.model.TraceEvent;

/**
 * Разбирает строки вывода формата stream-json (Qwen Code CLI / GigaCode CLI)
 * в нормализованные события размышлений, вызовов тулов и сообщений.
 */
public final class QwenStreamJsonParser {

    public record ParsedEvent(TraceEvent.Kind kind, @Nullable String callId, String payloadJson) {}

    private final ObjectMapper mapper = new ObjectMapper();

    public List<ParsedEvent> parseLine(String rawLine) {
        String line = rawLine == null ? "" : rawLine.trim();
        if (line.isEmpty()) {
            return List.of();
        }
        if (!line.startsWith("{")) {
            return List.of(new ParsedEvent(TraceEvent.Kind.MESSAGE, null, wrapText("raw", line)));
        }
        try {
            JsonNode root = mapper.readTree(line);
            return switch (root.path("type").asText("")) {
                case "assistant" -> parseAssistant(root);
                case "user" -> parseUserToolResults(root);
                case "tool_use" -> List.of(parseDirectToolUse(root));
                case "tool_result" -> List.of(parseDirectToolResult(root));
                case "thinking", "reasoning" -> List.of(
                        new ParsedEvent(TraceEvent.Kind.THINKING_SUMMARY, null, wrapText("thinking", extractText(root))));
                case "error" -> List.of(new ParsedEvent(TraceEvent.Kind.ERROR, null, root.toString()));
                case "result" -> List.of(new ParsedEvent(TraceEvent.Kind.MESSAGE, null, root.toString()));
                default -> parseFallbackObject(root);
            };
        } catch (IOException ex) {
            return List.of(new ParsedEvent(TraceEvent.Kind.MESSAGE, null, wrapText("unparsed", line)));
        }
    }

    private List<ParsedEvent> parseAssistant(JsonNode root) {
        List<ParsedEvent> events = new ArrayList<>();
        JsonNode message = root.path("message");

        String reasoning = message.path("reasoning_content").asText("");
        if (!reasoning.isBlank()) {
            events.add(new ParsedEvent(TraceEvent.Kind.THINKING_SUMMARY, null, wrapText("thinking", reasoning)));
        }

        JsonNode content = message.path("content");
        if (content.isArray()) {
            for (JsonNode block : content) {
                switch (block.path("type").asText("")) {
                    case "thinking", "reasoning" -> {
                        String text = block.path("thinking").asText(block.path("text").asText(""));
                        if (!text.isBlank()) {
                            events.add(new ParsedEvent(
                                    TraceEvent.Kind.THINKING_SUMMARY, null, wrapText("thinking", text)));
                        }
                    }
                    case "tool_use" -> events.add(parseDirectToolUse(block));
                    case "text" -> {
                        String text = block.path("text").asText("");
                        if (!text.isBlank()) {
                            events.add(new ParsedEvent(TraceEvent.Kind.MESSAGE, null, wrapText("text", text)));
                        }
                    }
                    default -> events.add(new ParsedEvent(TraceEvent.Kind.MESSAGE, null, block.toString()));
                }
            }
        } else if (content.isTextual() && !content.asText().isBlank()) {
            events.add(new ParsedEvent(TraceEvent.Kind.MESSAGE, null, wrapText("text", content.asText())));
        }
        return events;
    }

    private List<ParsedEvent> parseUserToolResults(JsonNode root) {
        List<ParsedEvent> events = new ArrayList<>();
        JsonNode content = root.path("message").path("content");
        if (content.isArray()) {
            for (JsonNode block : content) {
                if ("tool_result".equals(block.path("type").asText(""))) {
                    events.add(parseDirectToolResult(block));
                }
            }
        }
        return events;
    }

    private ParsedEvent parseDirectToolUse(JsonNode node) {
        ObjectNode payload = mapper.createObjectNode();
        payload.put("tool", node.path("name").asText("unknown"));
        if (node.has("input")) {
            payload.set("input", node.get("input"));
        } else if (node.has("arguments")) {
            payload.set("input", node.get("arguments"));
        }
        return new ParsedEvent(TraceEvent.Kind.TOOL_CALL, textOrNull(node, "id"), payload.toString());
    }

    private ParsedEvent parseDirectToolResult(JsonNode node) {
        String callId = textOrNull(node, "tool_use_id");
        if (callId == null) {
            callId = textOrNull(node, "id");
        }
        ObjectNode payload = mapper.createObjectNode();
        payload.put("isError", node.path("is_error").asBoolean(false));
        if (node.has("content")) {
            payload.set("content", node.get("content"));
        } else if (node.has("output")) {
            payload.set("content", node.get("output"));
        }
        return new ParsedEvent(TraceEvent.Kind.TOOL_RESULT, callId, payload.toString());
    }

    private List<ParsedEvent> parseFallbackObject(JsonNode root) {
        if (root.has("thinking") || root.has("reasoning_content")) {
            return List.of(new ParsedEvent(
                    TraceEvent.Kind.THINKING_SUMMARY, null, wrapText("thinking", extractText(root))));
        }
        if (root.has("tool_name") || root.has("function")) {
            return List.of(new ParsedEvent(TraceEvent.Kind.TOOL_CALL, textOrNull(root, "id"), root.toString()));
        }
        return List.of(new ParsedEvent(TraceEvent.Kind.MESSAGE, null, root.toString()));
    }

    private String extractText(JsonNode node) {
        for (String key : List.of("thinking", "reasoning_content", "text", "content", "message")) {
            if (node.has(key) && node.get(key).isTextual()) {
                return node.get(key).asText();
            }
        }
        return node.toString();
    }

    private String wrapText(String key, String value) {
        ObjectNode obj = mapper.createObjectNode();
        obj.put(key, value);
        return obj.toString();
    }

    private static @Nullable String textOrNull(JsonNode node, String field) {
        if (!node.has(field) || node.get(field).isNull()) {
            return null;
        }
        String text = node.get(field).asText();
        return text.isBlank() ? null : text;
    }
}
