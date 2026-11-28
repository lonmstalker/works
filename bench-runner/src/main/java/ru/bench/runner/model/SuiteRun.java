package ru.bench.runner.model;

import java.nio.file.Path;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Результат запуска одного тестового набора Maven на фазе Preflight, Eval или Validate.
 */
public record SuiteRun(
        String suiteName,
        Stage stage,
        Status status,
        @Nullable Integer exitCode,
        long durationMs,
        List<TestRow> tests,
        Path mavenLog,
        @Nullable String detail) {

    public enum Stage {
        PREFLIGHT,
        EVAL,
        VALIDATE_SOLUTION
    }

    public enum Status {
        PASSED,
        TESTS_FAILED,
        NO_TESTS,
        INCOMPLETE,
        TEST_COMPILE_ERROR,
        BUILD_ERROR,
        REPORT_ERROR,
        TIMEOUT
    }

    public SuiteRun {
        tests = List.copyOf(tests);
    }
}
