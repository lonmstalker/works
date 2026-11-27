package ru.bench.runner.model;

import java.nio.file.Path;
import java.util.List;

/**
 * Провайдер-независимая политика песочницы.
 * Каждый AgentProvider переводит её в свой формат конфига и пермишшнов.
 */
public record SandboxPolicy(List<Path> deniedPaths, List<String> deniedShellPatterns) {

    public SandboxPolicy {
        deniedPaths = List.copyOf(deniedPaths);
        deniedShellPatterns = List.copyOf(deniedShellPatterns);
    }
}
