# GIGACODE.md — инструкция для агентов и разработчиков

Этот файл задаёт архитектуру, границы и правила работы с кодом в репозитории `bench-agent` (работает как `AGENTS.md`).

## 1. Назначение и главные инварианты

`bench-agent` — легковесный корпоративный бенчмарк для coding-агентов на **Java 17 + Maven** (Windows и Linux, без Spring Boot и без Docker).

Инварианты, которые нельзя нарушать:
1. **MCP не мокаются.** Агент получает реальный `jiraKey` и сам ходит в реальные корпоративные MCP (Jira, репозиторий аналитики и т.д.).
2. **Агент не видит цепочку решения и тесты задачи.** Рабочий репозиторий агента — чистый 1-коммитный настоящий git из `baseCommit` (без истории `baseCommit..solutionCommit` и без `BASE`-тестов задачи).
3. **Ядро не привязано к типам тестов.** Нет хардкода `shift-left` или `unit` — кейс задаёт универсальный список `suites` с жизненным циклом (`source`: `BASE | SOLUTION | OVERLAY`, `checkRedBeforeAgent`).
4. **Переносятся все изменения агента.** При оценке копируются все правки кандидата (код, `pom.xml`, миграции, конфиги), а поверх накатываются доверенные тесты из `solutionCommit` или `baseCommit`.
5. **Каждый сьют оценивается в своём чистом дереве Maven**, чтобы ошибка `testCompile` одного сьюта (например, `unit`) не скрывала результат другого.
6. **Один битый кейс не роняет пачку.** Задачи выполняются последовательно в изолированных директориях (допускаются разные git-репозитории).
7. **Модель песочницы без Docker.** Изоляция опирается на 1-коммитный git + копию домашней директории провайдера с `permissions.deny`, без разделения учётных записей ОС.

---

## 2. Карта модулей и ключевых классов

| Модуль | Пакет / файлы | Ответственность |
|---|---|---|
| `bench-contract` | `ru.bench.contract`: `CaseSpec`, `SuiteSpec`, `ExpectedRed`, `ReportSource`, `LoadedCase`, `CaseLoader`, `Strings` | Единый строгий контракт `/cases/<task>/case.json` (Fail Fast на неизвестных полях, дубликатах ключей, traversal) и общие строковые хелперы |
| `bench-runner` | `BenchRunnerApp` | CLI Picocli: подкоманды `run` и `validate` (`--config` опционален, если в кейсах есть `repoUrl`), явная регистрация всех SPI-реализаций |
| | `ru.bench.runner.core`: `CaseRunner`, `BaselineValidator` | Оркестрация `run` / `validate`, проверка предметно красного Preflight до агента |
| | `ru.bench.runner.git`: `GitSnapshotBuilder` | Кэш/fetch по `repoUrl` + `branch`, валидация предка `baseCommit..solutionCommit`, экспорт через `git archive --format=zip -0`, `diff -z --no-renames`, 1-коммитный git (`add -A -f`), независимый `git diff --no-index` |
| | `ru.bench.runner.maven`: `MavenRunner`, `SurefireXmlParser` | Запуск Maven (`-DskipTests=false`, `-Dsurefire.failIfNoSpecifiedTests=false`, `-s`, `mavenPassThroughEnv`), точная классификация `TEST_COMPILE_ERROR` vs `BUILD_ERROR`, XXE-safe StAX парсер XML с дедупликацией дублей |
| | `ru.bench.runner.sandbox`: `SandboxManager`, `ProcessExecutor`, `FileOps` | Изолированный запуск CLI и хостовых утилит, Windows `PATH`/`PATHEXT` + `cmd.exe`, чистка дерева потомков, безопасные файловые операции и ретраи удаления на Windows |
| | `ru.bench.runner.provider`: `GigaCodeProvider`, `QwenStreamJsonParser`, `StubProvider` | Подготовка профиля провайдера в песочнице (поиск `GIGACODE_HOME`, копирование без сессий/памяти/кэша, merge `permissions.deny`, проброс env только для активных MCP) и парсинг `stream-json` |
| | `ru.bench.runner.suite`: `FileSuitePreparer` | Универсальное скрытие `BASE`-тестов, переключение `toggleJsonField` в JSON, overlay |
| | `ru.bench.runner.trace`: `NdjsonTraceSink`, `SecretScrubber` | Потоковая запись `trace.ndjson` с маскированием токенов (Bearer, JSON, вложенный экранированный JSON, `KEY=VALUE`) |
| | `ru.bench.runner.report`: `JsonReportWriter`, `HtmlReportWriter` + `resources/report/index.html` | `summary.json`, `result.json` и самодостаточный XSS-безопасный `index.html` |
| | `ru.bench.runner.config`: `RunnerConfig`, `RepoEntry`, `GigaCodeConfig`, `PathResolver` | Конфигурация раннера, репозиториев и провайдеров |
| | `ru.bench.runner.model`: `CaseRun`, `SuiteRun`, `TestRow`, `AgentRun`, `AgentTask`, `SandboxPolicy`, `TraceEvent` | Неизменяемые модели результатов (Java `record`) |
| `bench-collector` | `ru.bench.collector.BenchCollectorApp` | Каркас сборщика исторических задач в `/cases/<task>/` (этап v2) |

