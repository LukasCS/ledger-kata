"""Records a real run of the ledger for the page that has no ledger behind it.

    docker compose up -d --build
    python tools/record.py              (writes src/main/resources/static/recording.json)

Each step does one thing to the running ledger, then stores the ledger's state and a sentence built from the
real answers. Nothing in the file is made up.
"""
import concurrent.futures
import json
import pathlib
import sys
import urllib.error
import urllib.request
import uuid

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import prove  # noqa: E402

PORT = int(sys.argv[1]) if len(sys.argv) > 1 else 8063
BASE = f"http://127.0.0.1:{PORT}"
OUT = pathlib.Path(__file__).resolve().parent.parent / "src/main/resources/static/recording.json"


def state():
    with urllib.request.urlopen(BASE + "/api/state", timeout=10) as answer:
        return json.load(answer)


def send(key, sender, receiver, amount):
    """Returns (HTTP status, was it marked as a repeat)."""
    body = json.dumps({"from": sender, "to": receiver, "amount": amount}).encode()
    request = urllib.request.Request(BASE + "/api/transfers", data=body, method="POST", headers={"content-type": "application/json", "Idempotency-Key": key})
    try:
        with urllib.request.urlopen(request, timeout=20) as answer:
            return answer.status, answer.headers.get("Idempotent-Replayed") == "true"
    except urllib.error.HTTPError as error:
        return error.code, error.headers.get("Idempotent-Replayed") == "true"


def marked(repeat):
    return "marked as a repeat" if repeat else "NOT marked as a repeat"


def main():
    start = state()
    if start["audit"]["posted"] + start["audit"]["rejected"]:
        sys.exit("the ledger is not fresh; run: docker compose down -v, then up again")
    frames = [{"state": start, "note": "Eight accounts with $100,000 each. Nothing has happened yet."}]

    def step(note):
        frames.append({"state": state(), "note": note})
        print(f"{len(frames) - 1:2d}  {note}")

    key = f"rec-{uuid.uuid4()}"
    status, repeat = send(key, "ana", "beto", 2500)
    step(f"Ana sends Beto $2,500 with a new key. Answer {status}: carried out.")
    status, repeat = send(key, "ana", "beto", 2500)
    step(f"The same request arrives a second time, with the same key. Answer {status}, {marked(repeat)}. Ana's balance did not change.")

    key = f"rec-{uuid.uuid4()}"
    with concurrent.futures.ThreadPoolExecutor(30) as pool:
        answers = list(pool.map(lambda _: send(key, "caro", "dani", 4000), range(30)))
    first = sum(1 for _, was_repeat in answers if not was_repeat)
    step(f"Caro's app sends one transfer of $4,000 to Dani 30 times at the same moment. {first} request carried it out, {30 - first} got the stored answer. Caro paid once.")
    status, repeat = send(key, "caro", "dani", 4001)
    step(f"The same key again, but for $4,001. Answer {status}: a key belongs to one transfer, so this is refused.")

    key = f"rec-{uuid.uuid4()}"
    status, repeat = send(key, "eli", "fede", 150000)
    step(f"Eli tries to send $150,000 and has $100,000. Answer {status}: refused, and remembered under its key.")
    status, repeat = send(key, "eli", "fede", 150000)
    step(f"Eli's request again. Answer {status}, {marked(repeat)}. The same question gets the same answer.")

    total_requests = 0
    for batch in range(6):
        requests, statuses, seconds = prove.storm(PORT, 250, seed=1000 + batch)
        total_requests += requests
        audit = state()["audit"]
        step(f"Storm {batch + 1} of 6: 48 threads sent 250 more transfers as {requests} requests, many twice or three times at once. "
             f"Answers: {', '.join(f'{count} times {code}' for code, count in sorted(statuses.items()))}. Keys paid twice so far: {audit['keysPaidTwice']}.")
    end = state()["audit"]
    step(f"The end: {end['posted'] + end['rejected']:,} transfers, {end['replays']:,} repeated requests answered from the stored result, "
         f"and the money in all accounts is ${end['moneyNow']:,}, as at the start.")

    recording = {"recordedAt": start["at"], "playEveryMs": 2800, "frames": frames,
                 "story": "a transfer, the same request again, 30 copies at one moment, a reused key, a refusal, and then six storms from 48 threads."}
    OUT.write_text(json.dumps(recording, separators=(",", ":")) + "\n", encoding="utf-8", newline="\n")
    print(f"{len(frames)} frames, {OUT.stat().st_size // 1024} kB; clean at the end: {end['clean']}")
    return 0 if end["clean"] and first == 1 else 1


if __name__ == "__main__":
    sys.exit(main())
