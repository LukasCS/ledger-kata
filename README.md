# Ledger Kata

A payments ledger in Spring Boot. A payment request can arrive twice: the answer got lost, the app retried,
somebody pressed the button again. This ledger moves the money once per key, however often and however close
together the request arrives, and an audit of its own books shows it.

**See it: https://lukascs.github.io/ledger-kata/** (a recording of a real run; the live one runs with one command, below)

![The live page: the audit tiles, the accounts, the last transfers and the form with its three "do it again" buttons](docs/ledger.png)

## What it does

```
POST /api/transfers        Idempotency-Key: <made up once by the client>
{"from": "ana", "to": "beto", "amount": 2500}
```

| Answer | When |
|---|---|
| 201 | The transfer was carried out. |
| 201 or 409 with `Idempotent-Replayed: true` | The same key and body came again. The stored answer comes back. Nothing moves. |
| 409 | Not enough money. Remembered under its key like a success. |
| 422 | The same key with a different body. |
| 400, 404 | A bad request, an account that does not exist. The key is not used up. |

- **One key, one transfer.** The transfer row is inserted under its key first. The key is `UNIQUE` in
  PostgreSQL, so two requests with the same key meet in the database: the second waits until the first is
  finished and then finds it there. This also holds across several copies of the service; nothing is kept in
  the memory of one server.
- **Double entry.** Every posted transfer is two entries that add up to zero. An account's balance must equal
  its opening balance plus its entries.
- **All or nothing.** Claiming the key, changing two balances and writing two entries are one transaction.
- **No deadlocks.** Both accounts are locked in the order of their ids.
- **Whole pesos.** Money is a `BIGINT`. An amount of `10.5` is refused, not rounded.
- **An audit that can fail.** `GET /api/audit` compares balances with entries, the money in all accounts with
  the money at the start, and counts keys paid more than once. `MODE=naive` switches the protection off to
  show what the audit then finds.

## Measured

`python tools/prove.py`, 2026-12-10, on one laptop, everything in Docker. 48 threads sent 6,000 different
transfers between 8 accounts as 10,376 requests: about half of the transfers were sent two or three times, the
copies at the same moment from different threads. One in ten asked for more money than an account had.

| | safe | naive |
|---|---:|---:|
| Requests | 10,376 | 10,376 |
| Time for all of them | 5.4 s | 250.2 s |
| Requests the database stopped to break a deadlock | 0 | 2,714 |
| Repeats answered from the stored result | 4,376 | 0 |
| Keys paid more than once | 0 | 1,864 |
| Pesos moved that nobody asked for | $0 | $88,288,490 |
| Money in all accounts, against $800,000 at the start | $800,000 | $11,505,279 |
| Accounts whose balance disagrees with its entries | 0 of 8 | 8 of 8 |

Naive mode is what a first version often looks like: no key, and "read the balance, then write the new one".
It is there so that the audit has something to find. A check that never fails proves nothing.

## Two bugs the tests found

Both were in my first version, and both were found by the tests before anything else ran.

1. **A deadlock I had not predicted.** Accounts were locked in a fixed order with `SELECT ... FOR UPDATE`, the
   textbook way. The storm test still got `deadlock detected`. The cause: inserting the transfer row makes
   PostgreSQL take a foreign-key lock on both account rows, shared by every transfer on the same pair.
   `FOR UPDATE` conflicts with that lock, so two transfers each waited for the other's foreign-key lock. The
   fix is `FOR NO KEY UPDATE`: the lock that a change of the balance needs, and one that foreign-key checks do
   not block. See the comment in `Ledger.java`.
2. **`10.5` pesos became 10.** The amount was read into a `Long`, and the JSON library cut the fraction off
   without a word. The amount is now read as an exact decimal and refused unless it is whole.

## Run it

Needs Docker.

```
docker compose up -d --build              # then open http://127.0.0.1:8063
docker compose run --rm --build tests     # the TestNG tests, against their own empty database
docker compose down -v
```

`MODE=naive docker compose up -d` starts the unprotected ledger.

## How it is built

| Part | File |
|---|---|
| The ledger: `transfer`, safe and naive, and the audit | `src/main/java/kata/ledger/Ledger.java` |
| The HTTP door and its refusals | `src/main/java/kata/ledger/Api.java` |
| Tables, with the `UNIQUE` that is the rule | `src/main/resources/schema.sql` |
| The page (live, or a recording) | `src/main/resources/static/` |
| Tests, one request at a time | `src/test/java/kata/ledger/TransferTest.java` |
| Tests, many at once | `src/test/java/kata/ledger/ManyAtOnceTest.java` |
| Test that the audit can fail | `src/test/java/kata/ledger/NaiveModeTest.java` |

Spring Boot 4.2 on Java 25, built with Maven. SQL is written by hand through Spring's `JdbcClient`; there is no
object-relational mapper, because here the locks and the order of statements are the point. PostgreSQL 17.

## The tests

987 test runs with TestNG, against a real PostgreSQL in Docker, over HTTP like any client:

- `TransferTest`: what one transfer does, what the same key does the second time, a refusal that is
  remembered, an account emptied to exactly zero, and a `@DataProvider` with 16 bad requests (no key, a
  fraction, SQL in an account name, text that is not JSON).
- `ManyAtOnceTest` uses TestNG's `invocationCount` and `threadPoolSize` to run a method many times from a pool
  of threads, and `dependsOnMethods` to look at the database afterwards: one key 60 times at once (1 carried
  out, 59 repeats); 300 transfers in opposite directions between two accounts; 600 random transfers, many
  sent two or three times, some for more money than there is. Then the audit must be clean.
- `NaiveModeTest`: in naive mode the same request twice moves the money twice, and the audit says so.

## Decisions

- **The key is claimed before anything else**, in the same transaction as the work. Checking "have I seen
  this key?" first and inserting later leaves a gap in which two requests both see "no".
- **A refusal for lack of money is stored, a bad request is not.** "Not enough money" is an answer about the
  state of the ledger at that moment; the sender was told so, and a retry must not turn it into a yes later.
  A request that was malformed never claimed its key.
- **The same key with another body is an error (422)**, not a silent repeat of the first transfer.
- **A request the database stops gets 503 and `Retry-After`.** Nothing of it was kept, and with a key a retry
  is safe.
- **The database has no way out.** It is on a Docker network without internet; the ledger's port is bound to
  127.0.0.1; the container runs as a normal user with a read-only file system.

## How it was checked

`python tools/see_it_run.py` (needs Docker, Playwright and Chrome), here and on every push in GitHub Actions:
the TestNG tests, a short proof in both modes, then the live page in Chrome: a transfer sent with the
keyboard, the same request again, 30 at the same moment (1 carried out, 29 repeats), the same key for another
amount (422), too much money (409, and repeated), a storm of 800 more transfers with the books agreeing on the
page, nonsense refused. Then the recording page: plays, pauses, the slider reaches the end, fits a phone.

`python tools/see_it_run.py https://lukascs.github.io/ledger-kata/` checks the published page.

## Limits

- One copy of the service and one PostgreSQL on one computer. The design does not depend on a single copy, but
  several copies were not run.
- Keys are kept for ever. A real system removes them after some time.
- There is no sign-in: anyone who reaches the port can move money between the eight accounts. The port is
  bound to this computer only.
- The time figures come from one laptop and one run, with client and server on the same machine. They show
  the difference between the modes, not what a server would do.
- PostgreSQL is set to find deadlocks after 100 ms instead of 1 s, so that the naive run ends in minutes. Safe
  mode had no deadlock in any run.
- The published page is a recording. Sending transfers only works on the live page.
