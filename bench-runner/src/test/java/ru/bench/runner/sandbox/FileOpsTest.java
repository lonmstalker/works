package ru.bench.runner.sandbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class FileOpsTest {

    @Test
    void syncsOnlyAllowedSolutionPathsAndIgnoresPom(@TempDir Path tempDir) throws IOException {
        Path base = tempDir.resolve("base");
        Path candidate = tempDir.resolve("candidate");
        Path eval = tempDir.resolve("eval");

        Files.createDirectories(base.resolve("src/main/java"));
        Files.writeString(base.resolve("pom.xml"), "<project>trusted</project>");
        Files.writeString(base.resolve("src/main/java/Keep.java"), "old");
        Files.writeString(base.resolve("src/main/java/RemoveMe.java"), "gone");

        FileOps.copyTree(base, candidate, Set.of());
        FileOps.copyTree(base, eval, Set.of());

        // Кандидат правит Keep.java, удаляет RemoveMe.java, добавляет New.java и пытается испортить pom.xml.
        Files.writeString(candidate.resolve("src/main/java/Keep.java"), "updated");
        Files.delete(candidate.resolve("src/main/java/RemoveMe.java"));
        Files.writeString(candidate.resolve("src/main/java/New.java"), "created");
        Files.writeString(candidate.resolve("pom.xml"), "<project>HACKED</project>");

        // Проверяем и **/src/main/** на корневом пути (0 уровней).
        FileOps.syncAllowedSolutionChanges(base, candidate, eval, List.of("**/src/main/**"));

        assertEquals("updated", Files.readString(eval.resolve("src/main/java/Keep.java")));
        assertEquals("created", Files.readString(eval.resolve("src/main/java/New.java")));
        assertFalse(Files.exists(eval.resolve("src/main/java/RemoveMe.java")));
        assertEquals("<project>trusted</project>", Files.readString(eval.resolve("pom.xml")));
    }

    @Test
    void ignoresSymlinksDuringSyncAndDelete(@TempDir Path tempDir) throws IOException {
        Path base = tempDir.resolve("base");
        Path candidate = tempDir.resolve("candidate");
        Path eval = tempDir.resolve("eval");
        Path hostSecret = tempDir.resolve("secret.txt");
        Files.writeString(hostSecret, "TOP_SECRET");

        Files.createDirectories(base.resolve("src/main/java"));
        FileOps.copyTree(base, candidate, Set.of());
        FileOps.copyTree(base, eval, Set.of());

        try {
            Files.createSymbolicLink(candidate.resolve("src/main/java/Leak.java"), hostSecret);
        } catch (IOException | UnsupportedOperationException noSymlinkPriv) {
            Assumptions.assumeTrue(false, "ОС не даёт создавать симлинки без привилегии разработчика");
        }

        FileOps.syncAllowedSolutionChanges(base, candidate, eval, List.of("src/main/**"));
        assertFalse(Files.exists(eval.resolve("src/main/java/Leak.java")));

        FileOps.deleteRecursively(candidate);
        assertTrue(Files.exists(hostSecret));
    }

    @Test
    void appliesOnlyDeltaRelativeToPublicBaseWithoutOverwritingUnchangedFiles(@TempDir Path tempDir) throws IOException {
        Path rawBase = tempDir.resolve("raw-base");
        Path publicBase = tempDir.resolve("public-base");
        Path candidate = tempDir.resolve("candidate");
        Files.createDirectories(rawBase.resolve("src/main/resources"));
        Files.createDirectories(publicBase.resolve("src/main/resources"));

        // В rawBase (eval) лежит исходный ресурс, в publicBase (агент) он был подменён hidden-overlay.
        Files.writeString(rawBase.resolve("src/main/resources/app.yaml"), "original: true");
        Files.writeString(publicBase.resolve("src/main/resources/app.yaml"), "hidden-for-agent: true");
        FileOps.copyTree(publicBase, candidate, Set.of());

        // Бездействующий агент ничего не менял — исходный файл в rawBase должен остаться нетронутым.
        FileOps.syncAllowedSolutionChanges(publicBase, candidate, rawBase, List.of("src/main/**"));
        assertEquals("original: true", Files.readString(rawBase.resolve("src/main/resources/app.yaml")));
    }
}
