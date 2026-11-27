# bench-agent

Корпоративный бенчмарк для агентов-разработчиков на **Java 25 + Maven** (Windows и Linux, без Docker и без мока MCP).

## Модули

| Модуль | Назначение |
|---|---|
| `bench-contract` | Общий формат кейса `/cases/<task>/case.json` и строгий `CaseLoader` |
| `bench-runner` | Песочница, чистый 1-коммитный Git, Maven ДО/ПОСЛЕ, парсер Surefire XML, трейс и HTML-отчёт |
| `bench-collector` | Сборщик кейсов из Git/Jira в формат `/cases/<task>/` (каркас под v2) |

## Быстрая сборка и запуск

```bash
mvn test package
cp runner-config.example.json runner-config.json
```

1. В `runner-config.json` укажи `repos.<repoId>.mirrorPath` (путь к локальному git-зеркалу сервиса).
2. Создай папку кейса `cases/<JIRA-KEY>/case.json` по образцу [cases/DEMO-1/case.json](cases/DEMO-1/case.json) (укажи реальный `baseCommit`, пути скрытия shift-left и unit-тесты в `cases/<JIRA-KEY>/unit/`). Для многомодульных Maven-проектов добавляй в `mavenArgs` флаг `-Dsurefire.failIfNoSpecifiedTests=false` вместе с целевым модулем/тестом.
3. Запусти проверку пайплайна без LLM (`--provider stub`) или на живом GigaCode CLI:

```bash
java -jar bench-runner/target/bench-runner.jar run \
  --config runner-config.json \
  --cases cases \
  --provider gigacode \
  --out runs/latest \
  DEMO-1
```

Если не указывать имена кейсов, прогонятся все подпапки `--cases` последовательно (разные рабочие папки, допускаются разные git-репозитории; один битый `case.json` не остановит остальные).

## Главное под капотом

- **Короткий `case.json` (~20 строк):** `jiraKey` берётся из имени папки, отчёты Surefire/Failsafe подключаются по умолчанию, `assetsDir` для shift-left опционален.
- **Песочница без Docker (Windows и Linux):** агент получает 1-коммитный чистый git без будущей истории и без целевых тестов, плюс скопированный профиль провайдера с `permissions.deny`. Разделение прав на уровне разных учётных записей ОС не используется (рассчитано на простой запуск под текущим пользователем разработчика).
- **Shift-left (1 Java-тест с папками JSON):** [FileShiftLeftAdapter](bench-runner/src/main/java/ru/bench/runner/shiftleft/FileShiftLeftAdapter.java) прячет указанные пути (`hidePaths` + `scenarioPaths` + `hide-paths.txt`) до создания git агента и включает их на `Preflight` / `Eval`. Если ваш фреймворк пишет свой детальный отчёт по JSON-сценариям — добавляется 1 реализация `TestReportParser`.
- **Локально переопределённый `GIGACODE_HOME`:** при `homeTemplate: null` [GigaCodeProvider](bench-runner/src/main/java/ru/bench/runner/provider/GigaCodeProvider.java) сам находит `GIGACODE_HOME` из окружения ОС, копирует всё окружение (`skills/`, `rules/`, `agents/`, `GIGACODE.md`, auth, `settings.json`) кроме папок сессий/памяти/кэша и переписывает `settings.json` внутри песочницы.
- **Разные провайдеры = разные конфиги пермишшнов и MCP:** настройки провайдера живут в `providers.<id>` в `runner-config.json`; общий `SandboxPolicy` передаётся в `AgentProvider.prepare(...)`.
- **Отчёт:** самодостаточный `index.html` (открывается с диска двойным кликом), `summary.json`, `result.json`, `trace.ndjson` (thinking + tool calls, токены маскируются), `agent.patch` и логи Maven.

## 5 точек расширения (`ru.bench.runner.spi`)

- `AgentProvider` — CLI-провайдер (`GigaCodeProvider`, `StubProvider`).
- `ShiftLeftTestAdapter` — скрытие/включение shift-left (`FileShiftLeftAdapter`).
- `TestReportParser` — парсер отчёта (`SurefireXmlParser`).
- `ReportWriter` — формат отчёта (`HtmlReportWriter`, `JsonReportWriter`).
- `TraceSink` — потоковая запись трейса (`NdjsonTraceSink`).
