package ru.bench.runner.sandbox;

import java.io.IOException;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Безопасные файловые операции с учётом Windows (ретраи удаления при блокировке файлов,
 * защита от симлинков, проверка выхода за пределы каталога и перенос только реальной дельты кандидата).
 */
public final class FileOps {

    private static final int DELETE_RETRIES = 5;
    private static final long DELETE_RETRY_SLEEP_MS = 150L;
    private static final Set<String> IGNORED_SOLUTION_DIRS = Set.of(".git", "target", ".gigacode");

    @FunctionalInterface
    private interface AllowedFileConsumer {
        void accept(Path relative, Path file) throws IOException;
    }

    private FileOps() {}

    public static void deleteRecursively(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        IOException lastError = null;
        for (int attempt = 1; attempt <= DELETE_RETRIES; attempt++) {
            try {
                deleteOnce(root);
                return;
            } catch (IOException ex) {
                lastError = ex;
                if (attempt < DELETE_RETRIES) {
                    try {
                        Thread.sleep(DELETE_RETRY_SLEEP_MS * attempt);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw ex;
                    }
                }
            }
        }
        throw lastError;
    }

    private static void deleteOnce(Path root) throws IOException {
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (!attrs.isSymbolicLink()) {
                    file.toFile().setWritable(true);
                }
                Files.deleteIfExists(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                if (exc != null) {
                    throw exc;
                }
                dir.toFile().setWritable(true);
                Files.deleteIfExists(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    /**
     * Рекурсивно копирует дерево, пропуская указанные имена каталогов/файлов и симлинки внутри дерева.
     * Корневой каталог source предварительно разрешается через toRealPath (если это доверенный симлинк).
     */
    public static void copyTree(Path source, Path target, Set<String> skipNames) throws IOException {
        Path normalizedSrc = source.toRealPath();
        Path normalizedDst = target.toAbsolutePath().normalize();
        Files.createDirectories(normalizedDst);
        Files.walkFileTree(normalizedSrc, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                if (!dir.equals(normalizedSrc)
                        && (attrs.isSymbolicLink() || skipNames.contains(dir.getFileName().toString()))) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                Files.createDirectories(resolveFsRelativeSafe(normalizedDst, normalizedSrc.relativize(dir)));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (attrs.isSymbolicLink() || skipNames.contains(file.getFileName().toString())) {
                    return FileVisitResult.CONTINUE;
                }
                Path dest = resolveFsRelativeSafe(normalizedDst, normalizedSrc.relativize(file));
                Files.createDirectories(dest.getParent());
                Files.copy(file, dest, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    public static void applyOverlay(Path overlayDir, Path targetRoot) throws IOException {
        if (Files.isDirectory(overlayDir)) {
            copyTree(overlayDir, targetRoot, Set.of(".git"));
        }
    }

    /**
     * Вычисляет реальную дельту кандидата относительно publicBase (только добавления, правки и удаления)
     * в пределах solutionPaths и применяет её к evalTree.
     */
    public static void syncAllowedSolutionChanges(
            Path publicBase,
            Path candidateRepo,
            Path evalTree,
            List<String> solutionPathGlobs) throws IOException {
        List<PathMatcher> matchers = compileMatchers(solutionPathGlobs);
        Path normBase = publicBase.toRealPath();
        Path normCandidate = candidateRepo.toRealPath();
        Path normEval = evalTree.toAbsolutePath().normalize();

        walkAllowedFiles(normBase, matchers, (relative, baseFile) -> {
            Path candidatePath = normCandidate.resolve(relative);
            if (!Files.isRegularFile(candidatePath)) {
                Files.deleteIfExists(resolveFsRelativeSafe(normEval, relative));
            }
        });

        walkAllowedFiles(normCandidate, matchers, (relative, candidateFile) -> {
            Path baseFile = normBase.resolve(relative);
            boolean changed = !Files.isRegularFile(baseFile) || Files.mismatch(baseFile, candidateFile) != -1L;
            if (changed) {
                Path dest = resolveFsRelativeSafe(normEval, relative);
                if (Files.isDirectory(dest)) {
                    deleteRecursively(dest);
                }
                Files.createDirectories(dest.getParent());
                Files.copy(
                        candidateFile, dest, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
            }
        });
    }

    public static Path resolveSafe(Path root, String relativePath) {
        Path normalizedRoot = root.toAbsolutePath().normalize();
        Path resolved = normalizedRoot.resolve(relativePath.replace('\\', '/')).normalize();
        if (!resolved.startsWith(normalizedRoot)) {
            throw new IllegalArgumentException("Обнаружен выход пути за пределы корня: " + relativePath);
        }
        return resolved;
    }

    private static void walkAllowedFiles(
            Path root, List<PathMatcher> matchers, AllowedFileConsumer consumer) throws IOException {
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                if (!dir.equals(root)
                        && (attrs.isSymbolicLink() || IGNORED_SOLUTION_DIRS.contains(dir.getFileName().toString()))) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (attrs.isSymbolicLink()) {
                    return FileVisitResult.CONTINUE;
                }
                Path relative = root.relativize(file);
                if (!hasBackslashSegment(relative) && matchesAny(relative, matchers)) {
                    consumer.accept(relative, file);
                }
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static Path resolveFsRelativeSafe(Path normalizedRoot, Path relative) {
        if (relative.isAbsolute()) {
            throw new IllegalArgumentException("Ожидался относительный путь: " + relative);
        }
        Path resolved = normalizedRoot.resolve(relative).normalize();
        if (!resolved.startsWith(normalizedRoot)) {
            throw new IllegalArgumentException("Обнаружен выход пути за пределы корня: " + relative);
        }
        return resolved;
    }

    private static boolean hasBackslashSegment(Path relative) {
        for (Path part : relative) {
            if (part.toString().contains("\\")) {
                return true;
            }
        }
        return false;
    }

    private static List<PathMatcher> compileMatchers(List<String> globs) {
        FileSystem fs = FileSystems.getDefault();
        List<PathMatcher> result = new ArrayList<>(globs.size());
        for (String glob : globs) {
            String norm = glob.replace('\\', '/');
            result.add(fs.getPathMatcher("glob:" + norm));
            if (norm.startsWith("**/")) {
                result.add(fs.getPathMatcher("glob:" + norm.substring(3)));
            }
        }
        return result;
    }

    private static boolean matchesAny(Path relative, List<PathMatcher> matchers) {
        for (PathMatcher matcher : matchers) {
            if (matcher.matches(relative)) {
                return true;
            }
        }
        return false;
    }
}
