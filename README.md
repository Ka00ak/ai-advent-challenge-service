# «Второй мозг»

Сервис личных заметок с AI-агентом внутри продукта на Kotlin Multiplatform:
общие контракты и API-клиент, Ktor-бэкенд с инструментами и подтверждением изменений,
RAG-поиск по заметкам, SQLite-хранилище, общий тёмный Compose UI для веба и Android,
а также мониторинг (Prometheus + Grafana) и агент-наблюдатель с отчётами и алертами в Telegram.

```
shared/       KMP: DTO, ApiRoutes, ApiClient, платформенные expect/actual
server/       Ktor JVM: доменное ядро заметок, SQLite, инструменты агента,
              pending-подтверждения, RAG, метрики /metrics, внутренняя аналитика,
              вызов DeepSeek или mock-режим
observer/     JVM-сервис агента-наблюдателя: Prometheus HTTP API + analytics API,
              LLM tool-loop / mock-режим, сводки по расписанию, алерты, Telegram-бот
composeApp/   Compose Multiplatform: общий тёмный UI (оранжевый акцент) для wasm и Android,
              вкладка «Мониторинг» с живыми метриками и вопросами наблюдателю
deploy/       Dockerfile, docker-compose.yml (app + observer + Prometheus + Grafana + Caddy),
              Caddyfile, monitoring/ (provisioned дашборд и datasource), bootstrap.sh, .env.example
.github/      GitHub Actions: тесты, wasm, APK, сборка образа и деплой на VPS
```

Один и тот же сценарий работы с заметками и агентом проходит через все три слоя:

```
Web (wasmJs) ─┐
              ├─ shared.ApiClient ──▶ Ktor /api/notes + /api/ai/chat
Android ──────┘                              │
                                             ├─ AgentService (LLM ↔ tool calls)
                                             ├─ ToolRegistry (чтение + изменения)
                                             ├─ PendingAction (подтверждение изменений)
                                             ├─ RagService (чанки заметок + RAG)
                                             └─ SQLite (data/secondbrain.db)
```

## Что уже работает

- **Заметки**: создание, просмотр, поиск, фильтр по тегу, архивирование, удаление.
- **Хранилище SQLite**: заметки, история диалогов, отложенные действия, чанки для RAG,
  журналы `ai_runs` / `tool_calls` (задел под день 33). Схема создаётся автоматически
  при старте, WAL и `foreign_keys` включены.
- **AI-агент**: `POST /api/ai/chat` — модель сама выбирает инструменты и аргументы,
  бэкенд выполняет вызовы и возвращает результат в модель.
  - чтение: `search_notes`, `get_note`, `count_notes`, `list_tags`;
  - изменение: `create_note`, `update_note`, `archive_note`, `add_tags`.
- **Подтверждение изменений**: мутирующий инструмент не выполняется сразу — сервер
  сохраняет `PendingAction` и возвращает карточку в UI. Действие выполняется только после
  `POST /api/ai/actions/{id}/confirm`; `cancel` отменяет его. Повторное подтверждение не
  выполняет операцию дважды.
  - За один запрос можно подготовить несколько действий: например, «Создай 10 заметок на
    тему …» вернёт 10 независимых карточек в `pendingActions`; подтверждать/отменять их
    можно по отдельности и параллельно.
- **RAG**: заметки режутся на чанки при создании/обновлении, перед ответом ищутся
  релевантные фрагменты и подмешиваются в системный промпт, в ответе возвращаются
  `sources` со ссылками на заметки, `score` и поля `ragMode` / `ragQuery`. В UI для каждого
  ответа агента показывается отдельная панель «RAG-поиск по заметкам → контекст в системном
  промпте» с запросом, режимом, числом фрагментов и сниппетами (даже если совпадений 0).
  Без ключа эмбеддингов работает лексический поиск.
- **Уточняющие вопросы и ошибки**: если данных не хватает, агент спрашивает уточнение;
  если инструмент вернул ошибку — сообщает о проблеме и не выдумывает результат.
  `ApiClient` проверяет HTTP-статус и разбирает `ApiError`, поэтому ошибки сервера
  показываются понятным текстом, а не ошибкой десериализации ответа.
- **Mock-режим**: без `DEEPSEEK_API_KEY` сервер использует детерминированный локальный
  агент с тем же протоколом tool calls — удобно для локальной проверки и записи видео.
