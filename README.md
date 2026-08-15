# URL Shortener

A URL shortener built under three constraints that turn an otherwise trivial CRUD app into
something worth building:

1. **Redirects are served from cache, never the database.**
2. **Short codes are collision-free under concurrent writes** — provably, not probabilistically.
3. **Click analytics are recorded without slowing down the redirect.**

The constraints are the point. Each one is built in a phase of its own, and each phase ends
with a measurement rather than an assertion. [PLAN.md](PLAN.md) has the design; this file has
the results.

## Stack

Java 17 · Spring Boot 3.5 · MyBatis · Oracle Free 23ai · Redis 7 · Flyway · Gradle · k6

## Running

```powershell
docker compose up -d        # Oracle + Redis, health-checked
docker compose ps           # wait for both to report healthy
.\run.ps1 bootRun           # sets JAVA_HOME, since `java` is not on PATH here
```

```powershell
.\run.ps1 test              # 27 unit tests, no external dependencies
.\run.ps1 integrationTest   # 3 tests, needs docker compose up
```

Load tests (k6 in Docker, nothing to install):

```powershell
docker run --rm -i -e MODE=hot    grafana/k6 run - < loadtest/redirect.js
docker run --rm -i -e MODE=spread grafana/k6 run - < loadtest/redirect.js
docker run --rm -i -e MODE=flood  grafana/k6 run - < loadtest/redirect.js
docker run --rm -i -e MODE=repeat grafana/k6 run - < loadtest/redirect.js
```

| Service | Address | Credentials |
|---------|---------|-------------|
| Oracle | `localhost:1521/FREEPDB1` | `shortener` / `shortener` |
| Redis | `localhost:6379` | none |
| Stats | `GET /api/v1/system/stats` | — |

---

# Results

All measured on one laptop: 50 concurrent VUs, k6 in Docker against the app on the host.
Absolute numbers include loopback overhead; every phase is measured identically, so the
comparisons are what matter.

## The headline

| | Phase 1 (naive) | Phase 3 (+cache) | Phase 4/5 (+async) |
|---|---|---|---|
| Redirect p50 | 79.96 ms | 74.38 ms | **17.77 ms** |
| Redirect p95 | 178.98 ms | 134.64 ms | **33.63 ms** |
| **Redirect p99** | **324.4 ms** | 181.79 ms | **51.03 ms** |
| Redirect max | 804.95 ms | 502.6 ms | **124.56 ms** |
| Throughput | 513 req/s | 602 req/s | **2,421 req/s** |
| DB reads on the hot path | 16,074 of 16,074 | 1 of 18,471 | **1 of 50,264** |
| Sync click writes on the hot path | 16,074 | 18,471 | **0** |
| Cache hit ratio | n/a | 99.18% | **99.9%+** |

**p99 fell 6.4×. Throughput rose 4.7×.** Same hardware, same database, same SQL. Nothing was
made faster — work was moved off the request thread or stopped happening at all.

## Every workload

Final build, all four traffic shapes:

| Mode | What it simulates | p99 | Throughput | DB reads |
|------|-------------------|-----|------------|----------|
| `hot` | one viral link | 51.03 ms | 2,421 req/s | **1** of 50,264 |
| `spread` | 200-link working set | 44.14 ms | 2,197 req/s | **201** of 48,509 |
| `flood` | attack: distinct random codes | 14.58 ms | 792 req/s | **0** of 40,891 |
| `repeat` | dead link being shared | 28.84 ms | 876 req/s | **0** of 38,575 |

`spread` is the honest one: 201 database reads for 200 links means each link was fetched
exactly once and never again.

## Code generation

Identical workload, 8 threads × 1,000 concurrent inserts, only the generator differs:

| | random-retry | sequence-scrambled |
|---|---|---|
| Rows written | 8,000 | 8,000 |
| **Retries** | **120** | **0** |
| Distinct codes | 8,000 | 8,000 |

Six consecutive sequence ids, live:

| id | code |
|----|------|
| 72 | `uInQWVE` |
| 73 | `WcWEOt9` |
| 74 | `8wF2HH4` |
| 75 | `lFxq9ez` |

