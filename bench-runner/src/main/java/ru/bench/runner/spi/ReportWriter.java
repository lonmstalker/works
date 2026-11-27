package ru.bench.runner.spi;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import ru.bench.runner.model.CaseRun;

/**
 * Точка расширения #4: генератор итогового отчёта (HTML, JSON, Markdown, дашборд).
 */
public interface ReportWriter {

    void write(List<CaseRun> results, Path outputDir) throws IOException;
}
