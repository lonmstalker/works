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
    void syncsAllCandidateChangesIncludingPomAndMigrationsAndRestoresTrustedTests(@TempDir Path tempDir)
            throws IOException {
        Path rawBase = tempDir.resolve("raw-base");
        Path publicBase = tempDir.resolve("public-base");
        Path candidate = tempDir.resolve("candidate");
        Path eval = tempDir.resolve("eval");

        Files.createDirectories(rawBase.resolve("src/main/java"));
        Files.createDirectories(rawBase.resolve("src/test/java"));
        Files.writeString(rawBase.resolve("pom.xml"), "<project>base</project>");
        Files.writeString(rawBase.resolve("src/main/java/Keep.java"), "old");
        Files.writeString(rawBase.resolve("src/main/java/RemoveMe.java"), "gone");
        Files.writeString(rawBase.resolve("src/test/java/ProtectedTest.java"), "TRUSTED_TEST");

        FileOps.copyTree(rawBase, publicBase, Set.of());
        Files.delete(publicBase.resolve("src/test/java/ProtectedTest.java"));
        FileOps.copyTree(publicBase, candidate, Set.of());
        FileOps.copyTree(rawBase, eval, Set.of());

        // Агент правит код, добавляет зависимость в pom.xml, миграцию БД, удаляет старый файл
        // и пытается подделать тестовый файл.
        Files.writeString(candidate.resolve("src/main/java/Keep.java"), "updated");
        Files.delete(candidate.resolve("src/main/java/RemoveMe.java"));
        Files.writeString(candidate.resolve("pom.xml"), "<project>with-new-dep</project>");
        Files.createDirectories(candidate.resolve("db/changelog"));
        Files.writeString(candidate.resolve("db/changelog/001.sql"), "CREATE TABLE t(id INT);");
        Files.writeString(candidate.resolve("src/test/java/ProtectedTest.java"), "FAKE_GREEN_TEST");

        FileOps.syncAllCandidateChanges(publicBase, candidate, eval);
        FileOps.restoreTrustedPaths(rawBase, eval, List.of("src/test/java/ProtectedTest.java"));

        assertEquals("updated", Files.readString(eval.resolve("src/main/java/Keep.java")));
        assertEquals("<project>with-new-dep</project>", Files.readString(eval.resolve("pom.xml")));
        assertEquals("CREATE TABLE t(id INT);", Files.readString(eval.resolve("db/changelog/001.sql")));
        assertFalse(Files.exists(eval.resolve("src/main/java/RemoveMe.java")));
        assertEquals("TRUSTED_TEST", Files.readString(eval.resolve("src/test/java/ProtectedTest.java")));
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

        FileOps.syncAllCandidateChanges(base, candidate, eval);
        assertFalse(Files.exists(eval.resolve("src/main/java/Leak.java")));

        FileOps.deleteRecursively(candidate);
        assertTrue(Files.exists(hostSecret));
    }
}
