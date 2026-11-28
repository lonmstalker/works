package ru.bench.runner.suite;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;
import org.jspecify.annotations.Nullable;
import ru.bench.contract.SuiteSpec;
import ru.bench.runner.sandbox.FileOps;
import ru.bench.runner.spi.TestSuitePreparer;

/**
 * Универсальный файловый подготовщик тестовых наборов (подходит для unit, shift-left, папок с JSON и overlay).
 *
 * - hideFromAgent(): удаляет resolvedHidePaths (из testPaths / diff base..solution) и при наличии применяет hidden-overlay/.
 * - prepareForRun(): при заданном toggleJsonField включает поле в JSON-файлах внутри testPaths
 *   (не трогая JSON-фикстуры без этого поля), применяет overlay для source=OVERLAY или enabled-overlay/.
 */
public final class FileSuitePreparer implements TestSuitePreparer {

    public static final String ID = "files";

    private final ObjectMapper mapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    @Override
    public String id() {
        return ID;
    }

    @Override
    public void hideFromAgent(
            Path agentRepoTree,
            SuiteSpec suite,
            @Nullable Path assetsDir,
            List<String> resolvedHidePaths) throws IOException {
        boolean hasHiddenOverlay = assetsDir != null && Files.isDirectory(assetsDir.resolve("hidden-overlay"));
        if (suite.source() == SuiteSpec.Source.BASE && resolvedHidePaths.isEmpty() && !hasHiddenOverlay) {
            throw new IllegalArgumentException("Для сьюта '" + suite.name()
                    + "' со source=BASE не определены скрываемые пути (укажите testPaths или solutionCommit с тестами), "
                    + "иначе тесты попадут в git агента");
        }
        for (String rel : resolvedHidePaths) {
            FileOps.deleteRecursively(FileOps.resolveSafe(agentRepoTree, rel));
        }
        if (hasHiddenOverlay && assetsDir != null) {
            FileOps.applyOverlay(assetsDir.resolve("hidden-overlay"), agentRepoTree);
        }
    }

    @Override
    public void prepareForRun(Path evalTree, SuiteSpec suite, @Nullable Path assetsDir) throws IOException {
        if (suite.toggleJsonField() != null) {
            toggleJsonField(evalTree, suite);
        }
        if (assetsDir != null) {
            Path enabledOverlay = assetsDir.resolve("enabled-overlay");
            if (Files.isDirectory(enabledOverlay)) {
                FileOps.applyOverlay(enabledOverlay, evalTree);
            } else if (suite.source() == SuiteSpec.Source.OVERLAY) {
                FileOps.applyOverlay(assetsDir, evalTree);
            }
        }
    }

    private void toggleJsonField(Path evalTree, SuiteSpec suite) throws IOException {
        String fieldPath = suite.toggleJsonField();
        if (fieldPath == null || fieldPath.isBlank()) {
            return;
        }
        if (suite.testPaths().isEmpty()) {
            throw new IllegalArgumentException(
                    "Сьют '" + suite.name() + "' задаёт toggleJsonField, но не указал testPaths");
        }
        JsonNode targetValue = suite.toggleValue() != null
                ? suite.toggleValue()
                : mapper.getNodeFactory().booleanNode(true);
        String suffix = suite.preparerConfig() != null
                ? suite.preparerConfig().path("fileSuffix").asText(".json")
                : ".json";
        String[] segments = fieldPath.split("\\.");

        for (String rel : suite.testPaths()) {
            Path root = FileOps.resolveSafe(evalTree, rel);
            if (!Files.exists(root)) {
                continue;
            }
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    if (!attrs.isSymbolicLink() && file.getFileName().toString().endsWith(suffix)) {
                        updateJsonField(file, segments, targetValue);
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        }
    }

    private void updateJsonField(Path file, String[] segments, JsonNode targetValue) throws IOException {
        JsonNode root = mapper.readTree(file.toFile());
        if (!(root instanceof ObjectNode obj)) {
            return;
        }
        ObjectNode cursor = obj;
        for (int i = 0; i < segments.length - 1; i++) {
            JsonNode next = cursor.get(segments[i]);
            if (next instanceof ObjectNode nextObj) {
                cursor = nextObj;
            } else {
                return;
            }
        }
        String leaf = segments[segments.length - 1];
        if (!cursor.has(leaf)) {
            return;
        }
        cursor.set(leaf, targetValue.deepCopy());
        mapper.writeValue(file.toFile(), obj);
    }
}