- **Наглядный UI**: тёмная тема с оранжевым акцентом, трассировка каждого tool call
  (`args`, статус, `result`, длительность), карточка подтверждения, источники RAG,
  статус сервера (AI, SQLite, RAG, количество заметок). Один и тот же UI в вебе и Android.
- **Мониторинг (день 33)**:
  - каждый AI-запрос пишется в `ai_runs` со стоимостью, токенами, латентностью,
    статусом (`ok` / `degraded` / `error`), `error_code`, числом LLM-вызовов,
    ретраями и признаком повторного запроса;
  - каждый вызов модели — в `llm_calls` (включая неудачные попытки и ретраи);
  - `GET /metrics` в формате Prometheus: запросы/ошибки, токены, стоимость,
    латентность (гистограмма), tool calls, ошибки инструментов, ретраи, повторы, `up`;
  - **Prometheus + Grafana** поднимаются тем же `docker compose`, дашборд и datasource
    provisioning-ом из `deploy/monitoring/` (ручная настройка не нужна);
  - в веб-UI появилась вкладка **«Мониторинг»**: живые карточки расхода/ошибок/латентности,
    топ дорогих и медленных запросов, инструменты, ошибки и чат с агентом-наблюдателем;
  - **агент-наблюдатель** (`observer`) сам ходит в Prometheus HTTP API и внутренний
    read-only API аналитики, отвечает на вопросы только по метрикам, присылает
    сводку по расписанию и алерты (всплеск ошибок, дневной бюджет, недоступность app)
    в Telegram; при отсутствии ключа LLM работает детерминированный mock-режим.
- **Деплой**: Docker + Caddy, SQLite на volume `sqlite_data`, monitoring-стек и observer
  в том же compose, автодеплой на VPS.

### API

| Метод | Путь | Назначение |
|---|---|---|
| `GET` | `/api/health` | статус сервиса, режим AI, хранилище, RAG, количество заметок |
| `GET` | `/api/notes?query=&tag=&includeArchived=` | список заметок с поиском и фильтром |
| `POST` | `/api/notes` | создать заметку (`NoteDraft`) |
| `GET` | `/api/notes/{id}` | получить заметку |
| `PUT` | `/api/notes/{id}` | обновить заметку |
| `POST` | `/api/notes/{id}/archive` | архивировать заметку |
| `DELETE` | `/api/notes/{id}` | удалить заметку |
| `GET` | `/api/tags` | все теги активных заметок |
| `POST` | `/api/ai/chat` | сообщение агенту: вопрос, вызовы инструментов, `pendingAction`, `sources` |
| `POST` | `/api/ai/actions/{id}/confirm` | подтвердить изменяющее действие |
| `POST` | `/api/ai/actions/{id}/cancel` | отменить изменяющее действие |
| `GET` | `/api/monitoring/overview?period=15m\|1h\|24h\|7d` | сводка/топы/ошибки/инструменты для вкладки «Мониторинг» |
| `POST` | `/api/monitoring/ask` | прокси к агенту-наблюдателю: вопрос о состоянии сервиса |
| `GET` | `/metrics` | метрики Prometheus (закрыт снаружи в Caddy, скрапится внутри compose) |
| `GET` | `/internal/analytics/*` | внутренний read-only API для observer (`X-Internal-Token`): `summary`, `top`, `tools`, `errors`, `runs/{requestId}` |

Ошибки возвращаются в едином формате `ApiError(code, message)`.

Пример ответа `POST /api/ai/chat`:

```json
{
  "conversationId": "…",
  "answer": "Нужно ваше подтверждение: Создать заметку «Итог: Альфа»…",
  "model": "mock",
  "mode": "mock",
  "toolCalls": [
    {
      "tool": "search_notes",
      "argumentsSummary": "{\"query\":\"Альфа\",\"limit\":5}",
      "status": "ok",
      "resultSummary": "Найдено заметок: 2",
      "durationMs": 3
    },
    {
      "tool": "create_note",
      "argumentsSummary": "{\"title\":\"Итог: Альфа\",…}",
      "status": "pending_confirmation",
      "resultSummary": "Ожидает подтверждения пользователя"
    }
  ],
  "pendingAction": {
    "id": "…",
    "tool": "create_note",
    "summary": "Создать заметку «Итог: Альфа» с тегами #итоги (текст 123 символов)",
    "arguments": "{\"title\":\"Итог: Альфа\",…}",
    "expiresAt": "…"
  },
  "sources": [
    { "noteId": "…", "title": "Проект Альфа: созвон", "snippet": "…" }
  ]
}
```

