package ru.bench.runner.sandbox;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.Nullable;

/**
 * Кроссплатформенный запуск внешних процессов (Windows / Linux / macOS)
 * с ограниченным окружением, одновременным чтением stdout/stderr и гарантированной очисткой дерева процессов.
 */
public final class ProcessExecutor {

    private static final List<String> SAFE_HOST_ENV_KEYS = List.of(
            "PATH", "SystemRoot", "COMSPEC", "PATHEXT", "JAVA_HOME",
            "HOME", "USERPROFILE", "APPDATA", "LOCALAPPDATA",
            "TMPDIR", "TEMP", "TMP", "LANG", "LC_ALL",
            "HTTP_PROXY", "HTTPS_PROXY", "NO_PROXY",
            "SSL_CERT_FILE", "NODE_EXTRA_CA_CERTS");

    public record Result(int exitCode, boolean timedOut, String stdout, String stderr) {}

    public static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    /**
     * На Windows разрешает исполняемый файл по PATH/PATHEXT (например, gigacode -> gigacode.cmd)
     * и оборачивает .cmd/.bat через cmd.exe /d /s /c.
     */
    public static List<String> adaptCommandForOs(List<String> command) {
        return adaptCommandForOs(command, System.getenv());
    }

    public static List<String> adaptCommandForOs(List<String> command, Map<String, String> env) {
        if (!isWindows() || command.isEmpty()) {
            return command;
        }
        String rawExecutable = command.getFirst();
        String resolvedExecutable = resolveWindowsExecutable(rawExecutable, env);
        List<String> effective = resolvedExecutable.equals(rawExecutable)
                ? command
                : replaceFirst(command, resolvedExecutable);

        String lower = resolvedExecutable.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".cmd") || lower.endsWith(".bat")) {
            List<String> wrapped = new ArrayList<>(effective.size() + 4);
            wrapped.add("cmd.exe");
            wrapped.add("/d");
            wrapped.add("/s");
            wrapped.add("/c");
            wrapped.addAll(effective);
            return wrapped;
        }
        return effective;
    }

    static String resolveWindowsExecutable(String executable, Map<String, String> env) {
        String trimmed = executable.trim();
        if (trimmed.isEmpty() || hasKnownWindowsExtension(trimmed)) {
            return trimmed;
        }
        String pathExtRaw = getEnvIgnoreCase(env, "PATHEXT");
        String[] exts = (pathExtRaw == null || pathExtRaw.isBlank() ? ".COM;.EXE;.BAT;.CMD" : pathExtRaw).split(";");

        // Если передан относительный/абсолютный путь без расширения — проверяем расширения прямо рядом с ним.
        if (trimmed.contains("\\") || trimmed.contains("/")) {
            for (String ext : exts) {
                String cleanExt = ext.trim();
                if (!cleanExt.isEmpty() && Files.isRegularFile(Path.of(trimmed + cleanExt))) {
                    return trimmed + cleanExt;
                }
            }
            return trimmed;
        }

        String pathRaw = getEnvIgnoreCase(env, "PATH");
        if (pathRaw == null || pathRaw.isBlank()) {
            return trimmed;
        }
        for (String dir : pathRaw.split(java.util.regex.Pattern.quote(File.pathSeparator))) {
            String cleanDir = dir.trim();
            if (cleanDir.isEmpty()) {
                continue;
            }
            Path base = Path.of(cleanDir);
            for (String ext : exts) {
                String cleanExt = ext.trim();
                if (cleanExt.isEmpty()) {
                    continue;
                }
                Path candidate = base.resolve(trimmed + cleanExt);
                if (Files.isRegularFile(candidate)) {
                    return candidate.toAbsolutePath().normalize().toString();
                }
            }
        }
        return trimmed;
    }

    private static boolean hasKnownWindowsExtension(String exe) {
        String lower = exe.toLowerCase(Locale.ROOT);
        return lower.endsWith(".exe") || lower.endsWith(".cmd") || lower.endsWith(".bat") || lower.endsWith(".com");
    }

    private static @Nullable String getEnvIgnoreCase(Map<String, String> env, String key) {
        String direct = env.get(key);
        if (direct != null) {
            return direct;
        }
        for (Map.Entry<String, String> entry : env.entrySet()) {
            if (entry.getKey().equalsIgnoreCase(key)) {
                return entry.getValue();
            }
        }
        return null;
    }

    private static List<String> replaceFirst(List<String> list, String first) {
        List<String> copy = new ArrayList<>(list.size());
        copy.add(first);
        copy.addAll(list.subList(1, list.size()));
        return copy;
    }

    /**
     * Запускает процесс с чистым белым списком переменных окружения (без утечки секретов и GIGACODE_HOME хоста).
     */
    public Result run(List<String> command, Path workDir, Map<String, String> envOverrides, Duration timeout)
            throws IOException, InterruptedException {
        Map<String, String> cleanEnv = buildCleanEnv(envOverrides);
        ProcessBuilder pb = new ProcessBuilder(adaptCommandForOs(command, cleanEnv));
        pb.directory(workDir.toFile());
        pb.environment().clear();
        pb.environment().putAll(cleanEnv);

        Process process = pb.start();
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();

        Thread outReader = Thread.ofVirtual().start(() -> drain(process.getInputStream(), outBuf));
        Thread errReader = Thread.ofVirtual().start(() -> drain(process.getErrorStream(), errBuf));

        boolean timedOut = false;
        try {
            boolean finished = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
            timedOut = !finished;
            if (timedOut) {
                killProcessTree(process);
                process.waitFor(5, TimeUnit.SECONDS);
            }
        } catch (InterruptedException ex) {
            killProcessTree(process);
            Thread.currentThread().interrupt();
            throw ex;
        } finally {
            killProcessTree(process);
            outReader.join(5_000);
            errReader.join(5_000);
        }

        int exitCode = timedOut ? -1 : process.exitValue();
        return new Result(
                exitCode,
                timedOut,
                outBuf.toString(StandardCharsets.UTF_8),
                errBuf.toString(StandardCharsets.UTF_8));
    }

    private static Map<String, String> buildCleanEnv(Map<String, String> overrides) {
        Map<String, String> env = new HashMap<>();
        for (String key : SAFE_HOST_ENV_KEYS) {
            String value = System.getenv(key);
            if (value != null && !value.isBlank()) {
                env.put(key, value);
            }
        }
        env.putAll(overrides);
        return env;
    }

    public static void killProcessTree(Process process) {
        try {
            process.toHandle().descendants().forEach(ProcessHandle::destroyForcibly);
        } catch (UnsupportedOperationException ignored) {
            // Если платформа не поддерживает обход потомков, гасим хотя бы корневой процесс.
        }
        process.destroyForcibly();
    }

    private static void drain(InputStream in, ByteArrayOutputStream out) {
        try (in) {
            in.transferTo(out);
        } catch (IOException ignored) {
            // Поток закрывается при принудительном завершении процесса.
        }
    }
}
