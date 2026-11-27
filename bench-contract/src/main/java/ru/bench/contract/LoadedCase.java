package ru.bench.contract;

import java.nio.file.Path;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Разобранный кейс, привязанный к своему каталогу /cases/&lt;task&gt;/.
 */
public record LoadedCase(Path caseDir, CaseSpec spec) {

    public LoadedCase {
        caseDir = Objects.requireNonNull(caseDir, "caseDir не должен быть null")
                .toAbsolutePath()
                .normalize();
        Objects.requireNonNull(spec, "spec не должен быть null");
    }

    public @Nullable Path shiftLeftAssets() {
        if (spec.shiftLeft() == null || spec.shiftLeft().assetsDir() == null) {
            return null;
        }
        return resolveInsideCase(spec.shiftLeft().assetsDir());
    }

    public @Nullable Path unitAssets() {
        if (spec.unit() == null || spec.unit().assetsDir() == null) {
            return null;
        }
        return resolveInsideCase(spec.unit().assetsDir());
    }

    private Path resolveInsideCase(String relative) {
        Path resolved = caseDir.resolve(relative).normalize();
        if (!resolved.startsWith(caseDir)) {
            throw new IllegalArgumentException("Путь выходит за пределы каталога кейса: " + relative);
        }
        return resolved;
    }
}