## Требования

- JDK 17 (для сборки Android и сервера).
- Android SDK с `platforms;android-36` — только для сборки APK.
  Путь можно задать через `ANDROID_HOME` или `local.properties` (`sdk.dir=...`).
- Docker — опционально, для проверки деплоя.
- Gradle Wrapper скачает Gradle 8.14.3 сам.

## 1. Запуск бэкенда

```bash
# Mock-режим (без ключа модели) — агент, инструменты, подтверждения и RAG работают локально:
./gradlew :server:run

# С реальной моделью DeepSeek:
export DEEPSEEK_API_KEY=sk-...
./gradlew :server:run
```

Сервер слушает `http://localhost:8081`. SQLite-файл по умолчанию — `data/secondbrain.db`
(каталог создаётся автоматически). Проверка и сценарии:

```bash
curl http://localhost:8081/api/health

curl -X POST http://localhost:8081/api/notes \
  -H 'Content-Type: application/json' \
  -d '{"title":"Проект Альфа: созвон","body":"Обсудили сроки запуска проекта Альфа","tags":["работа","проект"]}'

# Вопрос с RAG и инструментами:
curl -X POST http://localhost:8081/api/ai/chat \
  -H 'Content-Type: application/json' \
  -d '{"message":"Что у меня в заметках про проект Альфа?","client":"curl"}'

# Два инструмента подряд + подтверждение изменения:
curl -X POST http://localhost:8081/api/ai/chat \
  -H 'Content-Type: application/json' \
  -d '{"message":"Найди заметки про Альфа и создай заметку с итогом","client":"curl"}'

# Затем подтвердить действие из ответа (pendingAction.id):
curl -X POST http://localhost:8081/api/ai/actions/<ACTION_ID>/confirm
```

Демонстрация отказа инструмента (после перезапуска сервера с переменной):

```bash
TOOL_FAILURE_INJECTION=search_notes ./gradlew :server:run
# В чате: «Найди заметки про проект» → агент сообщит об ошибке и не выдумает результат.
```

Переменные окружения сервера:

| Переменная | По умолчанию | Назначение |
|---|---|---|
| `PORT` | `8081` | порт сервера |
| `DATABASE_PATH` | `data/secondbrain.db` | файл SQLite (в Docker: `/data/secondbrain.db`) |
| `DEEPSEEK_API_KEY` | — | ключ модели; пусто = mock-режим |
| `DEEPSEEK_BASE_URL` | `https://api.deepseek.com` | OpenAI-совместимый base URL |
| `DEEPSEEK_MODEL` | `deepseek-flash` | имя модели |
| `EMBEDDING_API_KEY` | — | ключ OpenAI-совместимого `/embeddings`; пусто = лексический RAG |
| `EMBEDDING_BASE_URL` | `https://api.openai.com/v1` | base URL эмбеддингов |
| `EMBEDDING_MODEL` | `text-embedding-3-small` | модель эмбеддингов |
| `PENDING_TTL_MINUTES` | `10` | время жизни карточки подтверждения |
| `MAX_AGENT_STEPS` | `14` | лимит шагов tool-loop на один запрос |
| `MAX_PENDING_ACTIONS` | `12` | максимум карточек подтверждения за один запрос |
| `TOOL_FAILURE_INJECTION` | — | имена инструментов через запятую для имитации отказа (демо/тесты) |
| `CORS_ALLOWED_HOSTS` | localhost/127.0.0.1/10.0.2.2 | разрешённые хосты CORS через запятую; `*` = все |
| `WEB_DIR` | — | каталог собранного веба для раздачи статики |
| `MODEL_INPUT_USD_PER_1M` | `0.27` | цена prompt-токенов модели, USD за 1M |
| `MODEL_OUTPUT_USD_PER_1M` | `1.10` | цена completion-токенов модели, USD за 1M |
| `MAX_LLM_RETRIES` | `1` | число повторных попыток вызова LLM (ретраятся 429/5xx/сеть) |
| `LLM_RETRY_DELAY_MS` | `250` | пауза перед повтором вызова LLM |
| `INTERNAL_API_TOKEN` | — | токен для `/internal/analytics/*` и запросов app→observer |
| `OBSERVER_URL` | — | адрес observer для прокси `/api/monitoring/ask` (в compose: `http://observer:8082`) |

