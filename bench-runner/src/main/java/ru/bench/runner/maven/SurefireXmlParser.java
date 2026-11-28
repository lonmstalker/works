package ru.bench.runner.maven;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.xml.XMLConstants;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import org.jspecify.annotations.Nullable;
import ru.bench.contract.ReportSource;
import ru.bench.contract.Strings;
import ru.bench.runner.model.TestRow;
import ru.bench.runner.spi.TestReportParser;

/**
 * Безопасный StAX-парсер отчётов Maven Surefire и Failsafe (TEST-*.xml).
 */
public final class SurefireXmlParser implements TestReportParser {

    public static final String ID = "surefire-xml";

    private final XMLInputFactory xmlFactory;

    public SurefireXmlParser() {
        this.xmlFactory = XMLInputFactory.newInstance();
        this.xmlFactory.setProperty(XMLInputFactory.SUPPORT_DTD, Boolean.FALSE);
        this.xmlFactory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, Boolean.FALSE);
        try {
            this.xmlFactory.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            this.xmlFactory.setProperty(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        } catch (IllegalArgumentException ignored) {
            // Часть реализаций StAX уже отключает внешний доступ через SUPPORT_DTD=false.
        }
    }

    @Override
    public String id() {
        return ID;
    }

    @Override
    public List<TestRow> read(ReportSource source, Path reportFile) throws IOException {
        List<TestRow> rows = new ArrayList<>();
        try (InputStream in = Files.newInputStream(reportFile)) {
            XMLStreamReader reader = xmlFactory.createXMLStreamReader(in);
            String suiteName = "";
            Map<String, Integer> seenScenarios = new HashMap<>();

            while (reader.hasNext()) {
                int event = reader.next();
                if (event != XMLStreamConstants.START_ELEMENT) {
                    continue;
                }
                String tag = reader.getLocalName();
                if ("testsuite".equals(tag)) {
                    suiteName = nonNull(reader.getAttributeValue(null, "name"));
                } else if ("testcase".equals(tag)) {
                    rows.add(parseTestCase(reader, source, suiteName, seenScenarios));
                }
            }
            reader.close();
        } catch (XMLStreamException ex) {
            throw new IOException("Ошибка разбора Surefire XML: " + reportFile + " — " + ex.getMessage(), ex);
        }
        return rows;
    }

