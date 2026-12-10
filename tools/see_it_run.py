"""Checks everything a visitor is told, against the real thing.

    python tools/see_it_run.py                                        the TestNG tests, a short proof in both modes,
                                                                      the live ledger in Chrome, the recording page
    python tools/see_it_run.py https://lukascs.github.io/ledger-kata/   only the published recording page

All stacks are their own Compose projects on their own ports and are removed at the end.
Needs Docker, Playwright and an installed Chrome. Exit code 1 when a check fails.
"""
import functools
import http.server
import json
import os
import pathlib
import re
import socket
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request

from playwright.sync_api import sync_playwright

ROOT = pathlib.Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "tools"))
import prove  # noqa: E402

sys.stdout.reconfigure(encoding="utf-8", errors="replace")  # the page's check marks must not break a Windows console
PORT = 8163
BASE = f"http://127.0.0.1:{PORT}"
ENV = {**os.environ, "LEDGER_PORT": str(PORT), "MODE": "safe"}
STATIC = ROOT / "src/main/resources/static"
results = []


def check(name, good, detail=""):
    results.append(bool(good))
    print(("ok   " if good else "FAIL ") + name, detail, flush=True)


def compose(*args, timeout=1500):
    return subprocess.run(["docker", "compose", "-p", "ledgerkata-check", *args], cwd=ROOT, env=ENV, capture_output=True, timeout=timeout)


def port_free(port):
    with socket.socket() as probe:
        return probe.connect_ex(("127.0.0.1", port)) != 0


def get(path):
    with urllib.request.urlopen(BASE + path, timeout=8) as answer:
        return json.load(answer)


def post(body, key="check-" + "k" * 10):
    headers = {"content-type": "application/json"}
    if key:
        headers["Idempotency-Key"] = key
    request = urllib.request.Request(BASE + "/api/transfers", data=body.encode(), method="POST", headers=headers)
    try:
        return urllib.request.urlopen(request, timeout=10).status
    except urllib.error.HTTPError as error:
        return error.code


def wait_for(test, seconds, every=0.3):
    started = time.monotonic()
    while time.monotonic() - started < seconds:
        try:
            if test():
                return round(time.monotonic() - started, 1)
        except Exception:
            pass
        time.sleep(every)
    return None


def tests():
    ran = compose("run", "--rm", "--build", "tests")
    said = ran.stdout.decode("utf-8", "replace") + ran.stderr.decode("utf-8", "replace")
    totals = re.findall(r"Tests run: (\d+), Failures: (\d+), Errors: (\d+), Skipped: (\d+)", said)
    total = totals[-1] if totals else ("0", "?", "?", "?")
    check("the TestNG tests pass against a real PostgreSQL (Maven, in Docker)", ran.returncode == 0 and "BUILD SUCCESS" in said and int(total[0]) >= 987 and total[1:] == ("0", "0", "0"),
          f"{total[0]} test runs, {total[1]} failures, {total[2]} errors")
    check("no deadlock was reported during the storms of the tests", "deadlock detected" not in said)
    # The tests leave their transfers in the database, and which class runs last differs between computers.
    # The live ledger below must start with fresh accounts, so the database of the tests is removed here.
    compose("--profile", "tests", "down", "-v", "--remove-orphans", timeout=300)


def proofs():
    safe = prove.run("safe", 1500)
    check("safe mode: a storm of 1,500 transfers from 48 threads, and the books agree", safe["clean"] and safe["posted"] + safe["rejected"] == 1500 and set(safe["answers"]) <= {"201", "409"}
          and safe["replays"] == safe["requests"] - 1500 and safe["failed"] == 0, f"{safe['requests']} requests in {safe['seconds']} s, {safe['replays']} repeats answered from the stored result, {safe['rejected']} refused for lack of money")
    naive = prove.run("naive", 1500)
    check("naive mode: the same storm pays keys twice and the money no longer adds up (the audit can fail)", not naive["clean"] and naive["keysPaidTwice"] > 0 and naive["balancesOff"] > 0,
          f"{naive['keysPaidTwice']} keys paid twice, money off by {naive['moneyOff']}, {naive['failed']} requests stopped by a deadlock, {naive['seconds']} s")