## 2. Веб

### Production-предпросмотр локально

```bash
./gradlew :composeApp:wasmJsBrowserDistribution
WEB_DIR="$PWD/composeApp/build/dist/wasmJs/productionExecutable" ./gradlew :server:run
```

Открыть <http://localhost:8081>.

### Dev-режим

В одном терминале сервер (`./gradlew :server:run` на 8081), во втором:

```bash
./gradlew :composeApp:wasmJsBrowserDevelopmentRun
```

Webpack поднимет веб на `http://localhost:8080`; `shared` сам подставит API
`http://localhost:8081`.

### Сценарии для проверки/видео (mock-режим работает без ключа)

1. **RAG**: создайте заметку про проект/отпуск и спросите «Что у меня в заметках про …?» —
   в ответе будет панель «RAG-поиск по заметкам → контекст в системном промпте» с запросом,
   режимом, числом фрагментов, score и сниппетами источников.
2. **Два инструмента подряд**: «Найди заметки про Альфа и создай заметку с итогом» —
   в трассировке появятся `search_notes` (OK) и `create_note` (ЖДЁТ ПОДТВЕРЖДЕНИЯ),
   в карточке — кнопки «Подтвердить / Отменить». После подтверждения заметка появится
   слева, а в чате — `create_note` со статусом «ВЫПОЛНЕНО».
3. **Пакет заметок**: «Создай 10 заметок на тему «Планирование отпуска»» — агент подготовит
   10 карточек подтверждения; каждую можно подтвердить или отменить отдельно, в том числе
   нажимать «Подтвердить» на нескольких карточках подряд, пока другие ещё выполняются.
4. **Нехватка данных**: «Создай заметку» — агент задаст уточняющий вопрос; ответьте,
   например, «Созвон с командой — обсудили сроки», и он предложит создать заметку.
5. **Отказ инструмента**: запустите сервер с `TOOL_FAILURE_INJECTION=search_notes`
   и задайте вопрос про заметки — агент сообщит об ошибке инструмента без выдуманного ответа.
6. **Веб и Android**: один и тот же сценарий на обоих клиентах использует общий `ApiClient`
   и общий Compose UI.

## 2.1. Мониторинг и агент-наблюдатель (день 33)

### Что видно в веб-версии

В шапке веб-клиента есть вкладка **«Мониторинг»** — она не требует Grafana или SSH:

- карточки: запросы, доля ошибок, расход `$`, токены, латентность p50/p95, LLM-вызовы,
  ретраи, повторные запросы, вызовы инструментов;
- «Самые дорогие» и «Самые медленные» запросы с `request_id`, моделью, стоимостью,
  статусом и `error_code`;
- разбивка ошибок (run и tool) с примерами `request_id`;
- статистика по инструментам;
- блок **«Агент-наблюдатель»**: можно нажать «Что происходит?» / «Сводка» / «Дорогие» /
  «Медленные» или задать свой вопрос. В ответе показываются использованные метрики
  (Evidence) и `toolsUsed`, так что видно: агент реально сходил в API метрик;
- у сообщений, ошибок и ответа наблюдателя есть кнопка **«Копировать»** (и выделяемый
  текст): удобно скопировать текст ошибки или ответ для отладки.

Вкладка обновляется автоматически каждые 5 секунд. Для вопросов наблюдателю нужен
запущенный `observer` и `OBSERVER_URL` у сервера (в Docker Compose настроено сразу).

### Локальный запуск observer без Docker

```bash
# терминал 1: сервер (mock-режим, если DEEPSEEK_API_KEY пуст)
INTERNAL_API_TOKEN=dev-token OBSERVER_URL=http://127.0.0.1:8082 ./gradlew :server:run

# терминал 2: наблюдатель (mock-режим, если ключ пуст; отчёты без Telegram пишутся в лог)
INTERNAL_API_TOKEN=dev-token \
ANALYTICS_URL=http://127.0.0.1:8081 \
PROMETHEUS_URL=http://127.0.0.1:9090 \
OBSERVER_PORT=8082 \
./gradlew :observer:run
```

Проверка API наблюдателя:

