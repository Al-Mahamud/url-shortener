package com.urlshortener.cache;

import com.urlshortener.config.CacheProperties;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.concurrent.TimeUnit;

/**
 * Redis in front of the link table.
 *
 * <h2>Cache-aside, and the four things people leave out</h2>
 *
 * The textbook version is "look in cache, on miss read the database and put it back". That
 * version has four holes, and every one of them is a real incident:
 *
 * <ol>
 *   <li><b>No negative caching</b> → a flood of nonexistent codes reaches the database
 *       unimpeded, because misses are never remembered. Phase 1 measured this at 100%
 *       penetration. An attacker needs no account and no cleverness, just a loop.</li>
 *   <li><b>No stampede protection</b> → the instant a hot key expires, every concurrent
 *       request misses at once and they <em>all</em> query the database for the same row.
 *       The cache does the most damage precisely when the item is most popular.</li>
 *   <li><b>Careless invalidation ordering</b> → write the cache before the database and a
 *       badly-timed interleaving leaves the wrong value cached until the TTL expires. See
 *       {@link #evict}.</li>
 *   <li><b>Treating a cache outage as an outage</b> → if every Redis error propagates, adding
 *       a cache to make the system faster has made it <em>less</em> available. See
 *       {@link #failOpen}.</li>
 * </ol>
 */
@Component
public class LinkCache {

    private static final Logger log = LoggerFactory.getLogger(LinkCache.class);

    private static final String KEY_PREFIX = "link:";
    private static final String LOCK_PREFIX = "lock:";

    /**
     * Marks "we checked, and this code does not exist".
     *
     * <p>Starts with a NUL byte so it cannot be confused with a real serialized entry — a
     * legitimate value always begins with a digit. Distinguishing "cached: absent" from
     * "not cached" is the entire point of negative caching; a sentinel that could collide
     * with real data would defeat it.
     */
    private static final String NOT_FOUND_SENTINEL = "\0NF";

    private final StringRedisTemplate redis;
    private final CacheProperties props;

    private final Counter hits;
    private final Counter misses;
    private final Counter negativeHits;
    private final Counter stampedeWaits;
    private final Counter stampedeFallbacks;
    private final Counter errors;
    private final Counter circuitSkips;

    /** Consecutive failures before the cache is bypassed entirely. */
    private static final int CIRCUIT_FAILURE_THRESHOLD = 5;

    /**
     * How long to bypass Redis before trying again.
     *
     * <p>Short enough that recovery is quick, long enough that the retries are a rounding
     * error rather than a per-request tax.
     */
    private static final long CIRCUIT_COOLDOWN_MILLIS = 5_000;

    private final java.util.concurrent.atomic.AtomicInteger consecutiveFailures =
            new java.util.concurrent.atomic.AtomicInteger();
    private volatile long circuitOpenUntil;

    public LinkCache(StringRedisTemplate redis, CacheProperties props, MeterRegistry registry) {
        this.redis = redis;
        this.props = props;

        this.hits = Counter.builder("shortener.cache.hits").register(registry);
        this.misses = Counter.builder("shortener.cache.misses").register(registry);
        this.negativeHits = Counter.builder("shortener.cache.negative_hits")
                .description("requests for codes we already knew did not exist").register(registry);
        this.stampedeWaits = Counter.builder("shortener.cache.stampede_waits")
                .description("requests that lost the load race and waited for the winner")
                .register(registry);
        this.stampedeFallbacks = Counter.builder("shortener.cache.stampede_fallbacks")
                .description("requests that waited, gave up, and queried the database anyway")
                .register(registry);
        this.errors = Counter.builder("shortener.cache.errors")
                .description("Redis operations that failed and fell through to the database")
                .register(registry);
        this.circuitSkips = Counter.builder("shortener.cache.circuit_skips")
                .description("cache calls skipped entirely because the circuit was open")
                .register(registry);
    }

    // ------------------------------------------------------------------ reads

    /**
     * Looks up a code. Never throws for cache-level problems — a Redis failure is reported as
     * {@link Lookup#MISS} so the caller degrades to the database.
     */
    public Lookup get(String code) {
        String raw = failOpen(() -> redis.opsForValue().get(KEY_PREFIX + code), null);

        if (raw == null) {
            misses.increment();
            return Lookup.miss();
        }
        if (NOT_FOUND_SENTINEL.equals(raw)) {
            negativeHits.increment();
            return Lookup.knownAbsent();
        }
        hits.increment();
        return Lookup.hit(CachedLink.deserialize(raw));
    }

