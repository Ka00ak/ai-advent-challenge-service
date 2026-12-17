# Day 31 · «Второй мозг» · Hello World

Каркас монорепы для сервиса «Второй мозг» на Kotlin Multiplatform:
общие контракты и API-клиент, Ktor-бэкенд с вызовом AI, общий Compose UI для веба и Android.

```
31/
  shared/       KMP: DTO, ApiRoutes, ApiClient (Ktor Client), платформенные expect/actual
  server/       Ktor JVM: /api/health, /api/ai/hello, вызов DeepSeek или mock-режим
  composeApp/   Compose Multiplatform: commonMain UI, androidMain, wasmJsMain
  deploy/       Dockerfile, docker-compose.yml, Caddyfile, bootstrap.sh, .env.example
  .github/      GitHub Actions: тесты, wasm, APK, сборка образа и деплой на VPS
```

Один и тот же запрос `HelloRequest` проходит через все три слоя:

```
Web (wasmJs) ─┐
              ├─ shared.ApiClient ──▶ Ktor server /api/ai/hello ──▶ DeepSeek (или mock)
Android ──────┘
```

## Что уже работает

- `GET /api/health` — статус сервиса и режим AI (`mock` / `live`).
- `POST /api/ai/hello` — одна AI-фича, доступная из веба и Android.
- Если `DEEPSEEK_API_KEY` не задан, сервер отвечает детерминированным mock-ответом.
- Если ключ задан, сервер вызывает OpenAI-совместимый DeepSeek API (`/chat/completions`);
  ключ читается только на сервере и в клиенты не попадает.
- VPS-статику сервер умеет раздавать сам (`WEB_DIR`), а в Docker перед ним стоит Caddy.

## Требования

- JDK 17 (для сборки Android и сервера).
- Android SDK с `platforms;android-36` — только для сборки APK.
  Путь можно задать через `ANDROID_HOME` или `local.properties` (`sdk.dir=...`).
- Docker — опционально, для проверки деплоя.
- Gradle Wrapper скачает Gradle 8.14.3 сам.

## 1. Запуск бэкенда

```bash
cd 31

# Вариант с mock-ответом (без ключа):
./gradlew :server:run

# Вариант с настоящей моделью:
export DEEPSEEK_API_KEY=sk-...
./gradlew :server:run
```

Сервер слушает `http://localhost:8081`. Проверка:

```bash
curl http://localhost:8081/api/health

curl -X POST http://localhost:8081/api/ai/hello \
  -H 'Content-Type: application/json' \
  -d '{"prompt":"Привет! Проверка связи.","client":"curl"}'
```

Переменные окружения сервера:

| Переменная | По умолчанию | Назначение |
|---|---|---|
| `PORT` | `8081` | порт сервера |
| `DEEPSEEK_API_KEY` | — | ключ модели; пусто = mock-режим |
| `DEEPSEEK_BASE_URL` | `https://api.deepseek.com` | OpenAI-совместимый base URL |
| `DEEPSEEK_MODEL` | `deepseek-flash` | имя модели |
| `WEB_DIR` | — | каталог собранного веба для раздачи статики |

## 2. Веб

### Production-предпросмотр локально

Собрать wasm-бандл и раздать его тем же Ktor-сервером:

```bash
./gradlew :composeApp:wasmJsBrowserDistribution
WEB_DIR="$PWD/composeApp/build/dist/wasmJs/productionExecutable" ./gradlew :server:run
```

Открыть <http://localhost:8081>. В строке состояния будет `Клиент: web · API: http://localhost:8081`.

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

Установка на эмулятор:

```bash
adb install -r composeApp/build/outputs/apk/debug/composeApp-debug.apk
```

Эмулятор видит хост-машину как `10.0.2.2`, поэтому в
`shared/src/androidMain/.../Platform.android.kt` указан адрес
`http://10.0.2.2:8081`. Для физического устройства замени его на IP компьютера
в локальной сети.

## Тесты

```bash
./gradlew :shared:jvmTest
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

Workflow лежит в `.github/workflows/deploy.yml` (если проект 31 подключён как
подкаталог общего репозитория, перенеси workflow в корневой `.github/workflows`
и поправь `DAY31_DIR`).

Нужные GitHub Secrets:

| Секрет | Значение |
|---|---|
| `VPS_HOST` | IP или домен VPS |
| `VPS_USER` | SSH-пользователь |
| `VPS_SSH_KEY` | приватный SSH-ключ |
| `VPS_APP_DIR` | каталог с `docker-compose.yml` и `.env` на VPS |

На каждый push в `main` workflow:
1. запускает тесты и собирает сервер + wasm;
2. собирает debug APK и прикрепляет его артефактом `day31-android-apk`;
3. собирает и пушит Docker-образ в GHCR;
4. копирует compose-файлы на VPS и делает `docker compose pull && up -d`.

## Ограничения hello world

- Базы данных и заметок пока нет — это следующий шаг к «Второму мозгу».
- Android-артефакт собирается в debug-варианте; release-подпись добавим позже.
- `CORS` в сервере разрешает любой origin для удобства локальной разработки;
  перед публичным запуском стоит сузить.
- Пока нет записи `ai_runs` (токены, стоимость, инструменты) — заложим в
  следующем шаге под День 33.
