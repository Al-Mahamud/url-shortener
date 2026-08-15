package com.urlshortener.service;

import com.urlshortener.cache.CachedLink;
import com.urlshortener.cache.CodeFilterService;
import com.urlshortener.cache.LinkCache;
import com.urlshortener.codec.Base62;
import com.urlshortener.domain.ClickEvent;
import com.urlshortener.domain.Link;
import com.urlshortener.analytics.ClickEventQueue;
import com.urlshortener.mapper.LinkMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.util.HexFormat;

/**
 * Phase 1 implementation.
 *
 * <p>Everything here is intentionally the naive version. Two of the three constraints are
 * actively violated, and the violations are labelled so the later phases have something
 * concrete to remove:
 *
 * <ul>
 *   <li>{@link #resolve} reads the database on every redirect (Constraint 1 violated).</li>
 *   <li>{@link #recordClick} writes the database on every redirect (Constraint 3 violated).</li>
 * </ul>
 */
@Service
public class LinkService {

    private static final Logger log = LoggerFactory.getLogger(LinkService.class);

    /**
     * How many times we will re-roll a random code before giving up.
     *
     * <p>There is no principled value for this. Too low and a plausible burst produces user
     * errors; too high and a genuinely exhausted keyspace turns into a slow hang instead of
     * a fast failure. Having to choose an arbitrary number here is itself the smell.
     */
    private static final int MAX_CODE_ATTEMPTS = 5;

    private final LinkMapper linkMapper;
    private final ClickEventQueue clickEventQueue;
    private final CodeGenerator codeGenerator;
    private final LinkCache linkCache;
    private final CodeFilterService codeFilter;
    private final String baseUrl;
    private final int generatedCodeLength;

    private final Counter createdCounter;
    private final Counter codeRetryCounter;
    private final Counter dbReadCounter;
    private final Counter syncClickWriteCounter;

    public LinkService(LinkMapper linkMapper,
                       ClickEventQueue clickEventQueue,
                       CodeGenerator codeGenerator,
                       LinkCache linkCache,
                       CodeFilterService codeFilter,
                       MeterRegistry meterRegistry,
                       @Value("${app.base-url:http://localhost:8080}") String baseUrl,
                       @Value("${app.code-length:7}") int generatedCodeLength) {
        this.linkMapper = linkMapper;
        this.clickEventQueue = clickEventQueue;
        this.codeGenerator = codeGenerator;
        this.linkCache = linkCache;
        this.codeFilter = codeFilter;
        this.baseUrl = baseUrl;
        this.generatedCodeLength = generatedCodeLength;

        this.createdCounter = Counter.builder("shortener.links.created")
                .description("links successfully created")
                .register(meterRegistry);
        // The number Phase 2 drives to zero.
        this.codeRetryCounter = Counter.builder("shortener.code.retries")
                .description("code generation attempts rejected by the unique constraint")
                .register(meterRegistry);
        // The number Phase 3 drives to (near) zero.
        this.dbReadCounter = Counter.builder("shortener.db.reads")
                .description("database reads on the redirect path")
                .register(meterRegistry);
        // Driven to zero by Phase 4 and kept here on purpose: a counter that stays at zero is
        // a live assertion that nothing has quietly reintroduced a write on the hot path.
        this.syncClickWriteCounter = Counter.builder("shortener.clicks.sync_writes")
                .description("click inserts performed inside the redirect request (must stay 0)")
                .register(meterRegistry);

        log.info("LinkService started with code generator '{}' (mayCollide={})",
                codeGenerator.name(), codeGenerator.mayCollide());
    }

    // ---------------------------------------------------------------- create

    @Transactional
    public Link create(String longUrl, String customAlias, OffsetDateTime expiresAt) {
        Link link = (customAlias != null && !customAlias.isBlank())
                ? createWithAlias(longUrl, customAlias.trim(), expiresAt)
                : createWithGeneratedCode(longUrl, expiresAt);

        // Clear any negative cache entry for this code.
        //
        // A real bug without it, and an obscure one: someone requests /launch, gets a 404,
        // and we cache "no such link" for 60 seconds. Two seconds later you create the alias
        // `launch` — and it 404s for the next 58 seconds. The link exists, the database is
        // right, and the service is lying about it.
        //
        // Negative caching means the cache now holds assertions about things that DO NOT
        // EXIST, and creating something is therefore a write that invalidates them. Easy to
        // miss, because it is not an update to any row that is cached.
        linkCache.evict(link.getCode());

        // Teach the filter about the new code. Without this, the code we just created would
        // be answered "definitely absent" from memory and 404 forever — the false negative
        // the whole structure is built to avoid, reintroduced by forgetting one line.
        codeFilter.register(link.getCode());
        return link;
    }

