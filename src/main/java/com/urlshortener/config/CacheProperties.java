package com.urlshortener.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

@ConfigurationProperties(prefix = "app.cache")
public class CacheProperties {

    /**
     * How long a resolved link stays cached.
     *
     * <p>The trade-off is staleness against database load. An hour is long enough that a hot
     * link is served from memory essentially always, and short enough that a link edited
     * directly in the database (bypassing the API, so bypassing our invalidation) heals on
     * its own. TTL is the safety net for every invalidation you forgot to write.
     */
    private Duration ttl = Duration.ofHours(1);

    /**
     * How long a "this code does not exist" answer stays cached.
     *
     * <p>Much shorter than {@link #ttl}, and for a specific reason: a code that does not
     * exist now may exist in a moment — someone is about to create that custom alias. A long
     * negative TTL would turn a fresh link into a 404 for its first minute of life. Sixty
     * seconds is enough to absorb a flood, short enough that nobody notices.
     */
    private Duration negativeTtl = Duration.ofSeconds(60);

    /**
     * Lifetime of the stampede lock.
     *
     * <p>This is a deadlock fuse, not a coordination timeout. If the thread holding the lock
     * dies mid-query, this is how long every other request waits before one of them takes
     * over. It must be comfortably longer than a database read and comfortably shorter than
     * anyone's patience.
     */
    private Duration lockTtl = Duration.ofMillis(200);

    /**
     * How long a request that lost the lock race will wait for the winner before giving up
     * and querying the database itself.
     *
     * <p>Losing the race must never mean failing. Waiting forever for another request to
     * populate the cache converts one slow query into a queue of stuck threads — the exact
     * pile-up the lock was meant to prevent.
     */
    private Duration stampedeMaxWait = Duration.ofMillis(300);

    /** Polling interval while waiting for the lock winner to publish its result. */
    private Duration stampedePollInterval = Duration.ofMillis(20);

    public Duration getTtl() {
        return ttl;
    }

    public void setTtl(Duration ttl) {
        this.ttl = ttl;
    }

    public Duration getNegativeTtl() {
        return negativeTtl;
    }

    public void setNegativeTtl(Duration negativeTtl) {
        this.negativeTtl = negativeTtl;
    }

    public Duration getLockTtl() {
        return lockTtl;
    }

    public void setLockTtl(Duration lockTtl) {
        this.lockTtl = lockTtl;
    }

    public Duration getStampedeMaxWait() {
        return stampedeMaxWait;
    }

    public void setStampedeMaxWait(Duration stampedeMaxWait) {
        this.stampedeMaxWait = stampedeMaxWait;
    }

    public Duration getStampedePollInterval() {
        return stampedePollInterval;
    }

    public void setStampedePollInterval(Duration stampedePollInterval) {
        this.stampedePollInterval = stampedePollInterval;
    }
}
