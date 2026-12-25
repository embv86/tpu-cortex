import argparse
import json
import math
import statistics
import subprocess
import time
from urllib.request import Request, urlopen


def post(base_url, endpoint, payload, validate):
    request = Request(
        f"{base_url}/api/{endpoint}",
        data=json.dumps(payload).encode(),
        headers={"Content-Type": "application/json"},
        method="POST",
    )
    started = time.perf_counter()
    with urlopen(request, timeout=180) as response:
        result = json.load(response)
    elapsed_ms = (time.perf_counter() - started) * 1000
    validate(result)
    return elapsed_ms


def command_output(args):
    return subprocess.check_output(args, text=True, timeout=15).strip()


def memory_snapshot():
    ram = command_output([
        "powershell", "-NoProfile", "-Command",
        "(Get-Process ollama* -ErrorAction SilentlyContinue | "
        "Measure-Object WorkingSet64 -Sum).Sum",
    ])
    vram = command_output([
        "nvidia-smi", "--query-gpu=memory.used", "--format=csv,noheader,nounits",
    ])
    return {
        "ollama_working_set_mib": round(int(ram or 0) / 1024**2, 1),
        "gpu_used_mib": [int(value) for value in vram.splitlines()],
    }


def validate_generation(result):
    if not result.get("done") or not str(result.get("response", "")).strip():
        raise ValueError("Ollama returned an empty or unfinished response")


def validate_embedding(result):
    vectors = result.get("embeddings", [])
    if len(vectors) != 1 or len(vectors[0]) != 1024:
        raise ValueError("Expected one bge-m3 embedding with 1024 values")
    if not all(math.isfinite(value) for value in vectors[0]):
        raise ValueError("Embedding contains a non-finite value")


def benchmark(base_url, endpoint, payload, validate, samples):
    release = {"model": payload["model"], "keep_alive": 0}
    post(base_url, "generate", release, lambda result: None)
    baseline = memory_snapshot()
    try:
        cold_ms = post(base_url, endpoint, payload, validate)
        warm = [post(base_url, endpoint, payload, validate) for _ in range(samples)]
        return {
            "model": payload["model"],
            "cold_ms": round(cold_ms, 2),
            "warm_samples_ms": [round(value, 2) for value in warm],
            "warm_mean_ms": round(statistics.mean(warm), 2),
            "warm_median_ms": round(statistics.median(warm), 2),
            "warm_max_ms": round(max(warm), 2),
            "memory_before_load": baseline,
            "memory_after_warm_requests": memory_snapshot(),
        }
    finally:
        post(base_url, "generate", release, lambda result: None)


def main():
    parser = argparse.ArgumentParser(description="Measure local Ollama on Windows with NVIDIA.")
    parser.add_argument("--url", default="http://127.0.0.1:11434")
    parser.add_argument("--samples", type=int, default=10)
    args = parser.parse_args()
    if args.samples < 1:
        parser.error("--samples must be positive")

    base_url = args.url.rstrip("/")
    common = {"keep_alive": "5m", "options": {"num_ctx": 4096}}
    generation = {
        **common,
        "model": "qwen3.5:4b",
        "prompt": "Explain HTTP request latency in one sentence.",
        "stream": False,
        "think": False,
        "options": {**common["options"], "num_predict": 64, "temperature": 0},
    }
    embedding = {
        **common,
        "model": "bge-m3",
        "input": "HTTP request latency is the time from sending a request to receiving its response.",
    }
    print(json.dumps({
        "generation": benchmark(base_url, "generate", generation, validate_generation, args.samples),
        "embedding": benchmark(base_url, "embed", embedding, validate_embedding, args.samples),
    }, indent=2))


if __name__ == "__main__":
    main()
