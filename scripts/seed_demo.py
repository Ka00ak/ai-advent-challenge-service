#!/usr/bin/env python3
"""Добавляет демо-заметки для «Карты мозга» в запущенный сервер (идемпотентно).

Использование:
    python3 scripts/seed_demo.py [BASE_URL]
По умолчанию BASE_URL = http://localhost:8081.
"""
import json
import sys
import urllib.request


def main() -> int:
    base_url = (sys.argv[1] if len(sys.argv) > 1 else "http://localhost:8081").rstrip("/")
    request = urllib.request.Request(f"{base_url}/api/demo/seed", method="POST", data=b"")
    with urllib.request.urlopen(request, timeout=30) as response:
        payload = json.loads(response.read().decode("utf-8"))
    print(json.dumps(payload, ensure_ascii=False))
    print(f"Добавлено демо-заметок: {payload.get('added', 0)}, всего в графе: {payload.get('total', 0)}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
