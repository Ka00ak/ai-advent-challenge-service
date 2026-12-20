# «Второй мозг»

Минимальный MVP сервиса личных заметок с AI-помощником на Kotlin Multiplatform:
общие контракты и API-клиент, Ktor-бэкенд с доменным ядром заметок и вызовом AI,
общий Compose UI для веба и Android.

```
shared/       KMP: DTO, ApiRoutes, ApiClient, платформенные expect/actual
server/       Ktor JVM: доменное ядро заметок, REST API, вызов DeepSeek или mock-режим
composeApp/   Compose Multiplatform: общий UI для wasm и Android
deploy/       Dockerfile, docker-compose.yml, Caddyfile, bootstrap.sh, .env.example
.github/      GitHub Actions: тесты, wasm, APK, сборка образа и деплой на VPS
```

Один и тот же сценарий работы с заметками и AI проходит через все три слоя:

```
Web (wasmJs) ─┐
              ├─ shared.ApiClient ──▶ Ktor server /api/notes + /api/ai/ask ──▶ DeepSeek (или mock)
Android ──────┘
```

## Что уже работает

- **Заметки**: создание, просмотр, поиск, фильтр по тегу, архивирование, удаление.
- **Доменное ядро** (`server/.../domain`): сущности `Note`/`NoteDraft`/`NoteFilter`,
  валидация и нормализация тегов, `NoteService`, интерфейс `NoteRepository`
  и потокобезопасная in-memory реализация. На дне 32 репозиторий заменяется
  на Postgres без изменения доменного слоя и API.
- **AI-помощник**: `POST /api/ai/ask` получает вопрос и контекст заметок
  пользователя. Без `DEEPSEEK_API_KEY` отвечает детерминированным mock-ответом,
  с ключом — вызывает OpenAI-совместимый DeepSeek API.
- **Общий UI**: список и создание заметок, поиск, архивирование и чат с AI
  в вебе и на Android.
- **Деплой**: Docker + Caddy, статика раздаётся тем же сервером, автодеплой
  на VPS по push в `master`.

### API

| Метод | Путь | Назначение |
|---|---|---|
| `GET` | `/api/health` | статус сервиса, режим AI, количество заметок |
| `GET` | `/api/notes?query=&tag=&includeArchived=` | список заметок с поиском и фильтром |
| `POST` | `/api/notes` | создать заметку (`NoteDraft`) |
| `GET` | `/api/notes/{id}` | получить заметку |
| `PUT` | `/api/notes/{id}` | обновить заметку |
| `POST` | `/api/notes/{id}/archive` | архивировать заметку |
| `DELETE` | `/api/notes/{id}` | удалить заметку |
| `GET` | `/api/tags` | все теги активных заметок |
| `POST` | `/api/ai/ask` | вопрос AI с контекстом заметок |

Ошибки возвращаются в едином формате `ApiError(code, message)`.

## Требования

- JDK 17 (для сборки Android и сервера).
- Android SDK с `platforms;android-36` — только для сборки APK.
  Путь можно задать через `ANDROID_HOME` или `local.properties` (`sdk.dir=...`).
- Docker — опционально, для проверки деплоя.
- Gradle Wrapper скачает Gradle 8.14.3 сам.

## 1. Запуск бэкенда

```bash
# Вариант с mock-ответом (без ключа):
./gradlew :server:run

# Вариант с настоящей моделью:
export DEEPSEEK_API_KEY=sk-...
./gradlew :server:run
```

Сервер слушает `http://localhost:8081`. Проверка:

```bash
curl http://localhost:8081/api/health

curl -X POST http://localhost:8081/api/notes \
  -H 'Content-Type: application/json' \
  -d '{"title":"Идея проекта","body":"Собрать второй мозг","tags":["идеи","kotlin"]}'

curl 'http://localhost:8081/api/notes?query=мозг'

curl -X POST http://localhost:8081/api/ai/ask \
  -H 'Content-Type: application/json' \
  -d '{"question":"Что у меня в заметках?","client":"curl"}'
```

Переменные окружения сервера:

| Переменная | По умолчанию | Назначение |
|---|---|---|
| `PORT` | `8081` | порт сервера |
| `DEEPSEEK_API_KEY` | — | ключ модели; пусто = mock-режим |
| `DEEPSEEK_BASE_URL` | `https://api.deepseek.com` | OpenAI-совместимый base URL |
| `DEEPSEEK_MODEL` | `deepseek-flash` | имя модели |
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

## Ограничения MVP

- Заметки хранятся в памяти процесса; Postgres, пользователи и RAG — следующий шаг (день 32).
- Android-артефакт собирается в debug-варианте; release-подпись добавим позже.
- Нет записи `ai_runs` (токены, стоимость, инструменты) — заложим на дне 33.

## Result

### 🔥 День 31. Свой сервис с нуля

[31-01.webm](https://github.com/user-attachments/assets/3a28eab7-3ada-4c51-9a7e-e5fcc24c1ca4)

https://github.com/user-attachments/assets/5470ab8c-ff2f-4afa-ac88-4ced20866a75
