package ru.bench.runner.core;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import ru.bench.contract.CaseSpec;
import ru.bench.contract.ExpectedRed;
import ru.bench.contract.SuiteSpec;
import ru.bench.contract.TestId;
import ru.bench.runner.model.SuiteRun;
import ru.bench.runner.model.TestRow;

final class BaselineValidatorTest {

    private final BaselineValidator validator = new BaselineValidator();

    @Test
    void returnsConfirmedRedTestIdsEvenWhenShiftLeftExpectedListIsEmpty() {
        TestId target = new TestId(".", "surefire", "ru.demo.ShiftLeft#fails");
        CaseSpec spec = new CaseSpec(
                1,
                "PAY-42",
                "payments",
                "abc123",
                null,
                "files",
                List.of("src/main/**"),
                10,
                new SuiteSpec(null, null, List.of("test"), null, List.of()),
                null,
                List.of(new ExpectedRed(target, "AssertionFailedError", "LIMIT")));

        SuiteRun preflight = new SuiteRun(
                SuiteRun.Phase.PREFLIGHT_SHIFT_LEFT,
                SuiteRun.Status.TESTS_FAILED,
                1,
                100L,
                List.of(new TestRow(
                        target,
                        target.scenario(),
                        TestRow.Status.FAILED,
                        0.1,
                        List.of(new TestRow.Attempt(TestRow.Status.FAILED, "AssertionFailedError", "LIMIT exceeded", null)))),
                Path.of("maven-preflight.log"),
                null);

        BaselineValidator.ValidationResult result = validator.validate(spec, preflight);

        assertEquals(BaselineValidator.Decision.PROCEED_TO_AGENT, result.decision());
        assertEquals(List.of(target), result.confirmedRedTests());
        assertEquals(List.of(target), result.requiredAfterAgentTests());
    }

    @Test
    void rejectsUnexpectedRuntimeErrorOnPreflightAndPreservesAllBaselineTests() {
        TestId redA = new TestId(".", "surefire", "ru.demo.ShiftLeft#redA");
        TestId greenB = new TestId(".", "surefire", "ru.demo.ShiftLeft#greenB");
        CaseSpec spec = new CaseSpec(
                1,
                "PAY-43",
                "payments",
                "abc123",
                null,
                "files",
                List.of("src/main/**"),
                10,
                new SuiteSpec(null, null, List.of("test"), null, List.of()),
                null,
                List.of());

        SuiteRun infraFailure = new SuiteRun(
                SuiteRun.Phase.PREFLIGHT_SHIFT_LEFT,
                SuiteRun.Status.TESTS_FAILED,
                1,
                50L,
                List.of(new TestRow(
                        redA,
                        redA.scenario(),
                        TestRow.Status.ERROR,
                        0.1,
                        List.of(new TestRow.Attempt(TestRow.Status.ERROR, "java.net.ConnectException", "Connection refused", null)))),
                Path.of("maven-preflight.log"),
                null);
        assertEquals(BaselineValidator.Decision.PREFLIGHT_ERROR, validator.validate(spec, infraFailure).decision());

        SuiteRun validPreflight = new SuiteRun(
                SuiteRun.Phase.PREFLIGHT_SHIFT_LEFT,
                SuiteRun.Status.TESTS_FAILED,
                1,
                50L,
                List.of(
                        new TestRow(
                                redA,
                                redA.scenario(),
                                TestRow.Status.FAILED,
                                0.1,
                                List.of(new TestRow.Attempt(TestRow.Status.FAILED, "AssertionError", "expected 100", null))),
                        new TestRow(
                                greenB,
                                greenB.scenario(),
                                TestRow.Status.PASSED,
                                0.1,
                                List.of(new TestRow.Attempt(TestRow.Status.PASSED, null, null, null)))),
                Path.of("maven-preflight.log"),
                null);
        BaselineValidator.ValidationResult valid = validator.validate(spec, validPreflight);
        assertEquals(BaselineValidator.Decision.PROCEED_TO_AGENT, valid.decision());
        assertEquals(List.of(redA), valid.confirmedRedTests());
        assertEquals(List.of(redA, greenB), valid.requiredAfterAgentTests());
    }
}
