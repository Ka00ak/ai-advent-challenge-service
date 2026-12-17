#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "$0")"

if ! command -v docker >/dev/null 2>&1; then
  echo "==> Docker не найден, устанавливаю..."
  curl -fsSL https://get.docker.com | sh
  sudo systemctl enable --now docker
  echo "==> Docker установлен. Возможно, понадобится перелогиниться для группы docker."
fi

if ! docker compose version >/dev/null 2>&1; then
  echo "Ошибка: нужен плагин Docker Compose v2 (docker compose)." >&2
  exit 1
fi

if [ ! -f .env ]; then
  cp .env.example .env
  echo "==> Создан deploy/.env из .env.example."
  echo "    Заполните DOMAIN, IMAGE и DEEPSEEK_API_KEY и запустите скрипт ещё раз."
  exit 0
fi

echo "==> Поднимаю сервис одной командой..."
docker compose up -d --build --remove-orphans
docker compose ps
echo "==> Готово. Health: http://localhost:${APP_PORT:-80}/api/health"
