package ru.bench.runner.spi;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import org.jspecify.annotations.Nullable;
import ru.bench.contract.SuiteSpec;

/**
 * Точка расширения подготовки тестового набора (любого: unit, shift-left, integration, JSON-сценарии).
 * Отвечает за скрытие тестов от агента (если они присутствуют в baseCommit) и подготовку/включение перед прогоном.
 */
public interface TestSuitePreparer {

    String id();

    /**
     * Скрывает тестовые файлы набора из дерева агента ДО создания однокоммитного git.
     */
    void hideFromAgent(
            Path agentRepoTree,
            SuiteSpec suite,
            @Nullable Path assetsDir,
            List<String> resolvedHidePaths) throws IOException;

    /**
     * Подготавливает/включает тесты набора в рабочем дереве оценки (например, переключает флаг в JSON или накатывает overlay).
     */
    void prepareForRun(Path evalTree, SuiteSpec suite, @Nullable Path assetsDir) throws IOException;
}
