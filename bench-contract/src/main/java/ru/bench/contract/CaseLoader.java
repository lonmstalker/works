package ru.bench.contract;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Строгий загрузчик кейсов /cases/&lt;task&gt;/case.json.
 * Падает сразу на неизвестных полях, дубликатах ключей, дробных int, хвостовом мусоре и неверных путях (Fail Fast).
 */
public final class CaseLoader {

    public static final String CASE_FILE_NAME = "case.json";

    private final ObjectMapper mapper;

    public CaseLoader() {
        this.mapper = new ObjectMapper()
                .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT);
    }

    public LoadedCase load(Path caseDir) throws IOException {
        Path normalizedDir = caseDir.toAbsolutePath().normalize();
        Path caseFile = normalizedDir.resolve(CASE_FILE_NAME);
        if (!Files.isRegularFile(caseFile)) {
            throw new IOException("Не найден файл кейса: " + caseFile);
        }
        CaseSpec raw = mapper.readValue(caseFile.toFile(), CaseSpec.class);
        CaseSpec spec = raw.jiraKey() != null
                ? raw
                : raw.withJiraKey(normalizedDir.getFileName().toString());
        LoadedCase loaded = new LoadedCase(normalizedDir, spec);
        validateAssetsExist(loaded);
        return loaded;
    }

    private static void validateAssetsExist(LoadedCase loaded) throws IOException {
        Path shiftLeftAssets = loaded.shiftLeftAssets();
        if (shiftLeftAssets != null && !Files.isDirectory(shiftLeftAssets)) {
            throw new IOException("Каталог ассетов shift-left не найден или не является директорией: " + shiftLeftAssets);
        }
        Path unitAssets = loaded.unitAssets();
        if (unitAssets != null && !Files.isDirectory(unitAssets)) {
            throw new IOException("Каталог ассетов unit не найден или не является директорией: " + unitAssets);
        }
    }
}
