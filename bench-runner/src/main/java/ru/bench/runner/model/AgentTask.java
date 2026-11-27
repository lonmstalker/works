package ru.bench.runner.model;

import java.nio.file.Path;

/**
 * Рабочий контекст одного запуска агента (без служебных путей cases/ и eval/).
 */
public record AgentTask(
        String jiraKey,
        String prompt,
        Path repo,
        Path home,
        Path temp) {}