```bash
curl http://localhost:8082/healthz
curl -X POST http://localhost:8082/ask \
  -H 'Content-Type: application/json' -H 'X-Internal-Token: dev-token' \
  -d '{"question":"Что происходит?","period":"1h"}'
```

### Стек на VPS

`deploy/docker-compose.yml` поднимает:

| Сервис | Назначение | Доступ |
|---|---|---|
| `app` | сервис + `/metrics` + `/internal/analytics/*` + прокси вопросов | через Caddy |
| `prometheus` | скрапит `app:8081/metrics`, хранит 30 дней | только внутренняя сеть |
| `grafana` | provisioned datasource и дашборд «Второй мозг — мониторинг AI-сервиса» | порт `GRAFANA_PORT` (по умолчанию `3001`) на VPS |
| `observer` | агент-наблюдатель, сводка по расписанию, алерты, Telegram-бот | только внутренняя сеть |
| `caddy` | TLS/HTTP, статика веба, блокирует `/metrics` и `/internal/*` | 80/443 |

Grafana опубликована наружу на порту `GRAFANA_PORT` (по умолчанию `3001`):

```text
http://<IP_VPS>:3001
```

Логин/пароль — `GRAFANA_ADMIN_USER` / `GRAFANA_ADMIN_PASSWORD` из `deploy/.env`
(обязательно смените пароль по умолчанию и при необходимости ограничьте порт firewall/security group).
Порт можно изменить переменной `GRAFANA_PORT` в `.env` и перезапуском `docker compose up -d grafana`.
При желании можно по-прежнему ходить через SSH-туннель:
`ssh -L 3001:127.0.0.1:3001 user@vps`, затем открыть `http://localhost:3001`.

На дашборде: запросы по статусам, доля ошибок, расход по моделям, токены,
латентность p50/p95, tool calls, ошибки по `error_code`, LLM-вызовы/ретраи/повторы,
`up{job="app"}` и `secondbrain_db_up`.

### Переменные observer (в `deploy/.env`)

| Переменная | По умолчанию | Назначение |
|---|---|---|
| `INTERNAL_API_TOKEN` | — | общий токен app↔observer; задайте в `.env` |
| `OBSERVER_DEEPSEEK_API_KEY` / `_BASE_URL` / `_MODEL` | fallback на `DEEPSEEK_*` | отдельный LLM для наблюдателя; удобно при демо поломки ключа у `app` |
| `TELEGRAM_BOT_TOKEN` | — | токен Telegram-бота; пусто = отчёты в лог `observer` |
| `TELEGRAM_CHAT_ID` | — | чат для сводок и алертов |
| `TELEGRAM_ALLOWED_CHAT_IDS` | = `TELEGRAM_CHAT_ID` | кому разрешено задавать вопросы боту (через запятую) |
| `REPORT_AT` | `09:00` | время ежедневной сводки |
| `REPORT_TZ` | `Europe/Moscow` | часовой пояс расписания |
| `REPORT_INTERVAL_MINUTES` | `0` | если > 0 — слать сводку с этим интервалом (удобно для демо) |
| `DAILY_BUDGET_USD` | `1.00` | дневной бюджет для алерта и отчёта |
| `ALERT_ERROR_RATE_PERCENT` | `10` | порог доли ошибок (`error+degraded`) |
| `ALERT_WINDOW_MINUTES` | `5` | окно расчёта доли ошибок |
| `ALERT_MIN_REQUESTS` | `5` | минимум запросов в окне, чтобы не алертить на 1 запрос |
| `ALERT_COOLDOWN_MINUTES` | `30` | анти-спам по одному алерту |
| `ALERT_CHECK_INTERVAL_SECONDS` | `30` | частота проверки алертов |
| `ALERT_STATE_FILE` | `observer-state/alert-state.json` | файл состояния (в compose — volume) |

### Telegram-бот наблюдателя

- `/report` — сводка за 24 часа (расход, токены, ошибки, топ дорогих/медленных, инструменты, бюджет);
- `/status` — быстрый разбор за последний час;
- любой текст — вопрос агенту: «что происходит?», «почему выросла стоимость вчера?»,
  «какие запросы самые медленные за неделю?», «доля ошибок за час».
