# Redmine (support.luxsoft.by)

> Вынесено из [AGENTS.md](../AGENTS.md). Читать **только по необходимости** — до первого обращения к Redmine в сессии.

База: `http://support.luxsoft.by` (протокол **HTTP**, внутренний хост — `WebFetch` извне не работает). Ключ из переменной окружения `REDMINE_API_KEY` передавать заголовком `X-Redmine-API-Key` (не через `key=...` в URL; ключ не логировать, не печатать в чат и не сохранять в файлы репозитория). Если в окружении подключён read-only MCP-инструмент `redmine_issue`, для чтения задачи предпочитать его.

## Чтение, поиск и вложения (Bash)

```bash
# Задача (journals — комментарии/история, attachments — вложения с content_url, relations, children)
curl -sS -H "X-Redmine-API-Key: $REDMINE_API_KEY" \
  "http://support.luxsoft.by/issues/<ID>.json?include=journals,attachments,relations,children"

# Поиск с пагинацией (limit <= 100, offset)
curl -sS -H "X-Redmine-API-Key: $REDMINE_API_KEY" \
  "http://support.luxsoft.by/issues.json?project_id=<slug>&status_id=1&limit=100"

# Скачивание вложения
curl -sS -H "X-Redmine-API-Key: $REDMINE_API_KEY" \
  "http://support.luxsoft.by/attachments/download/<attachment_id>/<filename>" -o <filename>
```

Ключевые поля `issue`: `subject`, `description`, `project.name`, `tracker.name`, `status.name`, `priority.name`, `author.name`, `assigned_to.name`, `parent.id`, `journals[].notes` / `details[]`, `custom_fields[]`.

**В Windows PowerShell 5.1:** вызывать `curl.exe` (не алиас `curl`), переменную читать как `$env:REDMINE_API_KEY`, без `\`-переносов строк; любое JSON-тело `PUT`/`POST` (включая голую смену статуса — оговорка про inline `-d` в [REDMINE-PAYLOAD.md](REDMINE-PAYLOAD.md) относится только к Bash) передавать **только через UTF-8 файл**, а аргумент `@файл` в `--data-binary` всегда брать в кавычки (`"@payload.json"`, `"@<file>"` при загрузке вложения): inline `-d '{"issue":...}'` в PowerShell 5.1 теряет внутренние двойные кавычки, а `@` без кавычек разбирается как splatting.

## Завершение задачи: комментарий + статус «Решена» (`status_id=3`)

После того как изменения закоммичены **и в задачу добавлен комментарий** с кратким описанием для клиента (без имён свойств/модулей и номеров ревизий — только видимые пользователю элементы), **сразу предложить** перевести задачу в **«Решена»** (`status_id=3`, список статусов — `GET /issue_statuses.json`; клиент далее сам закрывает или возвращает задачу).

```bash
curl -sS -X PUT -H "X-Redmine-API-Key: $REDMINE_API_KEY" -H "Content-Type: application/json" \
  -d '{"issue":{"status_id":3}}' "http://support.luxsoft.by/issues/<ID>.json"
```

Отправка комментария с кириллицей / переводами строк и вложениями (в т.ч. комментарий + `status_id: 3` одним `PUT` через `payload.json` — когда пользователь уже согласился на перевод) — в [REDMINE-PAYLOAD.md](REDMINE-PAYLOAD.md).
