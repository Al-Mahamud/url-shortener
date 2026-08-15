package com.urlshortener.web;

import com.urlshortener.cache.CodeFilterService;
import com.urlshortener.cache.LinkCache;
import com.urlshortener.service.LinkService;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.search.Search;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The numbers each phase claims to improve, in one place.
 *
 * <p>Actuator already exposes all of this, one metric per HTTP request. This endpoint exists
 * because the interesting quantities are <em>ratios between</em> counters — a hit count means
 * nothing without the miss count beside it — and because a claim you have to assemble by hand
 * is a claim nobody checks.
 */
@RestController
@RequestMapping("/api/v1/system")
public class SystemStatsController {

    private final MeterRegistry registry;
    private final LinkService linkService;
    private final CodeFilterService codeFilter;
    private final LinkCache linkCache;

    public SystemStatsController(MeterRegistry registry,
                                 LinkService linkService,
                                 CodeFilterService codeFilter,
                                 LinkCache linkCache) {
        this.registry = registry;
        this.linkService = linkService;
        this.codeFilter = codeFilter;
        this.linkCache = linkCache;
    }

    @GetMapping("/stats")
    public Map<String, Object> stats() {
        double hits = counter("shortener.cache.hits");
        double misses = counter("shortener.cache.misses");
        double negativeHits = counter("shortener.cache.negative_hits");
        double dbReads = counter("shortener.db.reads");

        // Negative hits count as hits: they were served without touching the database, which
        // is the only thing "hit" is supposed to mean. Excluding them would understate the
        // cache exactly where it is doing its most valuable work — absorbing an attack.
        double served = hits + negativeHits + misses;
        double hitRatio = served == 0 ? 0 : (hits + negativeHits) / served;

        Map<String, Object> cache = new LinkedHashMap<>();
        cache.put("hits", hits);
        cache.put("negativeHits", negativeHits);
        cache.put("misses", misses);
        cache.put("hitRatio", round(hitRatio));
        cache.put("stampedeWaits", counter("shortener.cache.stampede_waits"));
        cache.put("stampedeFallbacks", counter("shortener.cache.stampede_fallbacks"));
        cache.put("redisErrors", counter("shortener.cache.errors"));
        cache.put("circuitOpen", linkCache.isCircuitOpen());
        cache.put("circuitSkips", counter("shortener.cache.circuit_skips"));

        Map<String, Object> database = new LinkedHashMap<>();
        database.put("readsOnRedirectPath", dbReads);
        database.put("syncClickWrites", counter("shortener.clicks.sync_writes"));

        Map<String, Object> codes = new LinkedHashMap<>();
        codes.put("generator", linkService.getCodeGenerator().name());
        codes.put("mayCollide", linkService.getCodeGenerator().mayCollide());
        codes.put("retries", counter("shortener.code.retries"));
        codes.put("linksCreated", counter("shortener.links.created"));

        Map<String, Object> filter = new LinkedHashMap<>();
        filter.put("enabled", codeFilter.isEnabled());
        filter.put("codesLoaded", codeFilter.size());
        filter.put("fillRatio", round(codeFilter.fillRatio()));
        filter.put("rejections", counter("shortener.filter.rejections"));
        filter.put("falsePositives", counter("shortener.filter.false_positives"));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("bloomFilter", filter);
        out.put("cache", cache);
        out.put("database", database);
        out.put("codeGeneration", codes);
        return out;
    }

    private double counter(String name) {
        Search search = registry.find(name);
        io.micrometer.core.instrument.Counter c = search.counter();
        return c == null ? 0 : c.count();
    }

    private static double round(double v) {
        return Math.round(v * 10_000) / 10_000.0;
    }
}