    /**
     * The generated-code path, complete with the retry loop.
     *
     * <p>Read this next to {@link #createWithAlias} — they are nearly identical, and in
     * Phase 2 they stop being so. A custom alias genuinely can be taken by someone else, so
     * it will always need a uniqueness check. A generated code only needs one because we
     * chose a generator that cannot promise uniqueness. One of those is a requirement; the
     * other is a self-inflicted wound.
     */
    private Link createWithGeneratedCode(String longUrl, OffsetDateTime expiresAt) {
        for (int attempt = 1; attempt <= MAX_CODE_ATTEMPTS; attempt++) {
            long id = linkMapper.nextId();
            Link link = new Link();
            link.setId(id);
            link.setCode(codeGenerator.generate(id));
            link.setLongUrl(longUrl);
            link.setCreatedAt(OffsetDateTime.now());
            link.setExpiresAt(expiresAt);
            link.setActive(1);
            link.setCustom(0);

            try {
                linkMapper.insert(link);
                createdCounter.increment();
                return link;
            } catch (DuplicateKeyException e) {
                // Only reachable when the generator may collide. Once Phase 2's generator is
                // wired in, this branch becomes dead code — and its deadness is the proof.
                if (!codeGenerator.mayCollide()) {
                    throw new IllegalStateException(
                            "generator '" + codeGenerator.name() + "' promised uniqueness but "
                                    + "produced a duplicate code: " + link.getCode(), e);
                }
                codeRetryCounter.increment();
                log.warn("code collision on '{}' (attempt {}/{}), retrying",
                        link.getCode(), attempt, MAX_CODE_ATTEMPTS);
                // Note the id burned by the failed attempt. Sequence values are not reused,
                // so retries leave permanent gaps — harmless, but a reminder that the retry
                // is not free even when it eventually succeeds.
            }
        }
        throw new CodeExhaustedException(MAX_CODE_ATTEMPTS);
    }

    /**
     * The custom-alias path. This one legitimately needs the uniqueness check, because the
     * name comes from outside the system and two users can genuinely want the same one.
     */
    private Link createWithAlias(String longUrl, String alias, OffsetDateTime expiresAt) {
        // Reject before touching the database. See ReservedAliasException for why this check
        // has to exist at all — removing the retry loop from the generated path moved the
        // collision risk here rather than eliminating it.
        if (isInsideGeneratedKeyspace(alias)) {
            throw new ReservedAliasException(alias, generatedCodeLength);
        }

        Link link = new Link();
        link.setId(linkMapper.nextId());
        link.setCode(alias);
        link.setLongUrl(longUrl);
        link.setCreatedAt(OffsetDateTime.now());
        link.setExpiresAt(expiresAt);
        link.setActive(1);
        link.setCustom(1);

        try {
            linkMapper.insert(link);
            createdCounter.increment();
            return link;
        } catch (DuplicateKeyException e) {
            // Let the constraint decide, rather than SELECT-then-INSERT. A pre-check would be
            // a race: two requests can both see "free" before either writes.
            throw new AliasTakenException(alias);
        }
    }

    // ---------------------------------------------------------------- read

    /**
     * The hot path, as of Phase 3: cache-aside with negative caching and stampede control.
     *
     * <p>Constraint 1 says redirects are served from cache, not the database. The database is
     * now only consulted when the cache genuinely does not know the answer — which, for a hot
     * link, means once per TTL rather than once per click.
     *
     * <p>Returns the minimum the redirect needs rather than a full {@link Link}: see
     * {@link CachedLink} for why the other columns are not worth carrying.
     */
    public CachedLink resolveForRedirect(String code) {
        // Cheapest possible rejection, and the only one that survives a flood of DISTINCT
        // random codes. A few nanoseconds of memory reads, no Redis round trip, no database.
        //
        // It has to come first: a cache cannot help with keys that are never requested twice,
        // so putting this after the cache lookup would still cost a network call per attack
        // request. See CodeExistenceFilter for the measurements that motivated it.
        if (codeFilter.definitelyAbsent(code)) {
            throw new LinkNotFoundException(code);
        }

        LinkCache.Lookup lookup = linkCache.get(code);

        switch (lookup.state()) {
            case HIT:
                return lookup.link();
            case KNOWN_ABSENT:
                // The negative cache earning its keep: a 404 that never touched Oracle.
                throw new LinkNotFoundException(code);
            case MISS:
            default:
                return loadOnMiss(code);
        }
    }