    // ------------------------------------------------------------------ writes

    /**
     * Caches a resolved link.
     *
     * <p>The TTL is clamped to the link's own expiry. Without that clamp a link that expires
     * in five minutes, cached for an hour, would keep redirecting for another fifty-five —
     * the cache silently overriding a business rule. Anything that makes data conditionally
     * valid has to be reflected in how long you are willing to remember it.
     */
    public void put(String code, CachedLink link, OffsetDateTime expiresAt) {
        Duration ttl = props.getTtl();
        if (expiresAt != null) {
            Duration untilExpiry = Duration.between(OffsetDateTime.now(), expiresAt);
            if (untilExpiry.isNegative() || untilExpiry.isZero()) {
                return; // already expired — caching it would resurrect it
            }
            if (untilExpiry.compareTo(ttl) < 0) {
                ttl = untilExpiry;
            }
        }
        final Duration finalTtl = ttl;
        failOpen(() -> {
            redis.opsForValue().set(KEY_PREFIX + code, link.serialize(), finalTtl);
            return null;
        }, null);
    }

    /**
     * Records that a code does not exist.
     *
     * <p>This single line is the whole defence against cache penetration. Without it, every
     * request for a nonexistent code is a guaranteed database query — so the cheapest way to
     * attack the database is to ask for things that are not there, and no amount of caching
     * real data helps, because none of it is ever hit.
     */
    public void putNegative(String code) {
        failOpen(() -> {
            redis.opsForValue().set(KEY_PREFIX + code, NOT_FOUND_SENTINEL, props.getNegativeTtl());
            return null;
        }, null);
    }

    /**
     * Removes a code from the cache.
     *
     * <h2>Why callers must write the database FIRST, then call this</h2>
     *
     * The tempting alternative — update the cache to the new value, then write the database —
     * is broken by this interleaving:
     *
     * <pre>
     *   T1: writes cache = new value
     *   T2: misses (key evicted), reads OLD value from the database
     *   T1: writes database = new value
     *   T2: writes cache = OLD value      &lt;-- stale, and it will sit there for a full TTL
     * </pre>
     *
     * Delete-after-write is not immune either, but its remaining race is far narrower and it
     * fails toward "extra database read" rather than "wrong answer served for an hour".
     * Prefer a design whose failure mode is a slow request over one whose failure mode is a
     * wrong one.
     *
     * <p>Deleting rather than overwriting also means a cache entry only ever gets written by
     * code that has just read the database, so there is exactly one writer of truth.
     */
    public void evict(String code) {
        failOpen(() -> redis.delete(KEY_PREFIX + code), null);
    }

    // ------------------------------------------------------------------ stampede control

    /**
     * Tries to become the one request that loads this code from the database.
     *
     * <p>{@code SET key value NX PX ttl} is atomic: exactly one caller across every
     * application instance gets {@code true}. The PX expiry is what stops a crashed holder
     * from wedging the key permanently — a lock without a timeout is a future outage.
     */
    public boolean acquireLoadLock(String code) {
        Boolean acquired = failOpen(() -> redis.opsForValue().setIfAbsent(
                LOCK_PREFIX + code, "1", props.getLockTtl().toMillis(), TimeUnit.MILLISECONDS), null);
        // On a Redis failure this returns null; treating that as "acquired" is the right
        // default, because the fallback is simply that everyone queries the database — which
        // is exactly where we were before the cache existed.
        return acquired == null || acquired;
    }

    public void releaseLoadLock(String code) {
        failOpen(() -> redis.delete(LOCK_PREFIX + code), null);
    }