def live(p):
    browser = p.chromium.launch(channel="chrome", headless=True)
    page = browser.new_page(viewport={"width": 1150, "height": 1400})
    problems = []
    page.on("pageerror", lambda e: problems.append(str(e)))
    page.goto(BASE)
    page.wait_for_selector("body[data-mode=live][data-ready=yes]")
    data = lambda key: page.get_attribute("body", f"data-{key}")
    balance = lambda account: int(page.get_attribute(f"#accounts tr[data-account={account}]", "data-balance"))
    said = lambda: page.inner_text("#said")

    check("the page says it is live and in safe mode", "Live" in page.inner_text("#mode") and "safe mode" in page.inner_text("#mode"))
    check("eight accounts with $100,000 each", page.locator("#accounts tr").count() == 8 and balance("ana") == 100000 and "$100,000" in page.inner_text("#accounts"))
    check("before anything was sent, the buttons that need a request are off", page.locator("#again[aria-disabled=true], #changed[aria-disabled=true]").count() == 2)

    page.select_option("#from", "ana")
    page.select_option("#to", "beto")
    page.locator("#amount").fill("2500")
    page.locator("#amount").press("Enter")
    took = wait_for(lambda: data("said") == "new" and balance("ana") == 97500 and balance("beto") == 102500, 10)
    check("a transfer sent with the keyboard moves the money", took is not None and "Answer 201" in said(), said())

    page.locator("#again").click()
    took = wait_for(lambda: data("said") == "again" and data("replays") == "1", 10)
    check("the same request again is marked as a repeat and moves nothing", took is not None and "marked as a repeat" in said() and "NOT" not in said() and balance("ana") == 97500 and data("posted") == "1", said())

    page.locator("#thirty").click()
    took = wait_for(lambda: (data("said") or "").startswith("thirty-") and balance("ana") == 95000, 15)
    check("30 requests with one key at the same moment: 1 carried out, 29 repeats, paid once", took is not None and data("said") == "thirty-1-29" and balance("beto") == 105000 and data("posted") == "2", said())

    page.locator("#changed").click()
    took = wait_for(lambda: (data("said") or "").startswith("changed-"), 10)
    check("the same key for another amount is refused with 422", took is not None and data("said") == "changed-422" and "different transfer" in said() and balance("ana") == 95000, said())

    page.locator("#amount").fill("999999")
    page.locator("#send button").click()
    took = wait_for(lambda: "Answer 409" in said() and data("rejected") == "1", 10)
    check("more money than the account holds is refused with 409", took is not None and "not enough money" in said() and balance("ana") == 95000, said())
    page.locator("#again").click()
    took = wait_for(lambda: data("said") == "again" and "Answer 409" in said(), 10)
    check("and that refusal is repeated for the same key", took is not None and "marked as a repeat" in said())

    last = page.locator("#transfers li")
    check("the last transfers are listed, with how often each request came again", last.count() == 3 and "came 29 more times" in page.inner_text("#transfers") and "Refused: not enough money" in page.inner_text("#transfers"),
          last.first.inner_text().replace("\n", " | "))
    page.wait_for_timeout(1200)
    page.screenshot(path=ROOT / "docs" / "ledger.png")

    requests, statuses, seconds = prove.storm(PORT, 800, seed=7)
    audit = get("/api/audit")
    took = wait_for(lambda: int(data("posted")) + int(data("rejected")) == 803, 10)
    check("after a storm of 800 more transfers the books on the page agree", took is not None and audit["clean"] and set(statuses) <= {201, 409} and data("clean") == "true" and data("paid-twice") == "0"
          and page.locator("#tiles .good").count() == 3 and page.locator("#tiles .bad").count() == 0, f"{requests} requests in {seconds:.1f} s, {audit['replays']} repeats, money {audit['moneyNow']}")
    check("the tiles say 'agrees' in words, not only in colour", "agrees" in page.locator("#tiles div").nth(0).inner_text() and "agree" in page.locator("#tiles div").nth(2).inner_text())

    good = '{"from":"ana","to":"beto","amount":1}'
    check("nonsense is refused: no key, a fraction, a negative amount, an unknown account, text that is not JSON",
          [post(good, key=None), post('{"from":"ana","to":"beto","amount":1.5}'), post('{"from":"ana","to":"beto","amount":-1}'), post('{"from":"ana","to":"zoe","amount":1}'), post("pay me")] == [400, 400, 400, 404, 400])
    proof = page.locator("#proof tr")
    cells = lambda row: [cell.strip() for cell in proof.nth(row).locator("td").all_text_contents()]
    check("the measured comparison shows safe with zeros and naive with keys paid twice", proof.count() == 2 and cells(0)[2:] == ["0", "0", "$0", "0", "0"] and cells(1)[3] != "0" and cells(1)[6] != "0", " | ".join(cells(1)))
    check("no script errors on the live page", not problems, "; ".join(problems))
    browser.close()


