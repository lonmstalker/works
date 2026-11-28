package ru.bench.runner.core;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import ru.bench.contract.ExpectedRed;
import ru.bench.contract.SuiteSpec;
import ru.bench.runner.model.SuiteRun;
import ru.bench.runner.model.TestRow;

final class BaselineValidatorTest {

    private final BaselineValidator validator = new BaselineValidator();

    @Test
    void returnsConfirmedRedTestIdsEvenWhenSuiteExpectedListIsEmpty() {
        String target = "ru.demo.AnyTest#fails";
        SuiteSpec suite = new SuiteSpec(
                "acceptance",
                SuiteSpec.Source.BASE,
                true,
                List.of("src/test/java/ru/demo/AnyTest.java"),
                null,
                null,
                null,
                "files",
                null,
                List.of("test"),
                null,
                List.of(),
                List.of(new ExpectedRed(target, "AssertionFailedError", "LIMIT")));

        SuiteRun preflight = new SuiteRun(
                suite.name(),
                SuiteRun.Stage.PREFLIGHT,
                SuiteRun.Status.TESTS_FAILED,
                1,
                100L,
                List.of(new TestRow(
                        target,
                        target,
                        TestRow.Status.FAILED,
                        0.1,
                        List.of(new TestRow.Attempt(TestRow.Status.FAILED, "AssertionFailedError", "LIMIT exceeded", null)))),
                Path.of("maven-preflight.log"),
                null);

        BaselineValidator.ValidationResult result = validator.validate(suite, preflight);

        assertEquals(BaselineValidator.Decision.PROCEED_TO_AGENT, result.decision());
        assertEquals(List.of(target), result.confirmedRedTests());
        assertEquals(List.of(target), result.requiredAfterAgentTests());
    }

    @Test
    void rejectsUnexpectedRuntimeErrorOnPreflightAndPreservesAllBaselineTests() {
        String redA = "ru.demo.UnitOrE2e#redA";
        String greenB = "ru.demo.UnitOrE2e#greenB";
        SuiteSpec suite = new SuiteSpec(
                "unit",
                SuiteSpec.Source.BASE,
                true,
                List.of("src/test/java/ru/demo/UnitOrE2e.java"),
                null,
                null,
                null,
                "files",
                null,
                List.of("test"),
                null,
                List.of(),
                List.of());

        SuiteRun infraFailure = new SuiteRun(
                suite.name(),
                SuiteRun.Stage.PREFLIGHT,
                SuiteRun.Status.TESTS_FAILED,
                1,
                50L,
                List.of(new TestRow(
                        redA,
                        redA,
                        TestRow.Status.ERROR,
                        0.1,
                        List.of(new TestRow.Attempt(TestRow.Status.ERROR, "java.net.ConnectException", "Connection refused", null)))),
                Path.of("maven-preflight.log"),
                null);
        assertEquals(BaselineValidator.Decision.PREFLIGHT_ERROR, validator.validate(suite, infraFailure).decision());

        SuiteRun validPreflight = new SuiteRun(
                suite.name(),
                SuiteRun.Stage.PREFLIGHT,
                SuiteRun.Status.TESTS_FAILED,
                1,
                50L,
                List.of(
                        new TestRow(
                                redA,
                                redA,
                                TestRow.Status.FAILED,
                                0.1,
                                List.of(new TestRow.Attempt(TestRow.Status.FAILED, "AssertionError", "expected 100", null))),
                        new TestRow(
                                greenB,
                                greenB,
                                TestRow.Status.PASSED,
                                0.1,
                                List.of(new TestRow.Attempt(TestRow.Status.PASSED, null, null, null)))),
                Path.of("maven-preflight.log"),
                null);
        BaselineValidator.ValidationResult valid = validator.validate(suite, validPreflight);
        assertEquals(BaselineValidator.Decision.PROCEED_TO_AGENT, valid.decision());
        assertEquals(List.of(redA), valid.confirmedRedTests());
        assertEquals(List.of(redA, greenB), valid.requiredAfterAgentTests());
    }
}
