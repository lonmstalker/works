package ru.bench.runner.report;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import ru.bench.runner.model.CaseRun;
import ru.bench.runner.spi.ReportWriter;

/**
 * Пишет summary.json по всей пачке и result.json внутри каталога каждого кейса.
 */
public final class JsonReportWriter implements ReportWriter {

    private final ObjectMapper mapper = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .enable(SerializationFeature.INDENT_OUTPUT);

    @Override
    public void write(List<CaseRun> results, Path outputDir) throws IOException {
        Files.createDirectories(outputDir);
        mapper.writeValue(outputDir.resolve("summary.json").toFile(), results);
        for (CaseRun run : results) {
            Files.createDirectories(run.artifactsDir());
            mapper.writeValue(run.artifactsDir().resolve("result.json").toFile(), run);
        }
    }
}
