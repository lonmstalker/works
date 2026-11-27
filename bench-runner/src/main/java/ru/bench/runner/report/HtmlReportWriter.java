package ru.bench.runner.report;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import ru.bench.runner.model.CaseRun;
import ru.bench.runner.spi.ReportWriter;
import ru.bench.runner.trace.SecretScrubber;

/**
 * Генерирует один самодостаточный index.html (открывается двойным кликом с диска, без сети и CDN).
 * Данные встраиваются в JSON-блок с экранированием тегов и рендерятся через textContent (защита от XSS).
 */
public final class HtmlReportWriter implements ReportWriter {

    private static final String TEMPLATE_RESOURCE = "/report/index.html";
    private static final String DATA_PLACEHOLDER = "__BENCH_REPORT_JSON__";

    private record ReportBundle(List<CaseView> cases) {}

    private record CaseView(CaseRun run, List<JsonNode> trace, String patch) {}

    private final ObjectMapper mapper = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    @Override
    public void write(List<CaseRun> results, Path outputDir) throws IOException {
        List<CaseView> views = new ArrayList<>(results.size());
        for (CaseRun run : results) {
            views.add(new CaseView(
                    run,
                    readTraceEvents(run.artifactsDir().resolve("trace.ndjson")),
                    SecretScrubber.scrub(readFileOrEmpty(run.artifactsDir().resolve("agent.patch"), 64_000))));
        }

        String template = loadTemplate();
        String rawJson = mapper.writeValueAsString(new ReportBundle(views));
        String safeJson = escapeForHtmlScript(rawJson);
        String html = template.replace(DATA_PLACEHOLDER, safeJson);

        Files.createDirectories(outputDir);
        Files.writeString(outputDir.resolve("index.html"), html, StandardCharsets.UTF_8);
    }

    private List<JsonNode> readTraceEvents(Path traceFile) throws IOException {
        if (!Files.isRegularFile(traceFile)) {
            return List.of();
        }
        List<JsonNode> events = new ArrayList<>();
        int lineNo = 0;
        for (String line : Files.readAllLines(traceFile, StandardCharsets.UTF_8)) {
            lineNo++;
            if (line.isBlank()) {
                continue;
            }
            try {
                events.add(mapper.readTree(line));
            } catch (IOException corrupted) {
                var warn = mapper.createObjectNode();
                warn.put("seq", lineNo);
                warn.put("kind", "ERROR");
                warn.put("payloadJson", "{\"warning\":\"Повреждённая строка трейса #" + lineNo + "\"}");
                events.add(warn);
            }
        }
        return events;
    }

    private static String readFileOrEmpty(Path file, int maxChars) throws IOException {
        if (!Files.isRegularFile(file)) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        char[] buf = new char[4096];
        boolean truncated = false;
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            int n;
            while ((n = reader.read(buf)) != -1) {
                int remaining = maxChars - sb.length();
                if (remaining <= 0) {
                    truncated = true;
                    break;
                }
                if (n > remaining) {
                    sb.append(buf, 0, remaining);
                    truncated = true;
                    break;
                }
                sb.append(buf, 0, n);
            }
        }
        if (truncated) {
            sb.append("\n... [обрезано до ").append(maxChars).append(" символов]");
        }
        return sb.toString();
    }

    private static String loadTemplate() throws IOException {
        try (InputStream in = HtmlReportWriter.class.getResourceAsStream(TEMPLATE_RESOURCE)) {
            if (in == null) {
                throw new IOException("Не найден ресурс шаблона отчёта: " + TEMPLATE_RESOURCE);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static String escapeForHtmlScript(String json) {
        return json.replace("<", "\\u003c")
                .replace(">", "\\u003e")
                .replace("&", "\\u0026")
                .replace("\u2028", "\\u2028")
                .replace("\u2029", "\\u2029");
    }
}
