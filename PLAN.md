# URL Shortener — Build Plan

A URL shortener built under three hard constraints. The constraints are the point; the
CRUD is incidental.

| # | Constraint | What it forces you to learn |
|---|------------|-----------------------------|
| 1 | Redirects are served from cache, **never** the database | cache-aside, TTL, negative caching, stampede protection, invalidation ordering |
| 2 | Short codes are collision-free **under concurrent writes** | why "random + retry" is a trap; sequences, base62, reversible integer permutation |
| 3 | Click analytics recorded **without slowing the redirect** | keeping writes off the hot path, queues, Redis Streams, consumer groups, batch inserts |

## Stack

| Layer | Choice | Why |
|-------|--------|-----|
| Language | Java 17 | JDK 17.0.20 already installed |
| Framework | Spring Boot 3.5.x | matches day job |
| Persistence | MyBatis 3 (`mybatis-spring-boot-starter`) | matches day job; explicit SQL makes indexing lessons visible |
| Database | Oracle Free 23ai (Docker) | matches day job; `SEQUENCE ... CACHE` is central to Constraint 2 |
| Cache / queue | Redis 7 (Docker) | strings + Streams in one dependency |
| Migrations | Flyway | versioned schema, real-world habit |
| Build | Gradle 8.9 (Kotlin DSL) + wrapper | already installed |
| Load test | k6 (Docker) | p50/p95/p99 without installing anything |

**Portability note:** every Oracle-specific thing lives in the MyBatis XML mappers and
Flyway migrations. If the Oracle container is too heavy on your machine, swapping to
Postgres touches exactly two directories and nothing in the Java code.

---

## Architecture

```
                         ┌──────────────────────────────┐
   GET /{code}           │  RedirectController          │
  ──────────────────────>│  1. Redis GET link:{code}    │──── HIT ──> 302 Location
                         │  2. miss → lock → DB → fill  │             (target: p99 < 5ms)
                         │  3. offer(ClickEvent) ───────┼──┐  non-blocking, bounded queue
                         └──────────────────────────────┘  │  drops on overflow, never blocks
                                                           v
                                            ┌────────────────────────┐
                                            │ in-process ring buffer │
                                            │ flusher thread, 50ms   │
                                            └───────────┬────────────┘
                                                        │ XADD (pipelined, MAXLEN ~1M)
                                                        v
                                            ┌────────────────────────┐
                                            │ Redis Stream "clicks"  │
                                            └───────────┬────────────┘
                                                        │ XREADGROUP BLOCK 2000 COUNT 500
                                                        v
                    ┌───────────────────────────────────────────────────────┐
                    │ Analytics worker (separate Spring profile / process)  │
                    │  • MyBatis ExecutorType.BATCH insert → click_event    │
                    │  • MERGE rollup → link_daily_stat                     │
                    │  • XACK, XAUTOCLAIM for dead consumers                │
                    └───────────────────────────────────────────────────────┘

   POST /api/v1/links ──> LinkService ──> seq.nextval → scramble() → base62() → code
                                     └──> INSERT (no uniqueness check needed, ever)
```

### Constraint 1 — reads from cache

Cache-aside, with the four failure modes people usually skip:

- **Miss path** — `SET link:{code} <url> EX 3600`, TTL capped at the link's own `expires_at`.
- **Negative caching** — a miss caches the sentinel `\0NF` for 60s. Without this, anyone
  hammering random 7-char codes sends 100% of that traffic to Oracle (cache penetration).
- **Stampede protection** — 1,000 concurrent misses on the same hot key must produce
  **one** DB query, not 1,000. `SET lock:{code} NX PX 200`; losers do a short spin-and-reread.
- **Invalidation** — update/delete does *DB first, then `DEL` the key* — never `SET`.
  The plan documents the interleaving that makes "write cache then DB" go permanently stale.

Exposed metric: hit ratio, miss ratio, negative-hit ratio, DB-read count.

### Constraint 2 — collision-free codes

The naive design is `randomBase62(7)` + `INSERT` + catch unique-violation + retry. It works
until it doesn't: retry rate grows with table size, and a burst of concurrent writers turns
retries into a thundering herd. It also makes every insert do a read.

This build instead makes collisions **structurally impossible**:

1. `link_id_seq.NEXTVAL` (with `CACHE 100`) → a globally unique `long`. Oracle guarantees
   uniqueness across sessions, RAC nodes, and restarts. Zero coordination in app code.
2. Raw sequence values are sequential, so codes would be enumerable (`aaab`, `aaac`, …) —
   a real privacy leak, and a competitive-intelligence leak for a business.
   Fix: a **reversible integer permutation** before encoding.
   `scramble(id) = (id * K) mod 62^7`, where `K` is odd and coprime with `62^7`.
   Because `gcd(K, 62^7) = 1`, `K` has a modular inverse — the map is a *bijection*.
   Distinct ids ⇒ distinct codes, provably, with no lookup.
3. Base62-encode the scrambled value → a 7-character code that looks random.
4. **Custom aliases** are the one path that *does* need a uniqueness check — a `UNIQUE`
   constraint plus `DuplicateKeyException` → HTTP 409. Custom codes are stored with a
   reserved-prefix rule so they can never collide with the generated keyspace.

Tests that must pass: bijection round-trip over 1M ids, and a 32-thread × 5,000-insert
concurrency test asserting `COUNT(DISTINCT code) == COUNT(*)`.

