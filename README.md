# «Второй мозг»

Сервис личных заметок с AI-агентом внутри продукта на Kotlin Multiplatform:
общие контракты и API-клиент, Ktor-бэкенд с инструментами и подтверждением изменений,
RAG-поиск по заметкам, SQLite-хранилище и общий тёмный Compose UI для веба и Android.

```
shared/       KMP: DTO, ApiRoutes, ApiClient, платформенные expect/actual
server/       Ktor JVM: доменное ядро заметок, SQLite, инструменты агента,
              pending-подтверждения, RAG, вызов DeepSeek или mock-режим
composeApp/   Compose Multiplatform: общий тёмный UI (оранжевый акцент) для wasm и Android
deploy/       Dockerfile, docker-compose.yml (SQLite volume), Caddyfile, bootstrap.sh, .env.example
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
- **RAG**: заметки режутся на чанки при создании/обновлении, перед ответом ищутся
  релевантные фрагменты и подмешиваются в системный промпт, в ответе возвращаются
  `sources` со ссылками на заметки. Без ключа эмбеддингов работает лексический поиск.
- **Уточняющие вопросы и ошибки**: если данных не хватает, агент спрашивает уточнение;
  если инструмент вернул ошибку — сообщает о проблеме и не выдумывает результат.
- **Mock-режим**: без `DEEPSEEK_API_KEY` сервер использует детерминированный локальный
  агент с тем же протоколом tool calls — удобно для локальной проверки и записи видео.
- **Наглядный UI**: тёмная тема с оранжевым акцентом, трассировка каждого tool call
  (`args`, статус, `result`, длительность), карточка подтверждения, источники RAG,
  статус сервера (AI, SQLite, RAG, количество заметок). Один и тот же UI в вебе и Android.
- **Деплой**: Docker + Caddy, SQLite на volume `sqlite_data`, автодеплой на VPS.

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
| `MAX_AGENT_STEPS` | `6` | лимит шагов tool-loop на один запрос |
| `TOOL_FAILURE_INJECTION` | — | имена инструментов через запятую для имитации отказа (демо/тесты) |
| `CORS_ALLOWED_HOSTS` | localhost/127.0.0.1/10.0.2.2 | разрешённые хосты CORS через запятую; `*` = все |
| `WEB_DIR` | — | каталог собранного веба для раздачи статики |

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
   в ответе будет текст и блок «Источники RAG» с id заметки.
2. **Два инструмента подряд**: «Найди заметки про Альфа и создай заметку с итогом» —
   в трассировке появятся `search_notes` (OK) и `create_note` (ЖДЁТ ПОДТВЕРЖДЕНИЯ),
   в карточке — кнопки «Подтвердить / Отменить». После подтверждения заметка появится
   слева, а в чате — `create_note` со статусом «ВЫПОЛНЕНО».
3. **Нехватка данных**: «Создай заметку» — агент задаст уточняющий вопрос; ответьте,
   например, «Созвон с командой — обсудили сроки», и он предложит создать заметку.
4. **Отказ инструмента**: запустите сервер с `TOOL_FAILURE_INJECTION=search_notes`
   и задайте вопрос про заметки — агент сообщит об ошибке инструмента без выдуманного ответа.
5. **Веб и Android**: один и тот же сценарий на обоих клиентах использует общий `ApiClient`
   и общий Compose UI.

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
./gradlew :shared:jvmTest :server:test
```

Покрыты: доменное ядро, SQLite-персистентность, RAG-поиск/переиндексация,
tool-loop с двумя инструментами подряд, уточняющий вопрос, подтверждение/отмена
и повторное подтверждение, отказ инструмента, сообщение об ошибке без выдумывания.

## 4. Docker / VPS

```bash
cd deploy
cp .env.example .env
# заполнить DOMAIN, IMAGE, DEEPSEEK_API_KEY (если нужен live-режим)
./bootstrap.sh
```

При первом запуске `bootstrap.sh` создаёт `.env` и просит его заполнить; после
заполнения повторный запуск соберёт образ и поднимет `app` + `caddy`:

```bash
curl http://localhost/api/health
```

- Если `DOMAIN` пуст, Caddy слушает `:80`.
- Если `DOMAIN=example.com` и DNS указывает на VPS, Caddy сам получит TLS.
- SQLite хранится на Docker volume `sqlite_data` (`/data/secondbrain.db`).
  Бэкап — копирование файла/volume.
- `restart: unless-stopped` + включённый Docker daemon поднимают контейнеры
  после перезагрузки сервера.
- Секреты лежат только в `deploy/.env` на сервере и в GitHub Secrets.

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
1. запускает тесты и собирает сервер + wasm, передавая готовые дистрибутивы артефактами;
2. собирает debug APK и прикрепляет его артефактом `second-brain-android-apk`;
3. собирает и пушит Docker-образ в GHCR из уже готовых артефактов через `deploy/Dockerfile.ci`
   (без повторной Gradle-сборки внутри Docker);
4. копирует compose-файлы на VPS и делает `docker compose pull && up -d`.

Локальная сборка образа с нуля по-прежнему работает через `deploy/Dockerfile`.

## Ограничения

- Один пользователь (`default`), без полноценной авторизации и мультиаккаунтности.
- SQLite рассчитан на один инстанс сервера; несколько реплик с общим файлом не поддерживаются.
- Эмбеддинги опциональны: без `EMBEDDING_API_KEY` RAG лексический (по словам/подстрокам),
  а не семантический.
- Android-артефакт собирается в debug-варианте; release-подпись добавим позже.
- `ai_runs` и `tool_calls` уже пишутся в SQLite, но дашборды/метрики — следующий шаг (день 33).

## Result

### 🔥 День 31. Свой сервис с нуля

[31-01.webm](https://github.com/user-attachments/assets/3a28eab7-3ada-4c51-9a7e-e5fcc24c1ca4)

https://github.com/user-attachments/assets/5470ab8c-ff2f-4afa-ac88-4ced20866a75

### 🔥 День 32. Агент внутри продукта

Видео-демонстрация: добавить ссылку после записи (сценарии описаны выше).