    /**
     * Called by requests that lost the lock race. Polls briefly for the winner's result.
     *
     * @return the winner's answer, or {@link Lookup#MISS} if it did not arrive in time — in
     *         which case the caller queries the database itself. Slower than waiting longer,
     *         but a request must never fail just because a different request was slow.
     */
    public Lookup awaitLoader(String code) {
        stampedeWaits.increment();
        long deadline = System.nanoTime() + props.getStampedeMaxWait().toNanos();
        long pollMillis = Math.max(1, props.getStampedePollInterval().toMillis());

        while (System.nanoTime() < deadline) {
            try {
                Thread.sleep(pollMillis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            String raw = failOpen(() -> redis.opsForValue().get(KEY_PREFIX + code), null);
            if (raw != null) {
                if (NOT_FOUND_SENTINEL.equals(raw)) {
                    return Lookup.knownAbsent();
                }
                return Lookup.hit(CachedLink.deserialize(raw));
            }
        }
        stampedeFallbacks.increment();
        return Lookup.miss();
    }

    // ------------------------------------------------------------------ resilience

    /**
     * Runs a Redis operation, swallowing failures and returning a fallback.
     *
     * <p>A cache exists to make a system faster. If a Redis outage takes the whole service
     * down with it, the cache has quietly become a new single point of failure — and you
     * have traded availability for latency without meaning to.
     *
     * <p>So every Redis call here degrades to "cache miss", and a miss just means reading the
     * database. With Redis down the service behaves exactly like Phase 1: slower, working.
     * That is the correct failure mode, and it is worth the ugly try/catch to get it.
     */
    private <T> T failOpen(java.util.function.Supplier<T> op, T fallback) {
        // Circuit open: skip Redis entirely and pay nothing at all.
        if (circuitOpenUntil > System.currentTimeMillis()) {
            circuitSkips.increment();
            return fallback;
        }
        try {
            T result = op.get();
            consecutiveFailures.set(0);
            return result;
        } catch (RuntimeException e) {
            errors.increment();
            tripCircuitIfNeeded();
            // debug, not warn: if Redis is down this fires on every request, and a log flood
            // during an incident buries the one line that would have explained it.
            log.debug("cache operation failed, falling through to the database", e);
            return fallback;
        }
    }

    /**
     * Stops calling Redis after a run of consecutive failures.
     *
     * <h2>Why "fail open" was not enough</h2>
     *
     * The original {@link #failOpen} caught every Redis exception and fell through to the
     * database, which sounds like it covers an outage. Testing it with Redis actually stopped
     * showed otherwise: redirects returned a correct 302 and took <b>120 seconds each</b>.
     * Catching the exception did nothing about the time spent waiting to throw it.
     *
     * <p>Shortening the connect timeout to 200ms fixes the worst of that, but 200ms is still
     * paid on every request, on every Redis call in the request — a 40x latency regression
     * that lasts for the entire outage, and one that gets worse the more cache calls a
     * request makes.
     *
     * <p>The circuit breaker turns "fail open" into <b>fail fast and open</b>: after enough
     * consecutive failures, stop asking. Requests go straight to the database at Phase 1
     * speed, which is exactly the degradation that was promised. After a cooldown one request
     * is allowed through to check whether Redis is back.
     *
     * <p>The general principle: a timeout bounds one call, a circuit breaker bounds the
     * <em>cost of a persistent failure</em>. Retrying a dependency you have strong evidence
     * is down is pure latency with no upside.
     */
    private void tripCircuitIfNeeded() {
        if (consecutiveFailures.incrementAndGet() >= CIRCUIT_FAILURE_THRESHOLD) {
            long until = System.currentTimeMillis() + CIRCUIT_COOLDOWN_MILLIS;
            // Only log on the transition, not on every failure while it stays open.
            if (circuitOpenUntil <= System.currentTimeMillis()) {
                log.warn("Redis appears down after {} consecutive failures — bypassing the cache "
                                + "for {}ms. Requests will be served from the database.",
                        consecutiveFailures.get(), CIRCUIT_COOLDOWN_MILLIS);
            }
            circuitOpenUntil = until;
            consecutiveFailures.set(0);
        }
    }

    /** True when the cache is currently being bypassed. Surfaced on the stats endpoint. */
    public boolean isCircuitOpen() {
        return circuitOpenUntil > System.currentTimeMillis();
    }

    // ------------------------------------------------------------------ result type

    /** Three-state result: a cache lookup can find a value, find "no such link", or find nothing. */
    public static final class Lookup {

        private static final Lookup MISS = new Lookup(State.MISS, null);
        private static final Lookup KNOWN_ABSENT = new Lookup(State.KNOWN_ABSENT, null);

        public enum State {
            /** Cached value found. */
            HIT,
            /** We have previously checked, and there is no such link. Do not ask the database. */
            KNOWN_ABSENT,
            /** Nothing cached. The caller must consult the database. */
            MISS
        }

        private final State state;
        private final CachedLink link;

        private Lookup(State state, CachedLink link) {
            this.state = state;
            this.link = link;
        }

        static Lookup hit(CachedLink link) {
            return new Lookup(State.HIT, link);
        }

        static Lookup miss() {
            return MISS;
        }

        static Lookup knownAbsent() {
            return KNOWN_ABSENT;
        }

        public State state() {
            return state;
        }

        public CachedLink link() {
            return link;
        }
    }
}