    private TestRow parseTestCase(
            XMLStreamReader reader, ReportSource source, String suiteName, Map<String, Integer> seenScenarios)
            throws XMLStreamException {
        String className = nonNull(reader.getAttributeValue(null, "classname"));
        if (className.isBlank()) {
            className = suiteName.isBlank() ? "unknown" : suiteName;
        }
        String rawName = nonNull(reader.getAttributeValue(null, "name"));
        double durationSec = parseDouble(reader.getAttributeValue(null, "time"));

        boolean isContainerLevel = rawName.isBlank()
                || rawName.equals(className)
                || (!suiteName.isBlank() && rawName.equals(suiteName));
        String baseScenario = isContainerLevel ? className : className + "#" + stripEmptyParens(rawName);
        int occurrence = seenScenarios.merge(baseScenario, 1, Integer::sum);
        String scenario = occurrence == 1 ? baseScenario : baseScenario + "[#" + occurrence + "]";
        String displayName = isContainerLevel
                ? className + " (container)"
                : (occurrence == 1 ? className + "#" + rawName : className + "#" + rawName + " [#" + occurrence + "]");

        TestRow.Status primaryStatus = TestRow.Status.PASSED;
        boolean sawFlaky = false;
        List<TestRow.Attempt> attempts = new ArrayList<>();

        while (reader.hasNext()) {
            int event = reader.next();
            if (event == XMLStreamConstants.END_ELEMENT && "testcase".equals(reader.getLocalName())) {
                break;
            }
            if (event != XMLStreamConstants.START_ELEMENT) {
                continue;
            }
            String child = reader.getLocalName();
            switch (child) {
                case "failure" -> {
                    TestRow.Status st = isContainerLevel ? TestRow.Status.CONTAINER_ERROR : TestRow.Status.FAILED;
                    primaryStatus = st;
                    attempts.add(readFailureElement(reader, child, st));
                }
                case "error" -> {
                    TestRow.Status st = isContainerLevel ? TestRow.Status.CONTAINER_ERROR : TestRow.Status.ERROR;
                    primaryStatus = st;
                    attempts.add(readFailureElement(reader, child, st));
                }
                case "skipped" -> {
                    primaryStatus = TestRow.Status.SKIPPED;
                    String msg = reader.getAttributeValue(null, "message");
                    String body = readElementText(reader, child);
                    attempts.add(new TestRow.Attempt(TestRow.Status.SKIPPED, null, firstNonBlank(msg, body), null));
                }
                case "flakyFailure" -> {
                    sawFlaky = true;
                    attempts.add(readFailureElement(reader, child, TestRow.Status.FAILED));
                }
                case "flakyError" -> {
                    sawFlaky = true;
                    attempts.add(readFailureElement(reader, child, TestRow.Status.ERROR));
                }
                case "rerunFailure" -> attempts.add(readFailureElement(reader, child, TestRow.Status.FAILED));
                case "rerunError" -> attempts.add(readFailureElement(reader, child, TestRow.Status.ERROR));
                default -> readElementText(reader, child);
            }
        }

        if (primaryStatus == TestRow.Status.PASSED && sawFlaky) {
            primaryStatus = TestRow.Status.FLAKY;
        }
        if (attempts.isEmpty()) {
            attempts.add(new TestRow.Attempt(primaryStatus, null, null, null));
        } else if (primaryStatus == TestRow.Status.FLAKY) {
            attempts.add(new TestRow.Attempt(TestRow.Status.PASSED, null, "Прошёл при повторном запуске", null));
        }

        return new TestRow(
                Strings.formatTestId(source.module(), scenario),
                displayName,
                primaryStatus,
                durationSec,
                attempts);
    }

    private TestRow.Attempt readFailureElement(XMLStreamReader reader, String tagName, TestRow.Status status)
            throws XMLStreamException {
        String type = Strings.normalizeBlank(reader.getAttributeValue(null, "type"));
        String message = Strings.normalizeBlank(reader.getAttributeValue(null, "message"));
        String stack = Strings.normalizeBlank(readElementText(reader, tagName));
        if (message == null && stack != null) {
            int nl = stack.indexOf('\n');
            message = nl > 0 ? stack.substring(0, nl).trim() : stack;
        }
        return new TestRow.Attempt(status, type, message, stack);
    }

    private static String readElementText(XMLStreamReader reader, String endTag) throws XMLStreamException {
        StringBuilder sb = new StringBuilder();
        int depth = 1;
        while (reader.hasNext() && depth > 0) {
            int ev = reader.next();
            if (ev == XMLStreamConstants.CHARACTERS || ev == XMLStreamConstants.CDATA) {
                sb.append(reader.getText());
            } else if (ev == XMLStreamConstants.START_ELEMENT) {
                depth++;
            } else if (ev == XMLStreamConstants.END_ELEMENT) {
                depth--;
                if (depth == 0 && endTag.equals(reader.getLocalName())) {
                    break;
                }
            }
        }
        return sb.toString();
    }

    private static String stripEmptyParens(String methodName) {
        return methodName.endsWith("()") ? methodName.substring(0, methodName.length() - 2) : methodName;
    }

    private static double parseDouble(@Nullable String raw) {
        if (raw == null || raw.isBlank()) {
            return 0.0;
        }
        try {
            return Double.parseDouble(raw.trim().replace(",", ""));
        } catch (NumberFormatException ex) {
            return 0.0;
        }
    }

    private static String nonNull(@Nullable String value) {
        return Strings.defaultIfBlank(value, "");
    }

    private static @Nullable String firstNonBlank(@Nullable String a, @Nullable String b) {
        String cleanA = Strings.normalizeBlank(a);
        return cleanA != null ? cleanA : Strings.normalizeBlank(b);
    }
}
