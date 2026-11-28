package ru.bench.runner.git;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.jspecify.annotations.Nullable;
import ru.bench.contract.CaseSpec;
import ru.bench.runner.config.RepoEntry;
import ru.bench.runner.sandbox.FileOps;
import ru.bench.runner.sandbox.ProcessExecutor;

/**
 * Работает с Git: поддерживает локальные зеркала и авто-клонирование/fetch по repoUrl + branch,
 * экспортирует деревья через git archive (без временных .git, хуков и read-only pack-файлов на Windows),
 * вычисляет diff цепочки baseCommit..solutionCommit, собирает 1-коммитный чистый git для агента
 * и снимает независимый unified diff кандидата.
 */
public final class GitSnapshotBuilder {

    private static final Duration GIT_TIMEOUT = Duration.ofMinutes(5);

    public record ResolvedRepo(Path mirrorDir, String baseCommit, @Nullable String solutionCommit) {}

    public record CommitDiff(List<String> addedOrModified, List<String> deleted) {
        public CommitDiff {
            addedOrModified = List.copyOf(addedOrModified);
            deleted = List.copyOf(deleted);
        }

        public List<String> allPaths() {
            Set<String> all = new LinkedHashSet<>(addedOrModified);
            all.addAll(deleted);
            return List.copyOf(all);
        }
    }

    @FunctionalInterface
    public interface HideHook {
        void hide(Path agentRepoDir) throws IOException;
    }

    private final String gitExecutable;
    private final ProcessExecutor executor;

    public GitSnapshotBuilder(String gitExecutable, ProcessExecutor executor) {
        this.gitExecutable = gitExecutable;
        this.executor = executor;
    }

    /**
     * Подготавливает локальное зеркало (из RepoEntry.mirrorPath или кэша по repoUrl), при необходимости
     * подтягивает ветку/коммиты через git fetch и валидирует baseCommit и solutionCommit.
     */
    public ResolvedRepo ensureRepoAndCommits(
            CaseSpec spec, @Nullable RepoEntry repoEntry, Path mirrorsCacheRoot)
            throws IOException, InterruptedException {
        Path mirrorDir = resolveMirrorDir(spec, repoEntry, mirrorsCacheRoot);

        if (spec.solutionCommit() != null) {
            ensureCommitAvailable(mirrorDir, spec.solutionCommit(), spec.repoUrl(), spec.branch());
        }
        if (spec.baseCommit() != null) {
            ensureCommitAvailable(mirrorDir, spec.baseCommit(), spec.repoUrl(), spec.branch());
        }

        String resolvedSolution = spec.solutionCommit() != null
                ? resolveCommitSha(mirrorDir, spec.solutionCommit())
                : null;
        String resolvedBase = spec.baseCommit() != null
                ? resolveCommitSha(mirrorDir, spec.baseCommit())
                : resolveCommitSha(mirrorDir, resolvedSolution + "^1");

        if (resolvedSolution != null && !resolvedBase.equals(resolvedSolution)) {
            verifyAncestor(mirrorDir, resolvedBase, resolvedSolution);
        }
        return new ResolvedRepo(mirrorDir, resolvedBase, resolvedSolution);
    }

    /**
     * Экспортирует чистое дерево указанного коммита через git archive --format=zip -0.
     * Сохраняет executable-биты (100755, например mvnw), пропускает симлинки (120000) и защищён от zip-slip.
     */
    public void exportCommitTree(Path mirrorRepo, String commit, Path targetDir)
            throws IOException, InterruptedException {
        FileOps.deleteRecursively(targetDir);
        Files.createDirectories(targetDir);

        TreeManifest manifest = readTreeManifest(mirrorRepo, commit);
        if (manifest.isEmpty()) {
            return;
        }

        Path zipFile = Files.createTempFile("bench-git-archive-", ".zip");
        try {
            runGit(mirrorRepo, List.of("archive", "--format=zip", "-0", "-o", zipFile.toString(), commit));
            unzipTreeSafely(zipFile, targetDir, manifest.executablePaths(), manifest.symlinkPaths());
        } finally {
            Files.deleteIfExists(zipFile);
        }
    }

