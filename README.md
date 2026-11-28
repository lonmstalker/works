# bench-agent

Корпоративный бенчмарк для агентов-разработчиков на **Java 17 + Maven** (Windows и Linux, без Docker и без мока MCP).

## Модули

| Модуль | Назначение |
|---|---|
| `bench-contract` | Единый формат кейса `/cases/<task>/case.json` (`repoUrl`, `branch`, `baseCommit`, `solutionCommit`, универсальные `suites`) и строгий `CaseLoader` |
| `bench-runner` | Песочница, 1-коммитный чистый Git, режимы `validate` и `run`, Maven ДО/ПОСЛЕ, парсер Surefire XML, трейс и HTML-отчёт |
| `bench-collector` | Сборщик кейсов из Git/Jira в формат `/cases/<task>/` (каркас под v2) |

## Быстрая сборка и запуск

```bash
mvn test package
```

1. Создай кейс `cases/<JIRA-KEY>/case.json` по образцу [cases/DEMO-1/case.json](cases/DEMO-1/case.json) (укажи `repoUrl`, `branch`, `baseCommit`, `solutionCommit` и нужные тестовые наборы в `suites` — unit, shift-left, integration или любые другие).
2. Сначала провалидируй кейс **без запуска агента** (проверит красный `baseCommit` для `BASE`-сьютов, чистоту скрытия в 1-коммитном git и зелёный эталон на `solutionCommit`):

```bash
java -jar bench-runner/target/bench-runner.jar validate \
  --cases cases \
  --out runs/validate \
  DEMO-1
```

3. Запусти агента (флаг `--config` опционален, если в кейсах указан `repoUrl`; для локальных зеркал, корпоративного `settings.xml` и настроек GigaCode скопируй `runner-config.example.json` -> `runner-config.json`):

```bash
java -jar bench-runner/target/bench-runner.jar run \
  --config runner-config.json \
  --cases cases \
  --provider gigacode \
  --out runs/latest \
  DEMO-1
```

Если не указывать имена кейсов, прогонятся все подпапки `--cases` последовательно (в отдельных рабочих папках, допускаются разные git-репозитории; один битый кейс не остановит остальные).

## Главное под капотом

- **Универсальные тестовые наборы (`suites`):** ядро не привязано к `shift-left` — любой набор (`unit`, `shift-left`, `integration`) задаёт `source` (`BASE` | `SOLUTION` | `OVERLAY`) и `checkRedBeforeAgent`. Для `source=SOLUTION` тестовые файлы автоматически извлекаются из `solutionCommit` по diff `baseCommit..solutionCommit` (ручная папка `unit/` в кейсе не нужна).
- **Скрытие всей цепочки решения и защита тестов:** агент получает 1-коммитный чистый git из `baseCommit` (без истории решения и без `BASE`-тестов задачи). При оценке переносятся **все** изменения агента (включая `pom.xml`, миграции и конфиги), а поверх них накатываются доверенные тесты из `solutionCommit` / `baseCommit`.
- **Надёжная работа с Git и Maven:** авто-кэш и `git fetch` по `repoUrl` + `branch`, экспорт коммитов через `git archive` (без временных `.git` и проблем Windows с read-only pack-файлами), независимый `git diff --no-index` для `agent.patch`, принудительные `-DskipTests=false` и `-Dsurefire.failIfNoSpecifiedTests=false` для многомодульных проектов, поддержка корпоративных `mavenSettings` (`-s`) и `mavenPassThroughEnv`.
- **Песочница без Docker (Windows и Linux):** 1-коммитный чистый git + скопированный профиль провайдера с `permissions.deny` (при `homeTemplate: null` [GigaCodeProvider](bench-runner/src/main/java/ru/bench/runner/provider/GigaCodeProvider.java) сам находит `GIGACODE_HOME` и копирует окружение без сессий/памяти/кэша). Разделение прав на уровне разных учётных записей ОС не используется (рассчитано на простой запуск под текущим пользователем).
- **Отчёт:** самодостаточный `index.html` (открывается двойным кликом с диска), `summary.json`, `result.json`, `trace.ndjson` (thinking + tool calls, токены маскируются), `agent.patch` и логи Maven.

## 5 точек расширения (`ru.bench.runner.spi`)

- `AgentProvider` — CLI-провайдер (`GigaCodeProvider`, `StubProvider`).
- `TestSuitePreparer` — скрытие/подготовка любых тестовых наборов (`FileSuitePreparer`).
- `TestReportParser` — парсер отчёта (`SurefireXmlParser`).
- `ReportWriter` — формат отчёта (`HtmlReportWriter`, `JsonReportWriter`).
- `TraceSink` — потоковая запись трейса (`NdjsonTraceSink`).
