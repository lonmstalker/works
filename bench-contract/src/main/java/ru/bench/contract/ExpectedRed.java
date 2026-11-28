package ru.bench.contract;

import org.jspecify.annotations.Nullable;

/**
 * Ожидаемое падение теста на базовом коммите ДО запуска агента (Preflight).
 * Формат поля test: "ru.demo.FooTest#bar" или "module::ru.demo.FooTest#bar" для многомодульного проекта.
 */
public record ExpectedRed(
        String test,
        @Nullable String errorType,
        @Nullable String messageContains) {

    public ExpectedRed {
        test = Strings.normalizeTestId(test, "baselineRed.test");
        errorType = Strings.normalizeBlank(errorType);
        messageContains = Strings.normalizeBlank(messageContains);
    }
}
