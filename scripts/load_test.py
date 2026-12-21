#!/usr/bin/env python3
"""Нагрузочная проверка сервиса «Второй мозг» (день 34).

Примеры:
  python3 scripts/load_test.py --url http://localhost:8081 --requests 30 --concurrency 10
  python3 scripts/load_test.py --unique --requests 30 --concurrency 10
  python3 scripts/load_test.py --message "Сколько у меня заметок?" --requests 50 --concurrency 25

Печатает статусы, p50/p95/p99 латентности, число cache hit, degraded-ответов,
суммарные токены и пример ответа при ошибке/деградации.
"""
import argparse
import concurrent.futures
import json
import statistics
import time
import urllib.error
import urllib.request
from collections import Counter


def percentile(values, p):
    if not values:
        return 0.0
    ordered = sorted(values)
    index = max(0, min(len(ordered) - 1, int(round((p / 100.0) * (len(ordered) - 1)))))
    return ordered[index]


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--url", default="http://localhost:8081")
    parser.add_argument("--requests", type=int, default=20)
    parser.add_argument("--concurrency", type=int, default=5)
    parser.add_argument("--message", default="Сколько у меня заметок?")
    parser.add_argument("--unique", action="store_true", help="добавлять номер к сообщению")
    parser.add_argument("--timeout", type=float, default=90.0)
    parser.add_argument("--output", default="", help="сохранить сырые результаты в JSON")
    args = parser.parse_args()

    endpoint = args.url.rstrip("/") + "/api/ai/chat"

    def one(i):
        message = args.message if not args.unique else f"{args.message} #{i}"
        payload = json.dumps(
            {"message": message, "client": "load-test"},
            ensure_ascii=False,
        ).encode("utf-8")
        req = urllib.request.Request(
            endpoint,
            data=payload,
            headers={"Content-Type": "application/json"},
            method="POST",
        )
        started = time.perf_counter()
        status = 0
        body = {}
        text = ""
        try:
            with urllib.request.urlopen(req, timeout=args.timeout) as resp:
                status = resp.status
                text = resp.read().decode("utf-8")
        except urllib.error.HTTPError as e:
            status = e.code
            text = e.read().decode("utf-8", errors="replace")
        except Exception as e:  # noqa: BLE001
            text = f"request failed: {e}"
        latency_ms = (time.perf_counter() - started) * 1000.0
        try:
            body = json.loads(text) if text else {}
        except Exception:  # noqa: BLE001
            body = {"raw": text[:300]}
        return {
            "status": status,
            "latency_ms": latency_ms,
            "cacheHit": bool(body.get("cacheHit", False)),
            "mode": body.get("mode", ""),
            "model": body.get("model", ""),
            "queueWaitMs": int(body.get("queueWaitMs", 0) or 0),
            "promptTokens": int(body.get("promptTokens", 0) or 0),
            "completionTokens": int(body.get("completionTokens", 0) or 0),
            "answer": str(body.get("answer", body.get("message", "")))[:220],
            "errorCode": str(body.get("code", "")),
        }

    started = time.perf_counter()
    with concurrent.futures.ThreadPoolExecutor(max_workers=max(1, args.concurrency)) as pool:
        results = list(pool.map(one, range(args.requests)))
    total_sec = time.perf_counter() - started

    latencies = [r["latency_ms"] for r in results]
    statuses = Counter(r["status"] for r in results)
    errors = Counter(r["errorCode"] for r in results if r["errorCode"])
    cache_hits = sum(1 for r in results if r["cacheHit"])
    degraded = sum(1 for r in results if r["mode"] == "degraded")
    queue_waits = [r["queueWaitMs"] for r in results if r["queueWaitMs"] > 0]
    prompt = sum(r["promptTokens"] for r in results)
    completion = sum(r["completionTokens"] for r in results)

    summary = {
        "url": endpoint,
        "requests": args.requests,
        "concurrency": args.concurrency,
        "unique": args.unique,
        "duration_s": round(total_sec, 3),
        "rps": round(args.requests / total_sec, 2) if total_sec > 0 else 0,
        "statuses": dict(statuses),
        "error_codes": dict(errors),
        "cache_hits": cache_hits,
        "cache_hit_ratio": round(cache_hits / args.requests, 3) if args.requests else 0,
        "degraded": degraded,
        "latency_ms": {
            "avg": round(statistics.mean(latencies), 1) if latencies else 0,
            "p50": round(percentile(latencies, 50), 1),
            "p95": round(percentile(latencies, 95), 1),
            "p99": round(percentile(latencies, 99), 1),
            "max": round(max(latencies), 1) if latencies else 0,
        },
        "queue_wait_ms": {
            "count": len(queue_waits),
            "max": max(queue_waits) if queue_waits else 0,
            "avg": round(statistics.mean(queue_waits), 1) if queue_waits else 0,
        },
        "tokens": {"prompt": prompt, "completion": completion, "total": prompt + completion},
    }
    print(json.dumps(summary, ensure_ascii=False, indent=2))

    non_empty_answers = [r for r in results if r["answer"]]
    if errors or degraded:
        sample = next((r for r in results if r["errorCode"] or r["mode"] == "degraded"), None)
        if sample:
            print("\nПример ответа при отказе/лимите:")
            print(json.dumps(sample, ensure_ascii=False, indent=2))
    elif not non_empty_answers:
        print("\nВНИМАНИЕ: ни один ответ не содержит текста!")

    if args.output:
        with open(args.output, "w", encoding="utf-8") as f:
            json.dump({"summary": summary, "results": results}, f, ensure_ascii=False, indent=2)
            f.write("\n")


if __name__ == "__main__":
    main()