Sequential ids (uniqueness is Oracle's problem, already solved) behind codes with no visible
ordering (so the database cannot be enumerated by counting, and two ids cannot be subtracted
to measure your growth rate).

## The analytics pipeline

| | |
|---|---|
| Events queued | 49,568 |
| Events **dropped** | **0** |
| Flush cycles | 664 — **75 events per Redis round trip** |
| Persisted to Oracle | 49,568 (100%) |
| Consumer lag | **0** |

## Index and rollup evidence

`EXPLAIN PLAN` against 235,962 click events. Same query in all three:

| Index | Plan | Cost |
|-------|------|------|
| `(link_id, occurred_at)` — correct | `INDEX RANGE SCAN` | **3** |
| `(occurred_at, link_id)` — reversed | `INDEX RANGE SCAN` | 10 |
| none | `TABLE ACCESS FULL` | **889** |

The right index is **296× cheaper** than none. The reversed one is only 3× worse here
because every row in this dataset happens to fall on a single day — with data spread over
months, a date-leading index would have to scan every link's events in the window. Column
order is not cosmetic; it decides whether both predicates can be used.

Rollup vs. aggregating raw events, for a link with 97,371 clicks — **identical answer**:

| | Logical reads | Elapsed |
|---|---|---|
| `link_daily_stat` (rollup) | **3** | 0.01s |
| `click_event` (raw `GROUP BY`) | **3,220** | 0.08s |

**1,073× fewer block reads.** And the asymmetry is the real point: the rollup stays at 3 as
the link grows, while the raw query grows linearly with clicks — it gets slower every day the
product succeeds.

## Surviving a Redis outage

`docker stop shortener-redis`, then measure:

| | Before the fix | After |
|---|---|---|
| Redirect with Redis down | 302 in **120 seconds** | 302 in **~6 ms** |
| Unknown code | — | 404, correct |
| Create link | — | 201, correct |
| Recovery when Redis returns | — | automatic, ~4 ms |

**20,000× faster in the failure case.** See "fail open is not enough" below.

---

# What each constraint actually taught

### 1. "Add a cache" is not a defence

Caching took the database from 16,074 queries to 1. It did **nothing** against an attacker.

With negative caching fully working, a flood of distinct random codes produced **18,165
database reads from 18,165 requests — 100% penetration, unchanged from Phase 1.** Negative
caching remembers *specific* missing keys, so it defends perfectly against the same dead link
being requested a million times, and not at all against someone who never asks twice.

A cache only helps with repetition. An attacker who controls the keys chooses not to repeat.

The fix is a Bloom filter over every existing code, checked *before* the cache: not "what is
this code?" but "does it exist at all?" — one bit, from ~1.2 MB of memory, no network call.
Result: **0 database reads and 0 Redis calls** across 40,891 attack requests.

The asymmetry is the design. A Bloom filter yields false positives but **never** false
negatives. A false positive costs one wasted lookup that the negative cache then absorbs; a
false negative would mean a real link 404-ing from memory. The error falls on the harmless
side by construction — getting the *direction* of the uncertainty right is what makes the
structure usable at all.

### 2. Fail open is not enough — fail fast and open

`LinkCache` wrapped every Redis call in a try/catch that fell through to the database, which
looks like a complete answer to "what if Redis dies?"

Testing it with Redis actually stopped: redirects returned a **correct 302, in 120 seconds.**

Catching the exception did nothing about the time spent waiting to throw it. Three separate
things were missing, and each is a distinct lesson:

- **A command timeout is not a connect timeout.** The 500ms command timeout never applied,
  because there was no connection to send a command on. Commands bound how long a *healthy*
  server may take to answer; only a connect timeout bounds how long an *unreachable* one takes
  to fail — and only the second matters during an outage.
- **The connection pool blocked forever.** commons-pool2 defaults `max-wait` to −1.
- **200ms × every request is still an outage.** Even correctly bounded, paying the timeout on
  every call is a 40× latency regression for the duration. A circuit breaker turns that into a
  fixed cost: after 5 consecutive failures, stop asking for 5 seconds. A timeout bounds one
  call; a circuit breaker bounds the cost of a *persistent* failure.

### 3. Removing a risk relocates it

Making the generator collision-free deleted the retry loop — and moved the collision risk
somewhere less obvious:

- A **custom alias** can occupy a code the sequence will later generate. With no retry loop,
  that insert now hard-fails: a 500 for an ordinary user, six months after the cause, with
  nothing in the logs to connect them. Fixed by making the keyspaces disjoint by construction
  (`ReservedAliasException`).
- **Negative caching means the cache holds assertions about things that don't exist**, so
  *creating* a link is a write that invalidates cache entries. Without an evict on create,
  probing `/promo-x`, getting a 404, then creating that alias leaves it 404-ing for 58 more
  seconds — the database right, the service lying.

A guarantee that holds inside one code path says nothing about the column.

### 4. Decoupling means failures get quieter, not rarer

Two bugs took the analytics pipeline down completely while **every request-path metric stayed
perfect**:

- `XREADGROUP ... BLOCK 2000` against a 500ms client timeout — every read died before it could
  return. Blocking and non-blocking work cannot share a connection pool; they want opposite
  timeouts. (The `@Qualifier` on the second factory is load-bearing: without it Spring resolves
  by type, picks the `@Primary` one, and silently recreates the bug.)
- `NOGROUP` was unrecoverable. A stray `FLUSHALL` destroyed the consumer group and the worker
  logged the same error forever; the stream grew to 97,371 entries. Not just operator error —
  failover to an empty replica or a restart without persistence does the same. A consumer must
  be able to rebuild what it consumes from.

That is the bargain of decoupling: you gain that analytics can break without touching
redirects, and you take on the obligation to notice that analytics broke.

### 5. Optimising the part you were thinking about

Phase 3 took the database from 16,074 reads to 1 — and p99 only fell from 324ms to 182ms,
because the synchronous click INSERT was still on the hot path. The read had never been the
whole cost. Caching is sold as *the* fix for read-heavy systems and it did exactly what it
promised; it just wasn't sufficient on its own.

### 6. You cannot test what you cannot reproduce

At the real 62⁷ keyspace, the random generator will not collide during a test — 3.5 trillion
slots against 8,000 rows is about one chance in a billion. It passes every check you have and
then fails years later at scale.

`CodeCollisionConcurrencyTest` shrinks the code length to 3 characters (238,328 slots) to
compress birthday statistics into ten seconds. The observed 120 retries matches the ~134 that
`n²/2M` predicts, which is how you know the test measures what it claims. Making a rare
failure reproducible by shrinking the space it hides in is a technique worth keeping.

---

# Answers, with numbers

**What is the p99 of a redirect, and what fraction touched Oracle?**
51 ms; 1 request in 50,264.

**What happens when 10,000 people request the same new link in the same second?**
One database query. The stampede lock made 67 requests wait for the winner; **0** fell through.

**What happens when someone floods you with codes that don't exist?**
40,891 requests, **0** database reads, **0** Redis calls — rejected from memory by the Bloom
filter. Negative caching alone let 100% of it through.

**Can you prove the generator cannot collide?**
Yes. `IdScramblerTest` scrambles **all 238,328** values of the 3-character keyspace and asserts
the output is a permutation — none produced twice, none skipped. A complete proof for that
modulus; the algebra generalises to 62⁷ because coprimality is all the argument depended on.

**Does turning analytics on slow down redirects?**
No sync writes remain on the hot path. Worker idle: p99 30.89 ms. Worker live on the *same
laptop*, batch-inserting 49,568 rows: p99 90 ms. In production those are different machines.

**What breaks if the analytics worker is down for an hour?**
Nothing user-facing. Events accumulate in the stream; when it returns it drains them. Measured:
a 97,371-event backlog cleared with **0 duplicates**.

**What happens if Redis dies?**
Redirects, 404s and creates all stay correct, at ~6 ms — the service degrades to Phase 1
behaviour, which is exactly what was promised. Recovery is automatic.

---

# Phase status

| Phase | Status |
|-------|--------|
| 0 — Infrastructure | done |
| 1 — Deliberately wrong baseline | done — baseline measured |
| 2 — Collision-free codes | done — 0 retries vs 120, bijection proved exhaustively |
| 3 — Cache-aside read path | done — 99.18% hit ratio, + Bloom filter |
| 4 — Analytics off hot path | done — p99 324→51 ms, 0 sync writes |
| 5 — Measure, attack, document | done — this file |

## Not done (deliberately)

Honest list of what a production system would need and this does not have:

- **Bloom filter is per-instance.** A link created on instance A is invisible to instance B's
  filter until restart. Multi-node needs Redis pub/sub on create, or RedisBloom.
- **Startup filter load is one query.** Fine into the low millions; page by id beyond that.
- **The scrambler is obfuscation, not encryption.** Two `(id, code)` pairs and schoolbook
  algebra recover `K` and `C`, after which every future code is predictable. Adequate for
  stopping enumeration, useless if codes must be secret. A keyed Feistel network is the upgrade.
- **No rate limiting**, no auth, no per-user quotas.
- **One sequence round trip per create.** HiLo block allocation would remove it.
- **Integration tests point at a running container** rather than Testcontainers, so they are
  not hermetic.
