package ru.bench.collector;

import java.util.concurrent.Callable;
import picocli.CommandLine;
import picocli.CommandLine.Command;

/**
 * Сборщик кейсов в формат /cases/&lt;task&gt;/ (этап v2).
 * Пока содержит каркас CLI и опирается на общий модуль bench-contract.
 */
@Command(
        name = "bench-collector",
        mixinStandardHelpOptions = true,
        version = "0.1.0",
        description = "Сборщик исторических задач в формат /cases/<task>/ (этап v2)")
public final class BenchCollectorApp implements Callable<Integer> {

    public static void main(String[] args) {
        int exitCode = new CommandLine(new BenchCollectorApp()).execute(args);
        System.exit(exitCode);
    }

    @Override
    public Integer call() {
        System.out.println("bench-collector: этап v2. Сейчас кейсы создаются вручную в /cases/<task>/case.json "
                + "и прогоняются через bench-runner.");
        return 0;
    }
}
