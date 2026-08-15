package com.urlshortener.cache;

/**
 * The minimum a redirect needs to know.
 *
 * <p>Note what is absent: {@code createdAt}, {@code expiresAt}, {@code active}, {@code custom}.
 * The hot path never reads them, so caching them would mean serializing, storing and parsing
 * fields on every single redirect for nobody's benefit — and would multiply the memory each
 * cached link costs, which decides how many links fit before Redis starts evicting.
 *
 * <p>The expiry checks still happen; they just happen at <em>write</em> time instead. A link
 * is only cached if it is currently followable, and its cache TTL is clamped so the entry
 * cannot outlive the link's own expiry. Redis then enforces expiry by deleting the key,
 * which costs the redirect nothing.
 *
 * <p>That is the general move: when something must be true on every read, try to arrange for
 * it to have been made true once on write.
 */
public record CachedLink(long linkId, String longUrl) {

    /**
     * Serialized as {@code <id>\n<url>} rather than JSON.
     *
     * <p>JSON would need a parser on every cache hit — the single hottest code path in the
     * system — to recover two fields whose shape never varies. A newline is safe as the
     * delimiter because a raw newline cannot appear in a URL: RFC 3986 has no way to express
     * one unencoded, and our own validation rejects it anyway.
     *
     * <p>This is a deliberate trade of generality for speed, and it is only worth making
     * because this specific path runs on every click. Anywhere else it would be premature.
     */
    public String serialize() {
        return linkId + "\n" + longUrl;
    }

    public static CachedLink deserialize(String raw) {
        int split = raw.indexOf('\n');
        if (split < 0) {
            throw new IllegalArgumentException("malformed cache entry: " + raw);
        }
        return new CachedLink(
                Long.parseLong(raw.substring(0, split)),
                raw.substring(split + 1));
    }
}
