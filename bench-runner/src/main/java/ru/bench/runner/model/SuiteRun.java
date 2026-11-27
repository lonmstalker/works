package ru.bench.runner.model;

import java.nio.file.Path;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Результат одной фазы Maven (PREFLIGHT_SHIFT_LEFT / EVAL_SHIFT_LEFT / EVAL_UNIT).
 */
public record SuiteRun(
        Phase phase,
        Status status,
        @Nullable Integer exitCode,
        long durationMs,
        List<TestRow> tests,
        Path mavenLog,
        @Nullable String detail) {

    public enum Phase {
        PREFLIGHT_SHIFT_LEFT,
        EVAL_SHIFT_LEFT,
        EVAL_UNIT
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
