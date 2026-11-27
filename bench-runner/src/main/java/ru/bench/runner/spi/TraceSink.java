package ru.bench.runner.spi;

import java.io.IOException;
import java.time.Instant;
import org.jspecify.annotations.Nullable;
import ru.bench.runner.model.TraceEvent;

/**
 * Точка расширения #5: потокобезопасный приёмник событий трассировки (мышление, тулы, ответы).
 */
public interface TraceSink extends AutoCloseable {

    void append(Instant time, String source, TraceEvent.Kind kind, @Nullable String callId, String payloadJson)
            throws IOException;

    @Override
    void close() throws IOException;
}