---

## 3. Точки расширения (`ru.bench.runner.spi`)

Новые реализации добавляются в пакет `ru.bench.runner` и регистрируются явно в `BenchRunnerApp` (без Spring / ServiceLoader-магии):

- `AgentProvider` — CLI-провайдер агента (`GigaCodeProvider`, `StubProvider`). Свои настройки читает из `providers.<id>` в `runner-config.json`.
- `TestSuitePreparer` — скрытие тестов от агента и подготовка перед запуском (`FileSuitePreparer`).
- `TestReportParser` — парсер отчёта тестов (`SurefireXmlParser`). Для самописных фреймворков со своим детальным отчётом по JSON-сценариям добавляется новая реализация сюда.
- `ReportWriter` — генератор итогового отчёта (`JsonReportWriter`, `HtmlReportWriter`).
- `TraceSink` — потоковая запись событий трейса (`NdjsonTraceSink`).

---

## 4. Жизненный цикл `run` и `validate`

1. `CaseLoader` строго валидирует `case.json` (`jiraKey` по умолчанию берётся из имени папки кейса).
2. `GitSnapshotBuilder.ensureRepoAndCommits` готовит зеркало (локальное или bare-кэш в `runnerPrivateRoot/mirrors`), при необходимости делает `git fetch` по `repoUrl` + `branch`, вычисляет `baseCommit` (`solutionCommit^1`, если не указан) и проверяет, что `baseCommit` — предок `solutionCommit`.
3. `exportCommitTree` экспортирует `baseCommit` через `git archive`.
4. **Preflight (ДО агента):** для каждого сьюта с `checkRedBeforeAgent=true` прогоняется Maven на `baseCommit`. `BaselineValidator` требует предметного падения (assertion `FAILED` или совпадение явного `baselineRed`); неожиданный `ERROR` даёт `PREFLIGHT_ERROR`, зелёный baseline — `SKIPPED_BASELINE_NOT_RED`.
5. `buildCleanAgentRepo` удаляет `BASE`-тесты, проверяет их физическое отсутствие и собирает 1-коммитный git (`git add -A -f` + `verifySingleCommitCleanStore`).
6. Далее ветвление:
   - **`validate`:** без запуска агента экспортируется `solutionCommit` и прогоняются **все** сьюты кейса (`VALIDATE_SOLUTION`). Кейс валиден (`PASSED`), только если Preflight красный и все сьюты на `solutionCommit` зелёные.
   - **`run`:** запускается агент в `SandboxManager`, снимается независимый `agent.patch` через `git diff --no-index`, затем для каждого сьюта в отдельной папке применяются все правки агента, поверх накатываются доверенные тесты (`BASE` / `SOLUTION` / `OVERLAY`) и запускается Maven (`EVAL`).

