package ru.bench.runner.config;

import java.nio.file.Path;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Раскрывает пути с тильдой (~) и переменными окружения (${GIGACODE_HOME}) на Windows и Linux.
 * Нужен потому, что Path.of("~/.gigacode") в Java не раскрывает домашний каталог.
 */
public final class PathResolver {

    private static final Pattern ENV_VAR = Pattern.compile("\\$\\{([A-Za-z0-9_]+)}");

    private PathResolver() {}

    public static @Nullable Path resolveOptional(@Nullable String raw, Map<String, String> env, String userHome) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String expanded = expandEnvVars(raw.trim(), env);
        if (expanded.equals("~")) {
            return Path.of(userHome).toAbsolutePath().normalize();
        }
        if (expanded.startsWith("~/") || expanded.startsWith("~\\")) {
            return Path.of(userHome).resolve(expanded.substring(2)).toAbsolutePath().normalize();
        }
        return Path.of(expanded).toAbsolutePath().normalize();
    }

    private static String expandEnvVars(String input, Map<String, String> env) {
        Matcher matcher = ENV_VAR.matcher(input);
        StringBuilder sb = new StringBuilder();
        while (matcher.find()) {
            String key = matcher.group(1);
            String value = findIgnoreCase(env, key);
            if (value == null || value.isBlank()) {
                throw new IllegalArgumentException(
                        "Переменная окружения '" + key + "' в пути '" + input + "' не задана");
            }
            matcher.appendReplacement(sb, Matcher.quoteReplacement(value));
        }
        matcher.appendTail(sb);
        return sb.toString();
    }

    private static @Nullable String findIgnoreCase(Map<String, String> env, String key) {
        String direct = env.get(key);
        if (direct != null) {
            return direct;
        }
        for (Map.Entry<String, String> entry : env.entrySet()) {
            if (entry.getKey().equalsIgnoreCase(key)) {
                return entry.getValue();
            }
        }
        return null;
    }
}
