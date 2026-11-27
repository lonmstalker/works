package ru.bench.runner.trace;

import java.util.regex.Pattern;

/**
 * Вырезает токены и заголовки авторизации до записи трейса на диск и в HTML-отчёт
 * (включая вложенные экранированные JSON-строки в ответах инструментов).
 */
public final class SecretScrubber {

    private static final Pattern BEARER = Pattern.compile("(?i)(Bearer\\s+)[A-Za-z0-9._\\-~+/=]{8,}");
    private static final Pattern KEY_VALUE = Pattern.compile(
            "(?i)(\\\\?\"(?:api[_-]?key|token|access[_-]?token|password|secret|authorization)\\\\?\"\\s*:\\s*\\\\?\")([^\"\\\\]+)(\\\\?\")");
    private static final Pattern ENV_ASSIGN = Pattern.compile(
            "(?i)\\b([A-Z0-9_]*(?:TOKEN|SECRET|PASSWORD|PASSWD|API_KEY|APIKEY|PRIVATE_KEY|ACCESS_KEY|AUTH_KEY|BITBUCKET_KEY)\\s*=\\s*)([^\\s\"',;}{\\\\]+)");

    private SecretScrubber() {}

    public static String scrub(String input) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        String step1 = BEARER.matcher(input).replaceAll("$1***REDACTED***");
        String step2 = KEY_VALUE.matcher(step1).replaceAll("$1***REDACTED***$3");
        return ENV_ASSIGN.matcher(step2).replaceAll("$1***REDACTED***");
    }
}
