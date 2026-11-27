package ru.bench.runner.git;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import ru.bench.runner.sandbox.FileOps;
import ru.bench.runner.sandbox.ProcessExecutor;
import ru.bench.runner.spi.ShiftLeftTestAdapter;

/**
 * Готовит доверенные выгрузки базового коммита и чистый однокоммитный настоящий git для агента.
 *
 * Почему 1 корневой коммит, а не git bundle: shift-left тесты могли быть закоммичены ДО baseCommit,
 * поэтому даже обрезанный bundle позволил бы агенту вытащить их через git log -p.
 */
public final class GitSnapshotBuilder {

    private static final Duration GIT_TIMEOUT = Duration.ofMinutes(3);

    private final String gitExecutable;
    private final ProcessExecutor executor;

    public GitSnapshotBuilder(String gitExecutable, ProcessExecutor executor) {
        this.gitExecutable = gitExecutable;
        this.executor = executor;
    }

    public void exportRawBaseCommit(Path mirrorRepo, String baseCommit, Path targetDir)
            throws IOException, InterruptedException {
        Path staging = Files.createTempDirectory("bench-git-export-");
        try {
            runGit(staging, List.of("clone", "--shared", "--no-checkout", mirrorRepo.toString(), "clone"));
            Path cloneDir = staging.resolve("clone");
            runGit(cloneDir, List.of("-c", "core.autocrlf=false", "-c", "core.longpaths=true",
                    "checkout", "--detach", baseCommit));
            FileOps.deleteRecursively(targetDir);
            FileOps.copyTree(cloneDir, targetDir, Set.of(".git"));
        } finally {
            FileOps.deleteRecursively(staging);
        }
    }

    public String buildCleanAgentRepo(
            Path rawBaseTree,
            Path agentRepoDir,
            @Nullable ShiftLeftTestAdapter shiftLeftAdapter,
            @Nullable Path shiftLeftAssets,
            @Nullable JsonNode shiftLeftConfig) throws IOException, InterruptedException {
        FileOps.deleteRecursively(agentRepoDir);
        FileOps.copyTree(rawBaseTree, agentRepoDir, Set.of(".git"));

        if (shiftLeftAdapter != null) {
            shiftLeftAdapter.hide(agentRepoDir, shiftLeftAssets, shiftLeftConfig);
        }

        runGit(agentRepoDir, List.of("init", "-b", "bench-work"));
        runGit(agentRepoDir, List.of("config", "core.autocrlf", "false"));
        runGit(agentRepoDir, List.of("config", "core.longpaths", "true"));
        runGit(agentRepoDir, List.of("config", "user.name", "Bench Base"));
        runGit(agentRepoDir, List.of("config", "user.email", "bench@local"));
        runGit(agentRepoDir, List.of("add", "-A"));
        runGit(agentRepoDir, List.of("commit", "--allow-empty", "-m", "base snapshot"));

        verifySingleCommitCleanStore(agentRepoDir);
        return runGit(agentRepoDir, List.of("rev-parse", "HEAD")).trim();
    }

    /**
     * Снимает diff кандидата относительно baseHeadSha (включая локальные коммиты и новые файлы).
     * Безопасен к бинарным untracked-файлам — не роняет оценку при ошибке чтения.
     */
    public String captureCandidatePatch(Path agentRepoDir, String baseHeadSha)
            throws IOException, InterruptedException {
        // Отключаем внешние diff-хуки и textconv, чтобы конфиг .git/config кандидата не запускал сторонний код.
        String trackedDiff = runGit(agentRepoDir, List.of(
                "-c", "core.fsmonitor=false", "diff", "--no-ext-diff", "--no-textconv", baseHeadSha));
        String untrackedList = runGit(agentRepoDir, List.of("ls-files", "--others", "--exclude-standard"));
        if (untrackedList.isBlank()) {
            return trackedDiff;
        }
        StringBuilder sb = new StringBuilder(trackedDiff);
        for (String rel : untrackedList.split("\\R")) {
            String trimmed = rel.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            Path file = FileOps.resolveSafe(agentRepoDir, trimmed);
            if (!Files.isRegularFile(file) || Files.isSymbolicLink(file)) {
                continue;
            }
            sb.append("\ndiff --git a/").append(trimmed).append(" b/").append(trimmed)
                    .append("\nnew file mode 100644\n--- /dev/null\n+++ b/").append(trimmed).append('\n');
            try {
                String content = Files.readString(file, StandardCharsets.UTF_8);
                if (!content.isEmpty()) {
                    boolean endsWithNewline = content.endsWith("\n");
                    String[] lines = content.split("\r?\n", -1);
                    int lineCount = endsWithNewline ? lines.length - 1 : lines.length;
                    sb.append("@@ -0,0 +1,").append(lineCount).append(" @@\n");
                    for (int i = 0; i < lineCount; i++) {
                        sb.append('+').append(lines[i]).append('\n');
                    }
                    if (!endsWithNewline) {
                        sb.append("\\ No newline at end of file\n");
                    }
                }
            } catch (CharacterCodingException binary) {
                sb.append("Binary file ").append(trimmed)
                        .append(" (").append(Files.size(file)).append(" bytes)\n");
            }
        }
        return sb.toString();
    }

    private void verifySingleCommitCleanStore(Path agentRepoDir) throws IOException, InterruptedException {
        String count = runGit(agentRepoDir, List.of("rev-list", "--all", "--count")).trim();
        if (!"1".equals(count)) {
            throw new IllegalStateException("Ожидался ровно 1 коммит в агентском git, получено: " + count);
        }

        Set<String> treeBlobs = new HashSet<>();
        for (String line : runGit(agentRepoDir, List.of("ls-tree", "-r", "HEAD")).split("\\R")) {
            String[] parts = line.trim().split("\\s+");
            if (parts.length >= 3 && "blob".equals(parts[1])) {
                treeBlobs.add(parts[2]);
            }
        }
        for (String line : runGit(agentRepoDir, List.of("cat-file", "--batch-all-objects", "--batch-check")).split("\\R")) {
            String[] parts = line.trim().split("\\s+");
            if (parts.length >= 2 && "blob".equals(parts[1]) && !treeBlobs.contains(parts[0])) {
                throw new IllegalStateException("Обнаружен посторонний blob в git агента: " + parts[0]);
            }
        }
    }

    private String runGit(Path workDir, List<String> args) throws IOException, InterruptedException {
        List<String> cmd = new ArrayList<>(args.size() + 1);
        cmd.add(gitExecutable);
        cmd.addAll(args);
        ProcessExecutor.Result res = executor.run(cmd, workDir, Map.of("GIT_TERMINAL_PROMPT", "0"), GIT_TIMEOUT);
        if (res.timedOut() || res.exitCode() != 0) {
            throw new IOException("Git завершился с ошибкой (" + res.exitCode() + "): "
                    + String.join(" ", cmd) + "\n" + res.stderr());
        }
        return res.stdout();
    }
}
