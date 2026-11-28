package ru.bench.contract;

import org.jspecify.annotations.Nullable;

/**
 * Общие хелперы валидации и нормализации строк для bench-contract и bench-runner.
 */
public final class Strings {

    private Strings() {}

    public static @Nullable String normalizeBlank(@Nullable String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    public static String requireNonBlank(@Nullable String value, String field) {
        String clean = normalizeBlank(value);
        if (clean == null) {
            throw new IllegalArgumentException(field + " не должен быть пустым");
        }
        return clean;
    }

    public static String defaultIfBlank(@Nullable String value, String fallback) {
        String clean = normalizeBlank(value);
        return clean != null ? clean : fallback;
    }

    /**
     * Форматирует строковый ключ теста: "ru.demo.FooTest#bar" для корня или "service::ru.demo.FooTest#bar" для модуля.
     */
    public static String formatTestId(String module, String scenario) {
        String cleanScenario = requireNonBlank(scenario, "scenario");
        String cleanModule = defaultIfBlank(module, ".").replace('\\', '/');
        return ".".equals(cleanModule) ? cleanScenario : cleanModule + "::" + cleanScenario;
    }

    /**
     * Нормализует строковый ключ теста из case.json (убирает избыточный префикс ".::" и обратные слэши в имени модуля).
     */
    public static String normalizeTestId(@Nullable String raw, String field) {
        String clean = requireNonBlank(raw, field);
        int sep = clean.indexOf("::");
        if (sep < 0) {
            return clean;
        }
        String module = defaultIfBlank(clean.substring(0, sep), ".").replace('\\', '/');
        String scenario = requireNonBlank(clean.substring(sep + 2), field + ".scenario");
        return formatTestId(module, scenario);
    }
}