    /**
     * Возвращает все файлы, изменённые/добавленные/удалённые в цепочке baseCommit..solutionCommit.
     * Использует -z --no-renames, чтобы корректно обрабатывать пробелы, кириллицу и переименования.
     */
    public CommitDiff diffPaths(Path mirrorRepo, String baseCommit, String solutionCommit)
            throws IOException, InterruptedException {
        String out = runGit(mirrorRepo, List.of(
                "diff", "--name-status", "-z", "--no-renames", baseCommit, solutionCommit));
        if (out.isEmpty()) {
            return new CommitDiff(List.of(), List.of());
        }
        String[] tokens = out.split("\0");
        List<String> addedOrModified = new ArrayList<>();
        List<String> deleted = new ArrayList<>();
        for (int i = 0; i + 1 < tokens.length; i += 2) {
            String status = tokens[i];
            String path = tokens[i + 1].replace('\\', '/');
            if (path.isEmpty()) {
                continue;
            }
            if (status.startsWith("D")) {
                deleted.add(path);
            } else {
                addedOrModified.add(path);
            }
        }
        return new CommitDiff(addedOrModified, deleted);
    }

    /**
     * Отбирает из diff пути, относящиеся к тестам (src/test/** в корне или любом Maven-модуле).
     */
    public static CommitDiff filterTestPaths(CommitDiff diff) {
        List<String> added = diff.addedOrModified().stream().filter(GitSnapshotBuilder::isTestPath).toList();
        List<String> deleted = diff.deleted().stream().filter(GitSnapshotBuilder::isTestPath).toList();
        return new CommitDiff(added, deleted);
    }

    public static boolean isTestPath(String relativePath) {
        String norm = relativePath.replace('\\', '/');
        return norm.startsWith("src/test/") || norm.contains("/src/test/");
    }

    /**
     * Применяет доверенные пути из указанного коммита (обычно solutionCommit) поверх targetDir.
     * Предварительно очищает заменяемые пути/папки и удаляет pathsToDelete, чтобы агент не мог подкинуть лишний файл.
     */
    public void applyPathsFromCommit(
            Path mirrorRepo,
            String commit,
            Path targetDir,
            List<String> pathsToRestore,
            List<String> pathsToDelete) throws IOException, InterruptedException {
        for (String del : pathsToDelete) {
            FileOps.deleteRecursively(FileOps.resolveSafe(targetDir, del));
        }
        if (pathsToRestore.isEmpty()) {
            return;
        }
        for (String restore : pathsToRestore) {
            FileOps.deleteRecursively(FileOps.resolveSafe(targetDir, restore));
        }

        TreeManifest manifest = readTreeManifest(mirrorRepo, commit);
        // Разбиваем на батчи по 100 путей, чтобы на Windows не упереться в лимит длины командной строки CreateProcessW.
        final int batchSize = 100;
        for (int start = 0; start < pathsToRestore.size(); start += batchSize) {
            List<String> batch = pathsToRestore.subList(start, Math.min(start + batchSize, pathsToRestore.size()));
            Path zipFile = Files.createTempFile("bench-git-paths-", ".zip");
            try {
                List<String> args = new ArrayList<>(batch.size() + 6);
                args.add("archive");
                args.add("--format=zip");
                args.add("-0");
                args.add("-o");
                args.add(zipFile.toString());
                args.add(commit);
                args.add("--");
                args.addAll(batch);
                runGit(mirrorRepo, args);
                unzipTreeSafely(zipFile, targetDir, manifest.executablePaths(), manifest.symlinkPaths());
            } finally {
                Files.deleteIfExists(zipFile);
            }
        }
    }

    /**
     * Собирает чистый 1-коммитный настоящий git для агента: без истории цепочки решения и без скрытых тестов.
     */
    public String buildCleanAgentRepo(
            Path rawBaseTree,
            Path agentRepoDir,
            List<HideHook> hideHooks,
            Collection<String> mustBeAbsentPaths) throws IOException, InterruptedException {
        FileOps.deleteRecursively(agentRepoDir);
        FileOps.copyTree(rawBaseTree, agentRepoDir, Set.of(".git"));

        for (HideHook hook : hideHooks) {
            hook.hide(agentRepoDir);
        }
        for (String hidden : mustBeAbsentPaths) {
            Path p = FileOps.resolveSafe(agentRepoDir, hidden);
            if (Files.exists(p)) {
                throw new IllegalStateException("Скрытый путь всё ещё присутствует в git агента: " + hidden);
            }
        }

        runGit(agentRepoDir, List.of("init", "-b", "bench-work"));
        runGit(agentRepoDir, List.of("config", "core.autocrlf", "false"));
        runGit(agentRepoDir, List.of("config", "core.longpaths", "true"));
        runGit(agentRepoDir, List.of("config", "user.name", "Bench Base"));
        runGit(agentRepoDir, List.of("config", "user.email", "bench@local"));
        // -f нужен, чтобы не потерять файлы, которые в исходном репозитории были закоммичены вопреки .gitignore.
        runGit(agentRepoDir, List.of("add", "-A", "-f"));
        runGit(agentRepoDir, List.of("commit", "--allow-empty", "-m", "base snapshot"));

        verifySingleCommitCleanStore(agentRepoDir);
        return runGit(agentRepoDir, List.of("rev-parse", "HEAD")).trim();
    }