- Алерты приходят сразу: всплеск ошибок, превышение дневного бюджета, `up{job="app"} == 0`.
- При старте observer также поднимает HTTP API `:8082` (`/healthz`, `/ask`, `/report`).
- Без `DEEPSEEK_API_KEY`/`OBSERVER_DEEPSEEK_API_KEY` наблюдатель отвечает детерминированно
  по тем же метрикам (mock-режим). Если LLM наблюдателя недоступен — есть fallback
  на детерминированный отчёт по метрикам.

### Сценарий проверки / записи видео

1. Поднять стек на VPS, открыть веб → вкладка «Мониторинг», отправить несколько запросов
   в чат AI-помощника, обновить вкладку (или подождать 5 секунд) — видны запросы, расход,
   латентность, инструменты.
2. Открыть Grafana `http://<IP_VPS>:3001` (порт `GRAFANA_PORT`) — те же метрики на дашборде.
3. В Telegram: `/report` или дождаться расписания; задать вопрос «что происходит?».
4. **Намеренная поломка №1 (ошибки инструмента):** в `deploy/.env` задать
   `TOOL_FAILURE_INJECTION=search_notes`, выполнить `docker compose up -d app`, отправить
   2–3 запроса про заметки. В веб-вкладке «Мониторинг» появится `degraded` и ошибка
   `tool:search_notes / tool_unavailable`, в Telegram придёт алерт (если сработал порог),
   а на вопрос наблюдателю он ответит по `errors_breakdown` с числами и кодом ошибки.
5. **Намеренная поломка №2 (неверный ключ модели):** задать в `.env` неверный
   `DEEPSEEK_API_KEY` (наблюдателю оставить отдельный валидный `OBSERVER_DEEPSEEK_API_KEY`
   или mock-режим), `docker compose up -d app`, отправить запросы. В метриках вырастет
   `status="error"`, `error_code="upstream_http_401"` (или `upstream_connect`), на дашборде
   и во вкладке «Мониторинг» виден всплеск; наблюдатель ответит с кодом ошибки и числом
   retry/запросов, не гадая.
6. **Бюджет:** временно выставить `DAILY_BUDGET_USD` меньше текущего расхода и применить
   `docker compose up -d observer` — observer пришлёт алерт «превышен дневной бюджет»
   при следующей проверке (до 30–60 секунд).
7. Вернуть `.env` в норму, `docker compose up -d`, убедиться в восстановлении.

## 3. Android

```bash
export ANDROID_HOME=/path/to/Android/Sdk
./gradlew :composeApp:assembleDebug
```

APK: `composeApp/build/outputs/apk/debug/composeApp-debug.apk`.

```bash
adb install -r composeApp/build/outputs/apk/debug/composeApp-debug.apk
```

Эмулятор Android видит хост-машину как `10.0.2.2`, поэтому по умолчанию
используется `http://10.0.2.2:8081`. Адрес API задаётся только при сборке
и не меняется из UI:

```bash
./gradlew :composeApp:assembleDebug -PsecondBrainApiUrl=http://192.168.1.10:8081
```

или через переменную окружения `SECOND_BRAIN_API_URL`
(в CI — GitHub Actions variable `SECOND_BRAIN_API_URL`).

Для физического устройства укажи IP компьютера в локальной сети или публичный
адрес сервера. Для веба адрес API по-прежнему определяется автоматически:
в dev-режиме — `http://localhost:8081`, в production — origin, с которого
раздаётся страница.

## Тесты

```bash
./gradlew :shared:jvmTest :server:test :observer:test
```

Покрыты: доменное ядро, SQLite-персистентность, RAG-поиск/переиндексация,
tool-loop с двумя инструментами подряд, уточняющий вопрос, подтверждение/отмена
и повторное подтверждение, отказ инструмента, сообщение об ошибке без выдумывания;
миграция SQLite v1→v2, стоимость/токены/ретраи/повторные запросы, `degraded` и
`error_code` инструментов, аналитика `summary/top/tools/errors`, формат Prometheus,
ответы наблюдателя только по метрикам и «недостаточно данных», алерты/cooldown/recovery,
сводка по расписанию.

## 4. Docker / VPS

```bash
cd deploy
cp .env.example .env
# заполнить DOMAIN, IMAGE, DEEPSEEK_API_KEY (если нужен live-режим),
# INTERNAL_API_TOKEN, GRAFANA_ADMIN_PASSWORD, TELEGRAM_* и при необходимости OBSERVER_DEEPSEEK_API_KEY
./bootstrap.sh
```

