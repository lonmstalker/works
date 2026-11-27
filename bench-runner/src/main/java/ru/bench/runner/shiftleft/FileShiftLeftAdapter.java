package ru.bench.runner.shiftleft;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import ru.bench.runner.sandbox.FileOps;
import ru.bench.runner.spi.ShiftLeftTestAdapter;

/**
 * Универсальный файловый адаптер shift-left тестов (объединяет overlay-файлы и папки с JSON-сценариями).
 *
 * hide():
 * - удаляет пути из adapterConfig.hidePaths / adapterConfig.scenarioPaths и assetsDir/hide-paths.txt;
 * - при наличии применяет assetsDir/hidden-overlay/.
 *
 * enable():
 * - если задан adapterConfig.toggleFieldPath, включает поле в JSON-файлах внутри scenarioPaths
 *   (не трогая JSON-фикстуры, где этого поля нет);
 * - при наличии применяет assetsDir/enabled-overlay/.
 */
public final class FileShiftLeftAdapter implements ShiftLeftTestAdapter {

    public static final String ID = "files";

    private final ObjectMapper mapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    @Override
    public String id() {
        return ID;
    }

    @Override
    public void hide(Path repoTree, @Nullable Path assetsDir, @Nullable JsonNode cfg) throws IOException {
        Set<String> pathsToDelete = new LinkedHashSet<>();
        pathsToDelete.addAll(readPathList(cfg, "hidePaths"));
        pathsToDelete.addAll(readPathList(cfg, "scenarioPaths"));
        if (assetsDir != null) {
            Path hidePathsFile = assetsDir.resolve("hide-paths.txt");
            if (Files.isRegularFile(hidePathsFile)) {
                for (String raw : Files.readAllLines(hidePathsFile, StandardCharsets.UTF_8)) {
                    String trimmed = raw.trim();
                    if (!trimmed.isEmpty() && !trimmed.startsWith("#")) {
                        pathsToDelete.add(trimmed);
                    }
                }
            }
        }
        boolean hasHiddenOverlay = assetsDir != null && Files.isDirectory(assetsDir.resolve("hidden-overlay"));
        boolean hasEnabledOverlay = assetsDir != null && Files.isDirectory(assetsDir.resolve("enabled-overlay"));
        if (pathsToDelete.isEmpty() && !hasHiddenOverlay && !hasEnabledOverlay) {
            throw new IllegalArgumentException(
                    "Для shift-left из базового коммита необходимо указать hidePaths / scenarioPaths или hide-paths.txt, "
                            + "иначе тесты попадут в git агента");
        }
        for (String rel : pathsToDelete) {
            FileOps.deleteRecursively(FileOps.resolveSafe(repoTree, rel));
        }
        if (assetsDir != null) {
            FileOps.applyOverlay(assetsDir.resolve("hidden-overlay"), repoTree);
        }
    }

    @Override
    public void enable(Path repoTree, @Nullable Path assetsDir, @Nullable JsonNode cfg) throws IOException {
        if (cfg != null && cfg.isObject()) {
            toggleJsonFieldIfConfigured(repoTree, cfg);
        }
        if (assetsDir != null) {
            FileOps.applyOverlay(assetsDir.resolve("enabled-overlay"), repoTree);
        }
    }

    private void toggleJsonFieldIfConfigured(Path repoTree, JsonNode cfg) throws IOException {
        String fieldPath = cfg.path("toggleFieldPath").asText("").trim();
        if (fieldPath.isEmpty()) {
            return;
        }
        List<String> scenarioPaths = readPathList(cfg, "scenarioPaths");
        JsonNode enabledValue = cfg.has("enabledValue")
                ? cfg.get("enabledValue")
                : mapper.getNodeFactory().booleanNode(true);
        String suffix = cfg.path("fileSuffix").asText(".json");
        String[] segments = fieldPath.split("\\.");

        for (String rel : scenarioPaths) {
            Path root = FileOps.resolveSafe(repoTree, rel);
            if (!Files.exists(root)) {
                continue;
            }
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    if (!attrs.isSymbolicLink() && file.getFileName().toString().endsWith(suffix)) {
                        updateJsonField(file, segments, enabledValue);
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

    private static List<String> readPathList(@Nullable JsonNode cfg, String field) {
        if (cfg == null || !cfg.isObject() || !cfg.has(field) || cfg.get(field).isNull()) {
            return List.of();
        }
        JsonNode array = cfg.get(field);
        if (!array.isArray()) {
            throw new IllegalArgumentException("adapterConfig." + field + " должен быть JSON-массивом строк");
        }
        List<String> paths = new ArrayList<>();
        for (JsonNode item : array) {
            String value = item.asText("").trim();
            if (!value.isEmpty()) {
                paths.add(value);
            }
        }
        return paths;
    }
}
