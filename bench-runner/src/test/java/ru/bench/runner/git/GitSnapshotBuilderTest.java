package ru.bench.runner.git;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.bench.runner.sandbox.ProcessExecutor;
import ru.bench.runner.shiftleft.FileShiftLeftAdapter;

final class GitSnapshotBuilderTest {

    private final ProcessExecutor executor = new ProcessExecutor();
    private final GitSnapshotBuilder builder = new GitSnapshotBuilder("git", executor);

    @Test
    void createsCleanSingleCommitGitAndHandlesLocalCommitsAndBinaryUntrackedFiles(@TempDir Path tempDir)
            throws IOException, InterruptedException {
        Path mirror = tempDir.resolve("mirror");
        Files.createDirectories(mirror.resolve("src/main/java"));
        Files.createDirectories(mirror.resolve("src/test/java"));
        Files.createDirectories(mirror.resolve("src/test/resources/shift-left/PAY-1"));

        git(mirror, "init", "-b", "main");
        git(mirror, "config", "user.name", "Tester");
        git(mirror, "config", "user.email", "tester@local");

        Files.writeString(mirror.resolve("src/main/java/App.java"), "class App { int calc() { return 0; } }\n");
        Files.writeString(
                mirror.resolve("src/test/resources/shift-left/PAY-1/scenario.json"),
                "{\"enabled\": false}\n");
        git(mirror, "add", "-A");
        git(mirror, "commit", "-m", "add shift-left before dev");

        Files.writeString(mirror.resolve("README.md"), "service\n");
        git(mirror, "add", "-A");
        git(mirror, "commit", "-m", "base commit");
        String baseCommit = git(mirror, "rev-parse", "HEAD").trim();

        Files.writeString(mirror.resolve("src/main/java/App.java"), "class App { int calc() { return 42; } }\n");
        Files.writeString(mirror.resolve("src/test/java/FutureUnitTest.java"), "class FutureUnitTest {}\n");
        git(mirror, "add", "-A");
        git(mirror, "commit", "-m", "solution commit");

        Path shiftLeftAssets = tempDir.resolve("shift-left-assets");
        Files.createDirectories(shiftLeftAssets);
        Files.writeString(shiftLeftAssets.resolve("hide-paths.txt"), "src/test/resources/shift-left/PAY-1\n");

        Path rawBase = tempDir.resolve("raw-base");
        Path agentRepo = tempDir.resolve("agent-repo");
        builder.exportRawBaseCommit(mirror, baseCommit, rawBase);
        String baseHeadSha = builder.buildCleanAgentRepo(
                rawBase, agentRepo, new FileShiftLeftAdapter(), shiftLeftAssets, null);

        assertEquals("1", git(agentRepo, "rev-list", "--all", "--count").trim());
        assertFalse(Files.exists(agentRepo.resolve("src/test/resources/shift-left/PAY-1")));
        assertFalse(Files.exists(agentRepo.resolve("src/test/java/FutureUnitTest.java")));
        assertFalse(git(agentRepo, "log", "--all", "--stat").contains("PAY-1"));
        assertFalse(git(agentRepo, "log", "--all", "--stat").contains("FutureUnitTest"));

        // Агент коммитит изменения, добавляет новый текстовый и бинарный untracked-файл — патч должен быть валидным.
        Files.writeString(agentRepo.resolve("src/main/java/App.java"), "class App { int calc() { return 77; } }\n");
        git(agentRepo, "add", "-A");
        git(agentRepo, "commit", "-m", "agent local commit");
        Files.writeString(agentRepo.resolve("src/main/java/Added.java"), "class Added {\n    int x() { return 1; }\n}\n");
        Files.write(agentRepo.resolve("blob.bin"), new byte[] {(byte) 0xFF, (byte) 0xFE, 0x00, 0x01});

        String patch = builder.captureCandidatePatch(agentRepo, baseHeadSha);
        assertTrue(patch.contains("return 77"));
        assertTrue(patch.contains("@@ -0,0 +1,3 @@"));
        assertTrue(patch.contains("+class Added {"));
        assertTrue(patch.contains("Binary file blob.bin"));
    }

    private String git(Path dir, String... args) throws IOException, InterruptedException {
        List<String> cmd = new java.util.ArrayList<>(args.length + 1);
        cmd.add("git");
        cmd.addAll(List.of(args));
        ProcessExecutor.Result res = executor.run(cmd, dir, Map.of(), Duration.ofSeconds(30));
        assertEquals(0, res.exitCode(), () -> "git failed: " + res.stderr());
        return res.stdout();
    }
}