При первом запуске `bootstrap.sh` создаёт `.env` и просит его заполнить; после
заполнения повторный запуск соберёт образ и поднимет `app`, `observer`, `prometheus`,
`grafana` и `caddy`:

```bash
curl http://localhost/api/health
docker compose ps
```

- Если `DOMAIN` пуст, Caddy слушает `:80`.
- Если `DOMAIN=example.com` и DNS указывает на VPS, Caddy сам получит TLS.
- SQLite хранится на Docker volume `sqlite_data` (`/data/secondbrain.db`).
  Бэкап — копирование файла/volume.
- Prometheus и Grafana хранят данные в volumes `prometheus_data` / `grafana_data`;
  состояние алертов observer — в `observer_state`.
- Prometheus не открыт наружу — только внутри compose-сети. Grafana опубликована
  на `GRAFANA_PORT` (по умолчанию `3001`), логин/пароль — из `.env`.
- `restart: unless-stopped` + включённый Docker daemon поднимают контейнеры
  после перезагрузки сервера.
- Секреты лежат только в `deploy/.env` на сервере и в GitHub Secrets.
- При обновлении существующего `.env` с прошлого дня добавьте новые переменные из
  `.env.example` (как минимум `INTERNAL_API_TOKEN`, `GRAFANA_ADMIN_PASSWORD`).

### Автодеплой

Workflow лежит в `.github/workflows/deploy.yml` и рассчитан на корень репозитория.

Нужные GitHub Secrets:

| Секрет | Значение |
|---|---|
| `VPS_HOST` | IP или домен VPS |
| `VPS_USER` | SSH-пользователь |
| `VPS_PORT` | SSH-порт VPS |
| `VPS_SSH_KEY` | приватный SSH-ключ |
| `VPS_APP_DIR` | каталог с `docker-compose.yml` и `.env` на VPS |

На каждый push в `master` workflow:
1. запускает тесты и собирает сервер, observer + wasm, передавая готовые дистрибутивы артефактами;
2. собирает debug APK и прикрепляет его артефактом `second-brain-android-apk`;
3. собирает и пушит Docker-образ в GHCR из уже готовых артефактов через `deploy/Dockerfile.ci`
   (без повторной Gradle-сборки внутри Docker);
4. копирует compose-файлы, `Caddyfile` и `deploy/monitoring/**` на VPS и делает
   `docker compose pull && up -d --remove-orphans`.

Локальная сборка образа с нуля по-прежнему работает через `deploy/Dockerfile`.

## Ограничения

- Один пользователь (`default`), без полноценной авторизации и мультиаккаунтности.
- SQLite рассчитан на один инстанс сервера; несколько реплик с общим файлом не поддерживаются.
- Эмбеддинги опциональны: без `EMBEDDING_API_KEY` RAG лексический (по словам/подстрокам),
  а не семантический.
- Android-артефакт собирается в debug-варианте; release-подпись добавим позже.
- Grafana доступна наружу на порту `GRAFANA_PORT` (по умолчанию `3001`) с логином по паролю из `.env`;
  для ограничения доступа настройте firewall/security group VPS (откройте порт только для своих IP).
- Сводка и алерты observer в Telegram требуют `TELEGRAM_BOT_TOKEN` и `TELEGRAM_CHAT_ID`;
  без них отчёты пишутся в лог контейнера `observer`, а веб-вкладка «Мониторинг» продолжает работать.
- Стоимость в mock-режиме равна 0 (модель не вызывается); для демонстрации расходов
  нужен live-режим или настроенные цены `MODEL_*_USD_PER_1M`.

## Result

### 🔥 День 31. Свой сервис с нуля

[31-01.webm](https://github.com/user-attachments/assets/3a28eab7-3ada-4c51-9a7e-e5fcc24c1ca4)

https://github.com/user-attachments/assets/5470ab8c-ff2f-4afa-ac88-4ced20866a75

### 🔥 День 32. Агент внутри продукта

https://github.com/user-attachments/assets/ec326669-0a30-4087-88ba-22f36c3f26f1

### 🔥 День 33. Мониторинг и агент-наблюдатель

Код: `server/.../metrics`, `server/.../AnalyticsRoutes.kt`, `observer/`, `deploy/monitoring/`,
вкладка «Мониторинг» в `composeApp/.../MonitoringPanel.kt`.

Видео-демонстрация: добавить ссылку после записи (сценарий описан в разделе 2.1).
