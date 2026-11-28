package ru.bench.contract;

/**
 * Описание источника отчётов тестов для конкретного модуля и плагина Maven.
 */
public record ReportSource(String module, String execution, String parser, String glob) {

    public static final ReportSource DEFAULT_SUREFIRE = new ReportSource(
            ".", "surefire", "surefire-xml", "**/target/surefire-reports/TEST-*.xml");
    public static final ReportSource DEFAULT_FAILSAFE = new ReportSource(
            ".", "failsafe", "surefire-xml", "**/target/failsafe-reports/TEST-*.xml");

    public ReportSource {
        module = Strings.defaultIfBlank(module, ".").replace('\\', '/');
        execution = Strings.defaultIfBlank(execution, "surefire");
        parser = Strings.defaultIfBlank(parser, "surefire-xml");
        glob = Strings.requireNonBlank(glob, "glob").replace('\\', '/');
    }
}
