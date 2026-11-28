package ru.bench.runner.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.bench.contract.ReportSource;
import ru.bench.runner.model.TestRow;

final class SurefireXmlParserTest {

    private final SurefireXmlParser parser = new SurefireXmlParser();
    private final ReportSource source =
            new ReportSource("orders", "surefire", SurefireXmlParser.ID, "target/surefire-reports/TEST-*.xml");

    @Test
    void parsesStandardStatusesFlakyContainerErrorAndParameterizedRows(@TempDir Path tempDir) throws IOException {
        Path xml = tempDir.resolve("TEST-OrderTest.xml");
        Files.writeString(xml, """
                <?xml version="1.0" encoding="UTF-8"?>
                <testsuite name="ru.demo.OrderTest" tests="7" failures="1" errors="1" skipped="1">
                  <testcase classname="ru.demo.OrderTest" name="passesNormally()" time="0.012"/>
                  <testcase classname="ru.demo.OrderTest" name="failsAssertion" time="0.020">
                    <failure type="org.opentest4j.AssertionFailedError" message="Expected 200 but got 500">stack-fail</failure>
                  </testcase>
                  <testcase classname="ru.demo.OrderTest" name="flakyCase" time="0.030">
                    <flakyFailure type="java.lang.AssertionError" message="First attempt failed">stack-flaky</flakyFailure>
                  </testcase>
                  <testcase classname="ru.demo.OrderTest" name="skippedCase" time="0.000">
                    <skipped message="disabled"/>
                  </testcase>
                  <testcase classname="ru.demo.OrderTest" name="ru.demo.OrderTest" time="0.001">
                    <error type="java.lang.IllegalStateException" message="BeforeAll boom">stack-container</error>
                  </testcase>
                  <testcase classname="ru.demo.OrderTest" name="paramCase(int)[1]" time="0.005"/>
                  <testcase classname="ru.demo.OrderTest" name="paramCase(int)[2]" time="0.006"/>
                </testsuite>
                """);

        List<TestRow> rows = parser.read(source, xml);

        assertEquals(7, rows.size());
        assertEquals(TestRow.Status.PASSED, rows.get(0).status());
        assertEquals("orders::ru.demo.OrderTest#passesNormally", rows.get(0).id());
        assertEquals(TestRow.Status.FAILED, rows.get(1).status());
        assertEquals("Expected 200 but got 500", rows.get(1).attempts().get(0).message());
        assertEquals(TestRow.Status.FLAKY, rows.get(2).status());
        assertEquals(2, rows.get(2).attempts().size());
        assertEquals(TestRow.Status.SKIPPED, rows.get(3).status());
        assertEquals(TestRow.Status.CONTAINER_ERROR, rows.get(4).status());
        assertEquals("orders::ru.demo.OrderTest#paramCase(int)[1]", rows.get(5).id());
        assertEquals("orders::ru.demo.OrderTest#paramCase(int)[2]", rows.get(6).id());
    }

    @Test
    void blocksXxeDtdPayloads(@TempDir Path tempDir) throws IOException {
        Path xml = tempDir.resolve("TEST-Evil.xml");
        Files.writeString(xml, """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE foo [ <!ENTITY xxe SYSTEM "file:///etc/passwd"> ]>
                <testsuite name="Evil"><testcase classname="Evil" name="&xxe;"/></testsuite>
                """);

        IOException ex = assertThrows(IOException.class, () -> parser.read(source, xml));
        assertTrue(ex.getMessage().contains("Ошибка разбора Surefire XML"));
    }

    @Test
    void disambiguatesDuplicateTestcaseNamesInSameSuite(@TempDir Path tempDir) throws IOException {
        Path xml = tempDir.resolve("TEST-Dup.xml");
        Files.writeString(xml, """
                <?xml version="1.0" encoding="UTF-8"?>
                <testsuite name="ru.demo.DupTest" tests="2">
                  <testcase classname="ru.demo.DupTest" name="sameName" time="0.01"/>
                  <testcase classname="ru.demo.DupTest" name="sameName" time="0.02">
                    <failure type="AssertionError" message="second failed">stack</failure>
                  </testcase>
                </testsuite>
                """);

        var rows = parser.read(source, xml);
        assertEquals(2, rows.size());
        assertEquals("orders::ru.demo.DupTest#sameName", rows.get(0).id());
        assertEquals("orders::ru.demo.DupTest#sameName[#2]", rows.get(1).id());
        assertEquals(TestRow.Status.FAILED, rows.get(1).status());
    }
}
