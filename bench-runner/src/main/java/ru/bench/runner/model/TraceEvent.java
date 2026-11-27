package ru.bench.runner.model;

import java.time.Instant;
import org.jspecify.annotations.Nullable;

/**
 * Одно нормализованное событие работы агента (размышление, вызов тула, результат, сообщение).
 */
public record TraceEvent(
        long seq,
        Instant time,
        String source,
        Kind kind,
        @Nullable String callId,
        String payloadJson) {

    public enum Kind {
        MESSAGE,
        THINKING_SUMMARY,
        TOOL_CALL,
        TOOL_RESULT,
        ERROR
    }
}
