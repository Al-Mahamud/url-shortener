package com.urlshortener.web;

import com.urlshortener.cache.CachedLink;
import com.urlshortener.service.LinkService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/**
 * THE HOT PATH.
 *
 * <p>Everything this project is about happens in one method. Every line added here is paid
 * for by every user on every click, so the rule for the rest of the build is simple: work
 * only gets to live in this method if it is impossible to do anywhere else.
 *
 * <p>Phase 1 breaks that rule twice, on purpose.
 */
@RestController
public class RedirectController {

    private final LinkService linkService;

    public RedirectController(LinkService linkService) {
        this.linkService = linkService;
    }

    /**
     * The path pattern is constrained rather than left as a bare {@code /{code}} so this
     * handler does not swallow {@code /favicon.ico}, {@code /robots.txt}, and every other
     * stray single-segment request into the 404 path — and, more importantly, so it can
     * never shadow {@code /api/**} or {@code /actuator/**}.
     */
    @GetMapping("/{code:[A-Za-z0-9_-]{3,16}}")
    public ResponseEntity<Void> redirect(@PathVariable String code, HttpServletRequest request) {

        // FIXED in Phase 3: served from Redis. Oracle is consulted only when the cache does
        // not know the answer — roughly once per link per TTL, instead of once per click.
        CachedLink link = linkService.resolveForRedirect(code);

        // VIOLATION (Phase 4 fixes): a database write, on every click, that the user waits
        // for. Note that it happens *before* the response is built — the user is blocked on
        // an INSERT into a table whose only purpose is a dashboard they will never see.
        //
        // With the read now costing well under a millisecond, this write is the entire
        // remaining cost of a redirect, which is what makes Phase 4 measurable.
        linkService.recordClick(
                link,
                code,
                clientIp(request),
                request.getHeader(HttpHeaders.USER_AGENT),
                request.getHeader(HttpHeaders.REFERER));

        // 302 rather than 301. A 301 is cached by the browser essentially forever, which
        // would be great for latency and terrible for everything else: you could never
        // expire a link, retarget it, or count a second click from the same person. Choosing
        // the "slower" status code on purpose is the sort of trade-off the constraint list
        // exists to make visible.
        return ResponseEntity.status(HttpStatus.FOUND)
                .header(HttpHeaders.LOCATION, link.longUrl())
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .build();
    }

    /**
     * Honours {@code X-Forwarded-For} because in any real deployment there is a proxy in
     * front and {@code getRemoteAddr()} would return the same load-balancer IP for everyone,
     * making unique-visitor counts meaningless.
     */
    private static String clientIp(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            int comma = forwarded.indexOf(',');
            return (comma > 0 ? forwarded.substring(0, comma) : forwarded).trim();
        }
        return request.getRemoteAddr();
    }
}
