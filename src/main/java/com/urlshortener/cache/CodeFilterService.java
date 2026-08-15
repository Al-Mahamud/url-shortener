package com.urlshortener.cache;

import com.urlshortener.mapper.LinkMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Owns the {@link CodeExistenceFilter} and keeps it in step with the database.
 *
 * <p>Sits in front of both the cache and the database on the redirect path. A code the filter
 * has never seen is rejected in nanoseconds, from memory, with no network call of any kind —
 * which is the only thing that actually stops a flood of distinct random codes.
 */
@Component
public class CodeFilterService {

    private static final Logger log = LoggerFactory.getLogger(CodeFilterService.class);

    private final LinkMapper linkMapper;
    private final CodeExistenceFilter filter;
    private final boolean enabled;

    private final Counter rejections;
    private final Counter falsePositives;

    public CodeFilterService(LinkMapper linkMapper,
                             MeterRegistry registry,
                             @Value("${app.filter.enabled:true}") boolean enabled,
                             @Value("${app.filter.expected-codes:1000000}") long expectedCodes,
                             @Value("${app.filter.false-positive-rate:0.01}") double fpp) {
        this.linkMapper = linkMapper;
        this.enabled = enabled;
        this.filter = new CodeExistenceFilter(expectedCodes, fpp);

        this.rejections = Counter.builder("shortener.filter.rejections")
                .description("requests rejected as definitely-nonexistent without any network call")
                .register(registry);
        this.falsePositives = Counter.builder("shortener.filter.false_positives")
                .description("filter said 'maybe' but the database disagreed")
                .register(registry);
    }

    /**
     * Loads every existing code at startup.
     *
     * <p>Runs on {@code ApplicationReadyEvent} rather than {@code @PostConstruct} so Flyway
     * has finished and the schema is guaranteed to exist.
     *
     * <p>Reads all codes in one query, which is fine into the low millions and not beyond.
     * At real scale you would page through by id, or keep the filter in Redis so it survives
     * restarts and is shared between instances. Loading it eagerly matters either way: a
     * filter that starts empty would answer "definitely absent" for every existing link —
     * the false negative that must never happen — so it has to be complete before the first
     * request is served.
     */
    @EventListener(ApplicationReadyEvent.class)
    public void warmUp() {
        if (!enabled) {
            log.info("code existence filter is disabled");
            return;
        }
        long start = System.currentTimeMillis();
        List<String> codes = linkMapper.findAllActiveCodes();
        for (String code : codes) {
            filter.add(code);
        }
        log.info("code existence filter loaded {} codes in {}ms ({} bits, {} hashes, {}% full)",
                codes.size(), System.currentTimeMillis() - start,
                filter.bitCount(), filter.hashCount(),
                Math.round(filter.approximateFillRatio() * 100));
    }

    /** Called after a successful insert so the new code is immediately visible. */
    public void register(String code) {
        if (enabled) {
            filter.add(code);
        }
    }

    /**
     * @return true when the code is <b>definitely</b> unknown and can be rejected outright
     */
    public boolean definitelyAbsent(String code) {
        if (!enabled) {
            return false;
        }
        if (filter.mightContain(code)) {
            return false;
        }
        rejections.increment();
        return true;
    }

    /**
     * Records that the filter said "maybe" for a code the database does not have.
     *
     * <p>Expected and harmless — it is the price of the space saving — but worth counting.
     * A false-positive rate drifting above the configured target is the signal that the
     * filter has outgrown its sizing and needs rebuilding.
     */
    public void recordFalsePositive() {
        falsePositives.increment();
    }

    public double fillRatio() {
        return filter.approximateFillRatio();
    }

    public long size() {
        return filter.insertions();
    }

    public boolean isEnabled() {
        return enabled;
    }
}