### Constraint 3 — analytics off the hot path

Three layers, each removing work from the redirect:

1. The controller calls `queue.offer(event)` on a bounded `ArrayBlockingQueue` — **never**
   `put()`. If the queue is full, the event is dropped and a counter increments. Analytics
   are lossy by design; redirects are not.
2. A flusher thread drains up to 500 events every 50ms and pipelines them as `XADD` into
   a capped Redis Stream. Even a 0.5ms Redis round-trip is too much to do inline —
   that's the lesson.
3. A separate worker process reads via consumer group, batch-inserts into `click_event`
   with `ExecutorType.BATCH`, and `MERGE`s daily rollups. At-least-once delivery, so the
   rollup is idempotent per `(link_id, day)` and duplicates are tolerated.

Crash recovery via `XAUTOCLAIM` on the pending-entries list. Graceful shutdown drains the
in-memory queue before exit.

### Indexing lessons made explicit

- `UNIQUE INDEX ON link(code)` — the *only* index the lookup needs, and the redirect path
  is designed never to use it.
- `INDEX ON click_event(link_id, occurred_at)` — column order matters; the plan includes
  the `EXPLAIN PLAN` output showing range-scan vs full-scan.
- No index on `long_url` — deliberately, with the write-amplification reasoning written down.
- The `link_daily_stat` rollup exists so the stats API never scans raw events.

---

## API surface

| Method | Path | Purpose |
|--------|------|---------|
| `POST` | `/api/v1/links` | create; body `{url, customAlias?, expiresAt?}` → 201 `{code, shortUrl}` |
| `GET` | `/{code}` | the hot path — 302 redirect, cache-only |
| `GET` | `/api/v1/links/{code}` | metadata (not the hot path) |
| `DELETE` | `/api/v1/links/{code}` | soft-delete + cache evict |
| `GET` | `/api/v1/links/{code}/stats?from=&to=` | served from `link_daily_stat` rollup |
| `GET` | `/api/v1/system/stats` | cache hit ratio, queue depth, drop count, consumer lag |

---

## Phases

Each phase ends with something runnable and **one measurable claim**. Nothing is built
before the phase that proves it's needed.

### Phase 0 — Infrastructure that actually boots
Gradle + Spring Boot skeleton, wrapper, `JAVA_HOME` wiring for this machine.
`docker-compose.yml` with Oracle Free + Redis, health checks, named volumes.
Flyway `V1__baseline.sql`. `GET /actuator/health` returns UP with both components.
**Claim:** `docker compose up` + `gradlew bootRun` → green health check from a cold machine.

### Phase 1 — The deliberately wrong version
Create + redirect, straight from Oracle, no cache, random-code-with-retry generation,
synchronous `INSERT` into `click_event` on every redirect. MyBatis mappers, Flyway schema.
**Claim:** measured p50/p95/p99 baseline under k6. This is the number every later phase
is judged against. *Building the slow version first is not wasted work — without it, the
optimizations are cargo cult.*

### Phase 2 — Collision-free code generation
Oracle sequence with `CACHE`, `Base62Codec`, `IdScrambler` with modular inverse.
Bijection property test over 1M ids. 32-thread concurrency test asserting zero collisions —
**run against Phase 1's random-retry generator first to watch it produce retries**, then
against the sequence version to watch the retry count go to zero.
Custom alias path with 409 handling and reserved-keyspace separation.
**Claim:** zero collisions and zero retries at 160k concurrent inserts; measured
insert-throughput delta vs Phase 1.

### Phase 3 — Cache-aside read path
Redis `StringRedisTemplate`, cache-aside with TTL, negative caching, stampede lock,
invalidation on delete/update, hit-ratio metrics endpoint.
**Claim:** p99 drops from the Phase 1 baseline to single-digit ms; DB query count for
10k redirects on a hot link goes from 10,000 to 1. Plus a cache-penetration test showing
the negative cache absorbing a random-code flood.

### Phase 4 — Analytics off the hot path
Bounded queue + flusher thread + Redis Stream + consumer-group worker + batch insert +
daily rollups + `XAUTOCLAIM` recovery + graceful drain on shutdown.
**Claim:** redirect p99 is unchanged whether analytics are on or off (this is the whole
point), consumer keeps up under sustained load, and killing the worker mid-flight loses
zero acknowledged events.

### Phase 5 — Measure, attack, write it down
k6 scripts for: hot-key load, cold-key load, random-code flood, mixed read/write.
Grafana-free reporting — a table of numbers per phase in the README, plus `EXPLAIN PLAN`
output for the indexed and unindexed queries.
**Claim:** a README that states, with real numbers, what each constraint bought.

### Phase 6 — Stretch (optional)
HiLo batched ID allocation (one sequence round-trip per 100 links), rate limiting,
startup cache warming for top-N links, Testcontainers integration tests,
Feistel-network scrambler as an upgrade over the multiplicative one.

---

## What "done" looks like

A README that answers, with measurements rather than adjectives:

- What is the p99 of a redirect, and what fraction of them touched Oracle?
- What happens to the DB when 10,000 people request the same new link in the same second?
- What happens when someone floods you with codes that don't exist?
- Can you prove the code generator cannot collide, rather than hoping it won't?
- Does turning analytics on slow down redirects? By how much?
- What breaks if the analytics worker is down for an hour? (Answer: nothing user-facing.)
