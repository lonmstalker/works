package ru.bench.runner.trace;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import org.jspecify.annotations.Nullable;
import ru.bench.runner.model.TraceEvent;
import ru.bench.runner.spi.TraceSink;

/**
 * Потокобезопасная запись событий трейса агента в NDJSON (trace.ndjson) с маскированием секретов.
 */
public final class NdjsonTraceSink implements TraceSink {

    private final BufferedWriter writer;
    private final ObjectMapper mapper;
    private long seq;

    public NdjsonTraceSink(Path outputFile) throws IOException {
        Files.createDirectories(outputFile.getParent());
        this.writer = Files.newBufferedWriter(outputFile, StandardCharsets.UTF_8);
        this.mapper = new ObjectMapper().registerModule(new JavaTimeModule());
    }

    @Override
    public synchronized void append(
            Instant time,
            String source,
            TraceEvent.Kind kind,
            @Nullable String callId,
            String payloadJson) throws IOException {
        TraceEvent event = new TraceEvent(++seq, time, source, kind, callId, SecretScrubber.scrub(payloadJson));
        writer.write(mapper.writeValueAsString(event));
        writer.newLine();
        writer.flush();
    }

    @Override
    public synchronized void close() throws IOException {
        writer.close();
    }
}
