package ru.bench.runner;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import org.jspecify.annotations.Nullable;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import ru.bench.contract.CaseLoader;
import ru.bench.runner.config.RunnerConfig;
import ru.bench.runner.core.BaselineValidator;
import ru.bench.runner.core.CaseRunner;
import ru.bench.runner.git.GitSnapshotBuilder;
import ru.bench.runner.maven.MavenRunner;
import ru.bench.runner.maven.SurefireXmlParser;
import ru.bench.runner.model.CaseRun;
import ru.bench.runner.provider.GigaCodeProvider;
import ru.bench.runner.provider.StubProvider;
import ru.bench.runner.report.HtmlReportWriter;
import ru.bench.runner.report.JsonReportWriter;
import ru.bench.runner.sandbox.ProcessExecutor;
import ru.bench.runner.sandbox.SandboxManager;
import ru.bench.runner.spi.AgentProvider;
import ru.bench.runner.spi.TestReportParser;
import ru.bench.runner.spi.TestSuitePreparer;
import ru.bench.runner.suite.FileSuitePreparer;
import ru.bench.runner.trace.NdjsonTraceSink;

/**
 * Точка входа CLI bench-runner.
 * Поддерживает два режима: run (прогон агента) и validate (проверка валидности кейсов на baseCommit и solutionCommit).
 */
@Command(
        name = "bench-runner",
        mixinStandardHelpOptions = true,
        version = "0.1.0",
        description = "Запускает и валидирует кейсы бенчмарка агентов-разработчиков на Maven и Git",
        subcommands = {BenchRunnerApp.RunCommand.class, BenchRunnerApp.ValidateCommand.class})
public final class BenchRunnerApp implements Callable<Integer> {

    public static void main(String[] args) {
        int code = new CommandLine(new BenchRunnerApp()).execute(args);
        System.exit(code);
    }

    @Override
    public Integer call() {
        CommandLine.usage(this, System.out);
        return 0;
    }

    static CaseRunner createCaseRunner(RunnerConfig config) {
        Map<String, TestSuitePreparer> preparers = Map.of(FileSuitePreparer.ID, new FileSuitePreparer());
        Map<String, TestReportParser> parsers = Map.of(SurefireXmlParser.ID, new SurefireXmlParser());
        ProcessExecutor executor = new ProcessExecutor();
        return new CaseRunner(
                config,
                new CaseLoader(),
                preparers,
                new GitSnapshotBuilder(config.gitExecutable(), executor),
                new SandboxManager(),
                new MavenRunner(executor, parsers),
                new BaselineValidator(),
                NdjsonTraceSink::new,
                List.of(new JsonReportWriter(), new HtmlReportWriter()));
    }

    static RunnerConfig loadConfigOrDefault(@Nullable Path configFile) throws Exception {
        return configFile == null ? RunnerConfig.defaults() : RunnerConfig.load(configFile);
    }

    static List<Path> resolveCaseDirs(Path casesRoot, List<String> names) throws Exception {
        List<Path> dirs = new ArrayList<>();
        if (names != null && !names.isEmpty()) {
            for (String name : names) {
                dirs.add(casesRoot.resolve(name));
            }
            return dirs;
        }
        try (var stream = Files.list(casesRoot)) {
            stream.filter(Files::isDirectory)
                    .filter(d -> Files.isRegularFile(d.resolve(CaseLoader.CASE_FILE_NAME)))
                    .sorted()
                    .forEach(dirs::add);
        }
        return dirs;
    }

    @Command(
            name = "run",
            mixinStandardHelpOptions = true,
            description = "Последовательно прогнать один или несколько кейсов из /cases/<task>/")
    public static final class RunCommand implements Callable<Integer> {

        @Option(names = "--config", description = "Путь к runner-config.json (опционально, если repoUrl задан в case.json)")
        private @Nullable Path configFile;

        @Option(names = "--cases", defaultValue = "cases", description = "Корневая папка с кейсами (/cases)")
        private Path casesRoot;

        @Option(names = "--provider", defaultValue = GigaCodeProvider.ID, description = "Провайдер агента (по умолчанию gigacode)")
        private String providerId;

        @Option(names = "--out", required = true, description = "Папка для отчётов и артефактов прогона")
        private Path outputDir;

        @Option(names = "--stub-solution", description = "Папка с файлами решения (только для --provider stub)")
        private @Nullable Path stubSolutionDir;

        @Parameters(arity = "0..*", description = "Имена папок кейсов (если пусто — запускаются все подпапки --cases)")
        private List<String> caseNames = List.of();

        @Override
        public Integer call() throws Exception {
            RunnerConfig config = loadConfigOrDefault(configFile);
            List<Path> caseDirs = resolveCaseDirs(casesRoot, caseNames);
            if (caseDirs.isEmpty()) {
                System.err.println("Не найдено ни одного кейса в " + casesRoot.toAbsolutePath());
                return 2;
            }

            Map<String, AgentProvider> providers = Map.of(
                    GigaCodeProvider.ID, new GigaCodeProvider(),
                    StubProvider.ID, new StubProvider(stubSolutionDir));
            AgentProvider provider = providers.get(providerId);
            if (provider == null) {
                throw new IllegalArgumentException(
                        "Неизвестный провайдер '" + providerId + "'. Доступны: " + providers.keySet());
            }

            CaseRunner runner = createCaseRunner(config);
            List<CaseRun> results = runner.runBatchDirs(caseDirs, provider, outputDir.toAbsolutePath().normalize());

            long passed = results.stream().filter(r -> r.status() == CaseRun.Status.PASSED).count();
            System.out.printf("Готово: %d / %d решено. Отчёт: %s%n",
                    passed, results.size(), outputDir.toAbsolutePath().resolve("index.html"));
            return passed == results.size() ? 0 : 1;
        }
    }

    @Command(
            name = "validate",
            mixinStandardHelpOptions = true,
            description = "Проверить валидность кейсов без агента: красный baseCommit и зелёный solutionCommit")
    public static final class ValidateCommand implements Callable<Integer> {

        @Option(names = "--config", description = "Путь к runner-config.json (опционально, если repoUrl задан в case.json)")
        private @Nullable Path configFile;

        @Option(names = "--cases", defaultValue = "cases", description = "Корневая папка с кейсами (/cases)")
        private Path casesRoot;

        @Option(names = "--out", defaultValue = "runs/validate", description = "Папка для отчёта валидации")
        private Path outputDir;

        @Parameters(arity = "0..*", description = "Имена папок кейсов (если пусто — проверяются все подпапки --cases)")
        private List<String> caseNames = List.of();

        @Override
        public Integer call() throws Exception {
            RunnerConfig config = loadConfigOrDefault(configFile);
            List<Path> caseDirs = resolveCaseDirs(casesRoot, caseNames);
            if (caseDirs.isEmpty()) {
                System.err.println("Не найдено ни одного кейса в " + casesRoot.toAbsolutePath());
                return 2;
            }

            CaseRunner runner = createCaseRunner(config);
            List<CaseRun> results = runner.validateBatchDirs(caseDirs, outputDir.toAbsolutePath().normalize());

            long valid = results.stream().filter(r -> r.status() == CaseRun.Status.PASSED).count();
            System.out.printf("Валидация завершена: %d / %d кейсов валидны. Отчёт: %s%n",
                    valid, results.size(), outputDir.toAbsolutePath().resolve("index.html"));
            return valid == results.size() ? 0 : 1;
        }
    }
}