class Quiet(http.server.SimpleHTTPRequestHandler):
    def log_message(self, *args):
        pass


def recording(p, url):
    browser = p.chromium.launch(channel="chrome", headless=True)
    page = browser.new_page(viewport={"width": 1150, "height": 1300})
    problems = []
    page.on("pageerror", lambda e: problems.append(str(e)))
    page.goto(url)
    page.wait_for_selector("body[data-mode=recording][data-ready=yes]")
    record = json.loads(page.evaluate("fetch('recording.json').then(r => r.text())"))
    last = len(record["frames"]) - 1
    end = record["frames"][last]["state"]["audit"]
    check("without a ledger the page says it plays a recording of a real run", "Recording" in page.inner_text("#mode") and "recorded on 20" in page.inner_text("#replay-about"), page.inner_text("#replay-about")[:70])
    check("sending is switched off", page.locator("button[aria-disabled=true]").count() == 4 and page.locator("#send select:disabled, #send input:disabled").count() == 3)
    first = page.inner_text("#clock")
    page.wait_for_timeout(6200)
    check("it plays by itself", page.inner_text("#clock") != first, f"step {first} -> {page.inner_text('#clock')}")
    page.locator("#play").click()
    paused = page.inner_text("#clock")
    page.wait_for_timeout(3200)
    check("Pause stops it", page.inner_text("#clock") == paused and page.inner_text("#play") == "Play")
    page.locator("#scrub").focus()
    page.evaluate("(i) => { const s = document.getElementById('scrub'); s.value = i; s.dispatchEvent(new Event('input', { bubbles: true })); }", 3)
    check("step 3 is the 30 requests at one moment: 1 carried out, 29 answered from the stored result", "1 request carried it out, 29 got the stored answer" in page.inner_text("#note")
          and page.get_attribute("#accounts tr[data-account=caro]", "data-balance") == "96000", page.inner_text("#note")[:120])
    page.evaluate("(i) => { const s = document.getElementById('scrub'); s.value = i; s.dispatchEvent(new Event('input', { bubbles: true })); }", last - 1)
    page.keyboard.press("ArrowRight")
    check("the slider and the arrow keys reach the end: after the storms the books agree", page.inner_text("#clock") == str(last) and end["clean"] and end["posted"] + end["rejected"] == 1503 and end["replays"] > 700
          and end["moneyNow"] == 800000 and page.get_attribute("body", "data-clean") == "true" and "as at the start" in page.inner_text("#note"), page.inner_text("#note")[:140])
    check("the measured comparison is on the page", page.locator("#proof tr").count() == 2 and "Measured on 20" in page.inner_text("#proof-about"), page.inner_text("#proof-about")[:90])
    if not url.startswith("https"):
        page.screenshot(path=ROOT / "docs" / "recording.png")
    page.set_viewport_size({"width": 390, "height": 800})
    check("the page fits a phone", page.evaluate("document.documentElement.scrollWidth <= innerWidth"))
    check("no script errors", not problems, "; ".join(problems))
    browser.close()


def main():
    url = sys.argv[1] if len(sys.argv) > 1 else None
    static = None
    started = False
    try:
        with sync_playwright() as p:
            if not url:
                check("ports 8163 and 8263 are free before the start", port_free(PORT) and port_free(prove.PORT))
                if not results[-1]:
                    return 1
                started = True
                tests()
                proofs()
                up = compose("up", "-d", "--build")
                check("the ledger starts", up.returncode == 0, up.stderr.decode("utf-8", "replace").strip().splitlines()[-1] if up.returncode else "")
                took = wait_for(lambda: get("/api/state")["mode"] == "safe", 120, 1)
                check("it answers", took is not None, f"{took} s after the start")
                if took is not None:
                    live(p)
                static = http.server.ThreadingHTTPServer(("127.0.0.1", 0), functools.partial(Quiet, directory=str(STATIC)))
                threading.Thread(target=static.serve_forever, daemon=True).start()
            recording(p, url or f"http://127.0.0.1:{static.server_address[1]}/")
    finally:
        if static:
            static.shutdown()
        if started:
            compose("--profile", "tests", "down", "-v", "--remove-orphans", timeout=300)
            print("stacks removed; ports free again:", port_free(PORT) and port_free(prove.PORT))
    print(sum(results), "of", len(results))
    return 0 if all(results) else 1


if __name__ == "__main__":
    sys.exit(main())