    /**
     * Снимает полностью независимый от .git кандидата unified diff между publicBaseTree и agentRepoDir
     * через git diff --no-index (валиден для git apply, включает новые, удалённые и бинарные файлы).
     */
    public String captureCandidatePatch(Path publicBaseTree, Path agentRepoDir)
            throws IOException, InterruptedException {
        Path staging = Files.createTempDirectory("bench-diff-");
        try {
            Path baseCopy = staging.resolve("a");
            Path candidateCopy = staging.resolve("b");
            FileOps.copyTree(publicBaseTree, baseCopy, FileOps.IGNORED_WORKTREE_DIRS);
            FileOps.copyTree(agentRepoDir, candidateCopy, FileOps.IGNORED_WORKTREE_DIRS);

            List<String> cmd = List.of(
                    gitExecutable, "-c", "core.quotepath=false",
                    "diff", "--no-index", "--no-ext-diff", "--no-textconv",
                    "--no-renames", "--", "a", "b");
            ProcessExecutor.Result res = executor.run(cmd, staging, Map.of("GIT_TERMINAL_PROMPT", "0"), GIT_TIMEOUT);
            if (res.timedOut() || (res.exitCode() != 0 && res.exitCode() != 1)) {
                throw new IOException("git diff --no-index завершился с кодом " + res.exitCode() + ": " + res.stderr());
            }
            return res.stdout();
        } finally {
            FileOps.deleteRecursively(staging);
        }
    }

    private Path resolveMirrorDir(CaseSpec spec, @Nullable RepoEntry repoEntry, Path mirrorsCacheRoot)
            throws IOException, InterruptedException {
        if (repoEntry != null && repoEntry.mirrorPath() != null) {
            Path mirror = repoEntry.mirrorPath();
            if (Files.isDirectory(mirror)) {
                return mirror;
            }
            if (spec.repoUrl() != null) {
                Files.createDirectories(mirror.getParent());
                runGit(mirror.getParent(), List.of("clone", "--bare", spec.repoUrl(), mirror.toString()));
                return mirror;
            }
            throw new IOException("Локальное зеркало репозитория не найдено: " + mirror);
        }

        if (spec.repoUrl() == null) {
            throw new IOException("Для кейса не задан ни mirrorPath в конфиге, ни repoUrl в case.json");
        }
        Files.createDirectories(mirrorsCacheRoot);
        Path cachedMirror = mirrorsCacheRoot.resolve(cacheFolderName(spec.effectiveRepoLabel(), spec.repoUrl()));
        if (!Files.isDirectory(cachedMirror)) {
            runGit(mirrorsCacheRoot, List.of("clone", "--bare", spec.repoUrl(), cachedMirror.toString()));
        }
        return cachedMirror;
    }

    private void ensureCommitAvailable(
            Path mirrorDir, String commitRef, @Nullable String repoUrl, @Nullable String branch)
            throws IOException, InterruptedException {
        if (commitExists(mirrorDir, commitRef)) {
            return;
        }
        String remote = resolveFetchTarget(mirrorDir, repoUrl);
        if (remote == null) {
            throw new IOException("Коммит '" + commitRef + "' не найден в локальном зеркале " + mirrorDir
                    + ", а источник fetch (origin / repoUrl) не задан");
        }
        if (branch != null) {
            runGitAllowFailure(mirrorDir, List.of("fetch", remote, "+refs/heads/" + branch + ":refs/heads/" + branch));
            if (commitExists(mirrorDir, commitRef)) {
                return;
            }
            runGitAllowFailure(mirrorDir, List.of("fetch", remote, branch));
            if (commitExists(mirrorDir, commitRef)) {
                return;
            }
        }
        runGitAllowFailure(mirrorDir, List.of("fetch", remote, commitRef));
        if (commitExists(mirrorDir, commitRef)) {
            return;
        }
        runGitAllowFailure(mirrorDir, List.of("fetch", "--tags", remote));
        if (!commitExists(mirrorDir, commitRef)) {
            throw new IOException("Не удалось найти коммит '" + commitRef + "' в репозитории " + mirrorDir
                    + (branch != null ? " (ветка " + branch + ")" : ""));
        }
    }

