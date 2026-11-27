package ru.bench.runner.spi;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import ru.bench.contract.ReportSource;
import ru.bench.runner.model.TestRow;

/**
 * Точка расширения #3: парсер отчёта о тестах (Surefire/Failsafe XML или формат самописного фреймворка).
 */
public interface TestReportParser {

    String id();

    List<TestRow> read(ReportSource source, Path reportFile) throws IOException;
}
