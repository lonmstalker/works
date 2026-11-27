package ru.bench.runner.spi;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.Path;
import org.jspecify.annotations.Nullable;

/**
 * Точка расширения #2: адаптер самописного фреймворка shift-left тестов (включая папки с JSON-сценариями).
 */
public interface ShiftLeftTestAdapter {

    String id();

    /** Убирает shift-left тесты с глаз агента до создания 1-коммитного git. */
    void hide(Path repoTree, @Nullable Path assetsDir, @Nullable JsonNode adapterConfig) throws IOException;

    /** Восстанавливает и включает shift-left тесты для прогона Maven (Preflight и Eval). */
    void enable(Path repoTree, @Nullable Path assetsDir, @Nullable JsonNode adapterConfig) throws IOException;
}