    private @Nullable String resolveFetchTarget(Path mirrorDir, @Nullable String repoUrl)
            throws IOException, InterruptedException {
        if (repoUrl != null) {
            return repoUrl;
        }
        ProcessExecutor.Result res = runGitAllowFailure(mirrorDir, List.of("remote", "get-url", "origin"));
        return (!res.timedOut() && res.exitCode() == 0 && !res.stdout().isBlank()) ? "origin" : null;
    }

    private boolean commitExists(Path mirrorDir, String ref) throws IOException, InterruptedException {
        ProcessExecutor.Result res = runGitAllowFailure(mirrorDir, List.of("cat-file", "-e", ref + "^{commit}"));
        return !res.timedOut() && res.exitCode() == 0;
    }

    private String resolveCommitSha(Path mirrorDir, String ref) throws IOException, InterruptedException {
        return runGit(mirrorDir, List.of("rev-parse", "--verify", ref + "^{commit}")).trim();
    }

    private void verifyAncestor(Path mirrorDir, String ancestorSha, String descendantSha)
            throws IOException, InterruptedException {
        ProcessExecutor.Result res = runGitAllowFailure(
                mirrorDir, List.of("merge-base", "--is-ancestor", ancestorSha, descendantSha));
        if (res.timedOut() || res.exitCode() != 0) {
            throw new IOException("baseCommit (" + ancestorSha + ") не является предком solutionCommit ("
                    + descendantSha + ") — проверьте SHA и ветку в case.json");
        }
    }

    private record TreeManifest(boolean isEmpty, Set<String> executablePaths, Set<String> symlinkPaths) {}

    private TreeManifest readTreeManifest(Path mirrorRepo, String commit) throws IOException, InterruptedException {
        String out = runGit(mirrorRepo, List.of("ls-tree", "-r", "-z", commit));
        if (out.isEmpty()) {
            return new TreeManifest(true, Set.of(), Set.of());
        }
        Set<String> execs = new HashSet<>();
        Set<String> symlinks = new HashSet<>();
        for (String entry : out.split("\0")) {
            int tab = entry.indexOf('\t');
            if (tab <= 0) {
                continue;
            }
            String meta = entry.substring(0, tab);
            String path = entry.substring(tab + 1).replace('\\', '/');
            if (meta.startsWith("100755 ")) {
                execs.add(path);
            } else if (meta.startsWith("120000 ")) {
                symlinks.add(path);
            }
        }
        return new TreeManifest(false, execs, symlinks);
    }

    private static void unzipTreeSafely(
            Path zipFile, Path targetDir, Set<String> executablePaths, Set<String> symlinkPaths)
            throws IOException {
        try (InputStream fis = Files.newInputStream(zipFile);
                ZipInputStream zis = new ZipInputStream(fis, StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                String name = entry.getName().replace('\\', '/');
                if (name.isEmpty() || "pax_global_header".equals(name)) {
                    continue;
                }
                if (symlinkPaths.contains(name)) {
                    continue;
                }
                Path dest = FileOps.resolveSafe(targetDir, name);
                if (entry.isDirectory()) {
                    Files.createDirectories(dest);
                } else {
                    Files.createDirectories(dest.getParent());
                    Files.copy(zis, dest, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    if (executablePaths.contains(name)) {
                        dest.toFile().setExecutable(true);
                    }
                }
                zis.closeEntry();
            }
        }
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

    private static String cacheFolderName(String label, String url) {
        String safe = label.replaceAll("[^A-Za-z0-9._-]", "_");
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(url.getBytes(StandardCharsets.UTF_8));
            String shortHash = HexFormat.of().formatHex(digest, 0, 4);
            return safe + "-" + shortHash + ".git";
        } catch (NoSuchAlgorithmException ex) {
            return safe + ".git";
        }
    }

    private String runGit(Path workDir, List<String> args) throws IOException, InterruptedException {
        ProcessExecutor.Result res = runGitAllowFailure(workDir, args);
        if (res.timedOut() || res.exitCode() != 0) {
            throw new IOException("Git завершился с ошибкой (" + res.exitCode() + "): git "
                    + String.join(" ", args) + "\n" + res.stderr());
        }
        return res.stdout();
    }

    private ProcessExecutor.Result runGitAllowFailure(Path workDir, List<String> args)
            throws IOException, InterruptedException {
        List<String> cmd = new ArrayList<>(args.size() + 1);
        cmd.add(gitExecutable);
        cmd.addAll(args);
        return executor.run(cmd, workDir, Map.of("GIT_TERMINAL_PROMPT", "0"), GIT_TIMEOUT);
    }
}
