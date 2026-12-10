"""The proof: the same storm of requests against the ledger in safe mode and in naive mode.

    python tools/prove.py              6,000 different transfers each; writes src/main/resources/static/proof.json
    python tools/prove.py 1500         a shorter run; prints only

48 threads send the transfers between 8 accounts. About half of the transfers are sent two or three times, and
the copies are sent at the same moment by different threads. One in ten asks for more money than an account has.
When everything is answered, the audit is read. A request the database stopped (503) counts as failed and is not sent again. Each run is its own Compose project and is removed afterwards.
"""
import datetime
import http.client
import json
import os
import pathlib
import queue
import random
import subprocess
import sys
import threading
import time
import urllib.request

ROOT = pathlib.Path(__file__).resolve().parent.parent
PORT = 8263
THREADS = 48
PEOPLE = ["ana", "beto", "caro", "dani", "eli", "fede", "gabi", "hugo"]


def compose(env, *args, timeout=1200):
    return subprocess.run(["docker", "compose", "-p", "ledgerkata-prove", *args], cwd=ROOT, env={**os.environ, **env}, capture_output=True, timeout=timeout)


def audit(port=PORT):
    with urllib.request.urlopen(f"http://127.0.0.1:{port}/api/audit", timeout=10) as answer:
        return json.load(answer)


def storm(port, transfers, seed):
    """Sends the transfers. Returns (requests sent, answers by HTTP status)."""
    rng = random.Random(seed)
    groups = []
    for i in range(transfers):
        sender = rng.randrange(len(PEOPLE))
        receiver = (sender + 1 + rng.randrange(len(PEOPLE) - 1)) % len(PEOPLE)
        amount = rng.randint(150_000, 250_000) if rng.random() < 0.1 else rng.randint(1, 40_000)
        body = json.dumps({"from": PEOPLE[sender], "to": PEOPLE[receiver], "amount": amount}).encode()
        groups.append([(f"storm-{seed}-{i}", body)] * rng.choice([1, 1, 2, 3]))
    # Copies of one transfer are put next to each other, so that different threads pick them up at the same moment.
    work = queue.SimpleQueue()
    requests = 0
    for group in groups:
        for item in group:
            work.put(item)
            requests += 1
    statuses = {}
    lock = threading.Lock()

    def worker():
        connection = http.client.HTTPConnection("127.0.0.1", port, timeout=30)
        mine = {}
        while True:
            try:
                key, body = work.get_nowait()
            except queue.Empty:
                break
            for attempt in range(5):
                try:
                    connection.request("POST", "/api/transfers", body=body, headers={"content-type": "application/json", "Idempotency-Key": key})
                    answer = connection.getresponse()
                    answer.read()
                    mine[answer.status] = mine.get(answer.status, 0) + 1
                    break
                except (OSError, http.client.HTTPException):
                    # No answer: exactly the case the key is for. The same request is sent again.
                    connection.close()
                    connection = http.client.HTTPConnection("127.0.0.1", port, timeout=30)
        connection.close()
        with lock:
            for status, count in mine.items():
                statuses[status] = statuses.get(status, 0) + count

    threads = [threading.Thread(target=worker) for _ in range(THREADS)]
    started = time.monotonic()
    for thread in threads:
        thread.start()
    for thread in threads:
        thread.join()
    return requests, statuses, time.monotonic() - started


def run(mode, transfers, seed=63):
    env = {"MODE": mode, "LEDGER_PORT": str(PORT)}
    compose(env, "down", "-v", "--remove-orphans")
    try:
        up = compose(env, "up", "-d", "--build")
        if up.returncode:
            raise RuntimeError(up.stderr.decode("utf-8", "replace")[-400:])
        deadline = time.monotonic() + 120
        while True:
            try:
                audit()
                break
            except OSError:
                if time.monotonic() > deadline:
                    raise RuntimeError("the ledger did not start within two minutes")
                time.sleep(1)
        requests, statuses, seconds = storm(PORT, transfers, seed)
        result = audit()
        return {"mode": mode, "requests": requests, "transfers": transfers, "seconds": round(seconds, 1), "answers": {str(k): v for k, v in sorted(statuses.items())},
                "failed": sum(count for status, count in statuses.items() if status >= 500),
                "posted": result["posted"], "rejected": result["rejected"], "replays": result["replays"], "keysPaidTwice": result["keysPaidTwice"], "movedTwice": result["movedTwice"],
                "moneyOff": result["moneyOff"], "balancesOff": result["balancesOff"], "negativeBalances": result["negativeBalances"], "clean": result["clean"]}
    finally:
        compose(env, "down", "-v", "--remove-orphans")


def main():
    transfers = int(sys.argv[1]) if len(sys.argv) > 1 else 6000
    runs = []
    for mode in ["safe", "naive"]:
        result = run(mode, transfers)
        runs.append(result)
        print(json.dumps(result), flush=True)
    if len(sys.argv) == 1:
        proof = {"date": datetime.date.today().isoformat(), "threads": THREADS, "transfers": transfers, "runs": runs}
        (ROOT / "src/main/resources/static/proof.json").write_text(json.dumps(proof, indent=1) + "\n", encoding="utf-8", newline="\n")
        print("written src/main/resources/static/proof.json")
    safe = runs[0]
    return 0 if safe["clean"] and safe["posted"] + safe["rejected"] == transfers and set(safe["answers"]) <= {"201", "409"} else 1


if __name__ == "__main__":
    sys.exit(main())
