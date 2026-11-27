package ru.bench.runner.core;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import ru.bench.contract.CaseSpec;
import ru.bench.contract.ExpectedRed;
import ru.bench.contract.TestId;
import ru.bench.runner.model.SuiteRun;
import ru.bench.runner.model.TestRow;

/**
 * Проверяет результат Preflight (shift-left ДО агента):
 * без бизнес-логики целевые shift-left тесты обязаны реально запуститься и предметно упасть.
 * Возвращает список подтверждённых красных и всех наблюдавшихся на baseline TestId,
 * чтобы после агента ни один тест не мог бесследно исчезнуть.
 */
public final class BaselineValidator {

    public enum Decision {
        PROCEED_TO_AGENT,
        SKIP_NOT_RED,
        PREFLIGHT_ERROR
    }

    public record ValidationResult(
            Decision decision,
            String reason,
            List<TestId> confirmedRedTests,
            List<TestId> requiredAfterAgentTests) {
        public ValidationResult {
            confirmedRedTests = List.copyOf(confirmedRedTests);
            requiredAfterAgentTests = List.copyOf(requiredAfterAgentTests);
        }
    }

    public ValidationResult validate(CaseSpec spec, SuiteRun preflight) {
        if (preflight.status() == SuiteRun.Status.TEST_COMPILE_ERROR
                || preflight.status() == SuiteRun.Status.BUILD_ERROR
                || preflight.status() == SuiteRun.Status.REPORT_ERROR
                || preflight.status() == SuiteRun.Status.TIMEOUT) {
            return new ValidationResult(
                    Decision.PREFLIGHT_ERROR,
                    "Preflight завершился сбоем (" + preflight.status() + "): " + preflight.detail(),
                    List.of(),
                    List.of());
        }
        if (preflight.status() == SuiteRun.Status.NO_TESTS) {
            return new ValidationResult(
                    Decision.SKIP_NOT_RED,
                    "Preflight не запустил ни одного shift-left теста — проверять нечего",
                    List.of(),
                    List.of());
        }

        List<ExpectedRed> requiredReds = resolveRequiredReds(spec);
        if (requiredReds.isEmpty()) {
            Set<TestId> observedReds = new LinkedHashSet<>();
            boolean sawInfraOrRuntimeError = false;
            for (TestRow row : preflight.tests()) {
                if (row.status() == TestRow.Status.FAILED) {
                    observedReds.add(row.id());
                } else if (row.status() == TestRow.Status.ERROR || row.status() == TestRow.Status.CONTAINER_ERROR) {
                    sawInfraOrRuntimeError = true;
                }
            }
            if (!observedReds.isEmpty()) {
                return new ValidationResult(
                        Decision.PROCEED_TO_AGENT,
                        "Обнаружены красные shift-left тесты на базе (" + observedReds.size() + ")",
                        List.copyOf(observedReds),
                        collectRequiredAfterAgentTests(preflight, observedReds));
            }
            if (sawInfraOrRuntimeError) {
                return new ValidationResult(
                        Decision.PREFLIGHT_ERROR,
                        "Preflight упал с ошибкой выполнения (ERROR) без явного baselineRed — проверьте окружение или задайте errorType/messageContains",
                        List.of(),
                        List.of());
            }
            return new ValidationResult(
                    Decision.SKIP_NOT_RED,
                    "Все shift-left тесты уже зелёные на базовом коммите",
                    List.of(),
                    List.of());
        }

        Set<TestId> confirmed = new LinkedHashSet<>();
        for (ExpectedRed expectedRed : requiredReds) {
            List<TestRow> matched = preflight.tests().stream()
                    .filter(row -> row.id().equals(expectedRed.test()))
                    .toList();
            if (matched.isEmpty()) {
                return new ValidationResult(
                        Decision.SKIP_NOT_RED,
                        "Целевой shift-left тест не найден в отчёте Preflight: " + expectedRed.test().scenario(),
                        List.of(),
                        List.of());
            }
            if (matched.stream().anyMatch(r -> r.status() == TestRow.Status.CONTAINER_ERROR)) {
                return new ValidationResult(
                        Decision.PREFLIGHT_ERROR,
                        "Ошибка контейнера/@BeforeAll вместо предметного падения: " + expectedRed.test().scenario(),
                        List.of(),
                        List.of());
            }
            boolean hasExplicitMatcher = expectedRed.errorType() != null || expectedRed.messageContains() != null;
            if (!hasExplicitMatcher && matched.stream().anyMatch(r -> r.status() == TestRow.Status.ERROR)
                    && matched.stream().noneMatch(r -> r.status() == TestRow.Status.FAILED)) {
                return new ValidationResult(
                        Decision.PREFLIGHT_ERROR,
                        "Ошибка выполнения (ERROR) вместо assertion на Preflight: " + expectedRed.test().scenario()
                                + " — укажите errorType/messageContains явно или проверьте окружение",
                        List.of(),
                        List.of());
            }
            if (matched.stream().noneMatch(row -> matchesExpectedRed(row, expectedRed))) {
                return new ValidationResult(
                        Decision.SKIP_NOT_RED,
                        "Целевой тест " + expectedRed.test().scenario()
                                + " не упал по ожидаемой причине (факт: " + matched.getFirst().status() + ")",
                        List.of(),
                        List.of());
            }
            confirmed.add(expectedRed.test());
        }
        return new ValidationResult(
                Decision.PROCEED_TO_AGENT,
                "Все " + confirmed.size() + " целевых shift-left тестов подтверждённо красные на базе",
                List.copyOf(confirmed),
                collectRequiredAfterAgentTests(preflight, confirmed));
    }

    private static List<TestId> collectRequiredAfterAgentTests(SuiteRun preflight, Set<TestId> confirmed) {
        Set<TestId> required = new LinkedHashSet<>(confirmed);
        for (TestRow row : preflight.tests()) {
            if (row.status() != TestRow.Status.SKIPPED && row.status() != TestRow.Status.NOT_RUN) {
                required.add(row.id());
            }
        }
        return List.copyOf(required);
    }

    private static List<ExpectedRed> resolveRequiredReds(CaseSpec spec) {
        if (!spec.baselineRed().isEmpty()) {
            return spec.baselineRed();
        }
        if (spec.shiftLeft() == null || spec.shiftLeft().expected().isEmpty()) {
            return List.of();
        }
        List<ExpectedRed> inferred = new ArrayList<>();
        for (TestId id : spec.shiftLeft().expected()) {
            inferred.add(new ExpectedRed(id, null, null));
        }
        return inferred;
    }

    private static boolean matchesExpectedRed(TestRow row, ExpectedRed expected) {
        boolean hasExplicitMatcher = expected.errorType() != null || expected.messageContains() != null;
        if (!hasExplicitMatcher) {
            return row.status() == TestRow.Status.FAILED;
        }
        if (row.status() != TestRow.Status.FAILED && row.status() != TestRow.Status.ERROR) {
            return false;
        }
        for (TestRow.Attempt attempt : row.attempts()) {
            boolean typeOk = expected.errorType() == null
                    || (attempt.errorType() != null && attempt.errorType().contains(expected.errorType()));
            boolean msgOk = expected.messageContains() == null
                    || (attempt.message() != null && attempt.message().contains(expected.messageContains()))
                    || (attempt.stack() != null && attempt.stack().contains(expected.messageContains()));
            if (typeOk && msgOk) {
                return true;
            }
        }
        return false;
    }
}