    /**
     * Miss path. At most one request per code loads from the database; the rest wait for it.
     *
     * <p>Without the lock, a hot key expiring at noon means every request in flight at noon
     * misses simultaneously and they all issue the same query. The busier the link, the worse
     * the spike — the cache fails hardest exactly where it was supposed to help most.
     */
    private CachedLink loadOnMiss(String code) {
        if (!linkCache.acquireLoadLock(code)) {
            // Someone else is already loading this code. Wait for their answer rather than
            // duplicating their work.
            LinkCache.Lookup waited = linkCache.awaitLoader(code);
            if (waited.state() == LinkCache.Lookup.State.HIT) {
                return waited.link();
            }
            if (waited.state() == LinkCache.Lookup.State.KNOWN_ABSENT) {
                throw new LinkNotFoundException(code);
            }
            // The winner was too slow. Fall through and query the database ourselves — a slow
            // request is always better than a failed one.
        }

        try {
            dbReadCounter.increment();
            Link link = linkMapper.findByCode(code);

            if (link == null || !link.followable()) {
                // We only get here if the filter said "maybe" — so either this is a genuine
                // Bloom false positive, or the link exists but is deleted/expired.
                if (link == null) {
                    codeFilter.recordFalsePositive();
                }
                // Remember the absence. This is what stops the SAME dead code being looked up
                // repeatedly — a deleted link still being shared, a broken href on a popular
                // page. It does nothing for codes that are never requested twice, which is
                // why the filter above exists.
                linkCache.putNegative(code);
                throw new LinkNotFoundException(code);
            }

            CachedLink cached = new CachedLink(link.getId(), link.getLongUrl());
            linkCache.put(code, cached, link.getExpiresAt());
            return cached;
        } finally {
            linkCache.releaseLoadLock(code);
        }
    }

    /** Metadata lookup. Not the hot path, so reading straight from the DB is correct here. */
    public Link findByCode(String code) {
        Link link = linkMapper.findByCode(code);
        if (link == null) {
            throw new LinkNotFoundException(code);
        }
        return link;
    }

    @Transactional
    public void deactivate(String code) {
        if (linkMapper.deactivateByCode(code) == 0) {
            throw new LinkNotFoundException(code);
        }
        // Database first, THEN evict. Never the other way round, and never "update the cache
        // to the new value" — see LinkCache#evict for the interleaving that makes the
        // alternatives serve a stale answer for a full TTL.
        //
        // A deleted link is deliberately NOT written to the cache as a negative entry here.
        // The next request will discover the absence and cache it, going through the same
        // one path that reads the database. Two places that can populate the cache is two
        // places that can populate it wrongly.
        linkCache.evict(code);
    }

    // ---------------------------------------------------------------- click recording

    /**
     * Records a click. As of Phase 4 this does no I/O whatsoever.
     *
     * <p>Note what is gone: the {@code @Transactional}, the mapper call, the database round
     * trip the user used to wait for. What remains is object construction, a SHA-256 of the
     * IP, and a non-blocking {@code offer()} onto a bounded in-memory queue.
     *
     * <p>The behaviour change that matters is in the failure modes, not the timings. Before,
     * anything wrong with the click table — slow index, full tablespace, lock contention —
     * became a broken redirect. Now the worst case is that the queue fills and events are
     * dropped, which shows up on a chart and nowhere else.
     *
     * <p>The timestamp is taken here rather than at insert time, on purpose: it must record
     * when the click happened, not when we got around to writing it down. Those can differ
     * by seconds under load, and the difference is exactly the sort of thing that makes
     * analytics quietly wrong.
     */
    public void recordClick(CachedLink link, String code,
                            String remoteAddr, String userAgent, String referer) {
        ClickEvent event = new ClickEvent();
        event.setLinkId(link.linkId());
        event.setCode(code);
        event.setOccurredAt(OffsetDateTime.now());
        event.setIpHash(hashIp(remoteAddr));
        event.setUserAgent(truncate(userAgent, 512));
        event.setReferer(truncate(referer, 1024));

        // Returns immediately whether or not there is room. The return value is deliberately
        // ignored here — the queue already counts drops, and there is nothing useful a
        // redirect could do about a full queue except carry on redirecting.
        clickEventQueue.submit(event);
    }

    // ---------------------------------------------------------------- helpers

    /**
     * True when an alias could one day be produced by the generator.
     *
     * <p>Generated codes are always exactly {@code generatedCodeLength} characters drawn
     * only from base62. An alias avoids the reserved range by differing in either respect:
     * a different length, or containing a hyphen or underscore (neither is base62). Most
     * aliases people actually want — {@code launch}, {@code q3-report}, {@code my_docs} —
     * are already outside it.
     */
    boolean isInsideGeneratedKeyspace(String alias) {
        if (alias.length() != generatedCodeLength) {
            return false;
        }
        for (int i = 0; i < alias.length(); i++) {
            if (Base62.ALPHABET.indexOf(alias.charAt(i)) < 0) {
                return false;
            }
        }
        return true;
    }

    public String shortUrlFor(String code) {
        return baseUrl + "/" + code;
    }

    public CodeGenerator getCodeGenerator() {
        return codeGenerator;
    }

    /**
     * Stores a hash rather than the address itself. Enough to count unique visitors, not
     * enough to be a log of who went where — and it keeps raw IPs out of a table that exists
     * only to be aggregated.
     */
    private static String hashIp(String ip) {
        if (ip == null) {
            return null;
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(ip.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash, 0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }
}