### Формат ключей тестов в `case.json`

- Обычный проект (корень `.`): `"ru.demo.OrderTest#calculatesLimit"`
- Многомодульный проект: `"service::ru.demo.OrderServiceTest#addsFee"`
- Парсинг и нормализация идут через единые `Strings.formatTestId(...)` и `Strings.normalizeTestId(...)`.

---

## 5. Правила работы с кодом

### Стек и стиль Java 17
- Компиляция строго с `--release 17` и `-Xlint:all,-processing -Werror` — **ноль предупреждений** в main и test коде.
- Для моделей и конфигов использовать `record` с валидацией в compact constructor и неизменяемыми коллекциями (`List.copyOf` / `Set.copyOf` / `Map.copyOf`).
- Для nullable-полей и параметров использовать `org.jspecify.annotations.Nullable`; не использовать `Optional` в полях `record`.
- Тексты ошибок, CLI и комментарии — на русском. Комментарии писать только там, где важно объяснить **«почему»**, не пересказывая очевидное «что».
- Не добавлять тяжёлые фреймворки (Spring, DI-контейнеры, лишние зависимости) без явной необходимости.

### DRY и переиспользование
- Строковые проверки и ключи тестов — только через `ru.bench.contract.Strings` (`normalizeBlank`, `requireNonBlank`, `defaultIfBlank`, `formatTestId`, `normalizeTestId`). Не копировать `requireNonBlank` / `trimToNull` в новые классы.
- Регистронезависимый поиск env-переменных — только через `ProcessExecutor.findEnvIgnoreCase(...)`.
- Формирование JSON в коде и тестах — через Jackson `ObjectMapper` (`createObjectNode()`), а не конкатенацией строк с путями (на Windows `\` ломает сырой JSON).

### Кроссплатформенность (Windows + Linux)
- Все пути — через `java.nio.file.Path`, нормализация разделителей для glob/git — `'/'`.
- Внешние команды запускать через `ProcessExecutor.adaptCommandForOs(...)` (разрешение `.cmd`/`.bat` через `PATH`/`PATHEXT`).
- Удаление временных директорий — через `FileOps.deleteRecursively(...)` (ретраи под блокировки файлов Windows, без `setWritable(true)` на симлинках).
- Тесты обязаны работать и на Windows, и на Unix: не зашивать POSIX-only `/bin/sh` без Windows-ветки (`.cmd`), а тесты с `Files.createSymbolicLink` защищать через `Assumptions.assumeTrue` при отсутствии прав на симлинки.

### Безопасность и Fail Fast
- Не пробрасывать хостовые `GIGACODE_HOME`, `SSH_AUTH_SOCK`, `NEXUS_*` и секреты в песочницу агента без явной конфигурации; для `mcpServers` собирать `$VAR`/`${VAR}` строго после фильтрации `allowedMcps` / `excludedMcps`.
- Весь вывод агента и патч, попадающие в `trace.ndjson` и `index.html`, прогонять через `SecretScrubber.scrub(...)` с сохранением валидности JSON.
- В `index.html` рендерить данные строго через DOM `textContent` и экранировать `< > &` при встраивании JSON (без `innerHTML`).
- При добавлении/изменении `FileOps` или распаковки архивов всегда проверять границы корня через `FileOps.resolveSafe(...)` и пропускать симлинки.
- Не коммитить `target/`, `.idea/`, `work/`, `runs/`, `runner-config.json` и любые реальные токены/пути разработчика.

---

## 6. Обязательная проверка перед завершением задачи

```bash
mvn -B clean test package
java -jar bench-runner/target/bench-runner.jar --help
java -jar bench-runner/target/bench-runner.jar validate --help
java -jar bench-runner/target/bench-runner.jar run --help
```

- Сборка и все тесты (`bench-contract` + `bench-runner`) должны завершаться с `BUILD SUCCESS` и 0 предупреждений компилятора.
- Перед коммитом проверить `git status` и `git diff --stat`.
