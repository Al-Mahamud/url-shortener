package com.urlshortener.analytics;

import com.urlshortener.domain.ClickEvent;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.core.RedisOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.SessionCallback;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Drains the in-memory queue into a Redis Stream, on its own thread.
 *
 * <h2>Why the queue exists at all, when Redis is already fast</h2>
 *
 * The obvious simplification is to skip the queue and have the redirect call {@code XADD}
 * directly. Redis is in-memory; the call takes well under a millisecond. Why bother?
 *
 * <p>Because "well under a millisecond" is still a synchronous network round trip on the hot
 * path, and it re-creates in miniature exactly the coupling Phase 4 exists to remove:
 *
 * <ul>
 *   <li>A Redis hiccup — a slow {@code BGSAVE}, a network blip, a failover — becomes redirect
 *       latency, immediately and for every user.</li>
 *   <li>Per-event round trips do not amortise. 600 redirects/second means 600 round trips,
 *       where one flush every 50ms means 20 — each carrying a pipelined batch.</li>
 *   <li>The request thread would be holding a connection from the pool while it waits.</li>
 * </ul>
 *
 * <p>The general principle: work on the hot path should be bounded by CPU, not by any other
 * machine's willingness to answer. The queue is what converts a synchronous dependency into
 * an asynchronous one, and the drop counter is the price of admission.
 */
@Component
public class ClickStreamPublisher {

    private static final Logger log = LoggerFactory.getLogger(ClickStreamPublisher.class);

    private final ClickEventQueue queue;
    private final StringRedisTemplate redis;
    private final String streamKey;
    private final int batchSize;
    private final Duration flushInterval;
    private final long maxStreamLength;

    private final Counter published;
    private final Counter flushes;
    private final Counter publishErrors;

    private final AtomicBoolean running = new AtomicBoolean(true);
    private Thread flusherThread;
    private long flushCount;

    public ClickStreamPublisher(ClickEventQueue queue,
                                StringRedisTemplate redis,
                                MeterRegistry registry,
                                @Value("${app.analytics.stream-key:clicks}") String streamKey,
                                @Value("${app.analytics.flush-batch-size:500}") int batchSize,
                                @Value("${app.analytics.flush-interval-ms:50}") long flushIntervalMs,
                                @Value("${app.analytics.max-stream-length:1000000}") long maxStreamLength) {
        this.queue = queue;
        this.redis = redis;
        this.streamKey = streamKey;
        this.batchSize = batchSize;
        this.flushInterval = Duration.ofMillis(flushIntervalMs);
        this.maxStreamLength = maxStreamLength;

        this.published = Counter.builder("shortener.clicks.published")
                .description("click events written to the Redis stream").register(registry);
        this.flushes = Counter.builder("shortener.clicks.flushes")
                .description("flush cycles that wrote at least one event").register(registry);
        this.publishErrors = Counter.builder("shortener.clicks.publish_errors")
                .register(registry);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        flusherThread = new Thread(this::flushLoop, "click-flusher");
        // Daemon so it can never keep the JVM alive on its own; @PreDestroy handles the
        // orderly drain, and this is the backstop if that path is ever skipped.
        flusherThread.setDaemon(true);
        flusherThread.start();
        log.info("click stream publisher started (stream={}, batch={}, interval={}ms)",
                streamKey, batchSize, flushInterval.toMillis());
    }

    private void flushLoop() {
        while (running.get()) {
            try {
                int written = flushOnce();
                if (written == 0) {
                    // Nothing to do — sleep rather than spin. With events arriving this wakes
                    // up to find work waiting, which is what makes the batching effective.
                    Thread.sleep(flushInterval.toMillis());
                }
                // When a full batch came out, loop immediately without sleeping: the queue is
                // backing up and the right response is to drain faster, not to nap on schedule.
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (RuntimeException e) {
                publishErrors.increment();
                // Never let the loop die. A publisher thread that exits on the first Redis
                // blip would silently stop all analytics until the next deploy, and nothing
                // in the request path would notice.
                log.error("flush cycle failed; continuing", e);
                sleepQuietly(flushInterval.toMillis());
            }
        }
        log.info("click flusher loop exiting");
    }

    /** @return how many events were written */
    private int flushOnce() {
        List<ClickEvent> batch = queue.drain(batchSize);
        if (batch.isEmpty()) {
            return 0;
        }

        // One pipelined round trip for the whole batch instead of one per event. At 600
        // events/second this is the difference between 600 round trips and roughly 20.
        redis.executePipelined(new SessionCallback<Object>() {
            @Override
            @SuppressWarnings({"unchecked", "rawtypes"})
            public Object execute(RedisOperations operations) {
                for (ClickEvent event : batch) {
                    operations.opsForStream().add(
                            StreamRecords.newRecord().in(streamKey).ofMap(toMap(event)));
                }
                return null;
            }
        });

        published.increment(batch.size());
        flushes.increment();

        // Trim occasionally rather than on every add. The stream is a buffer, not storage —
        // Oracle is the record of truth — so an unbounded stream is just a memory leak with
        // extra steps. Approximate trimming lets Redis cut on whole-node boundaries, which is
        // far cheaper than exact and is fine for a cap that is itself arbitrary.
        if (++flushCount % 100 == 0) {
            try {
                redis.opsForStream().trim(streamKey, maxStreamLength, true);
            } catch (RuntimeException e) {
                log.debug("stream trim failed", e);
            }
        }
        return batch.size();
    }

    private static Map<String, String> toMap(ClickEvent e) {
        Map<String, String> map = new HashMap<>(8);
        map.put("linkId", String.valueOf(e.getLinkId()));
        map.put("code", e.getCode());
        map.put("ts", e.getOccurredAt().toString());
        putIfPresent(map, "ip", e.getIpHash());
        putIfPresent(map, "ua", e.getUserAgent());
        putIfPresent(map, "ref", e.getReferer());
        return map;
    }

    private static void putIfPresent(Map<String, String> map, String key, String value) {
        if (value != null) {
            map.put(key, value);
        }
    }

    /**
     * Drains whatever is still queued before the process exits.
     *
     * <p>Without this, a rolling deploy silently discards every event sitting in memory on
     * each instance — a loss that shows up as a mysterious dip in the charts at exactly the
     * times someone deployed, and which is very hard to diagnose after the fact.
     *
     * <p>Bounded by a deadline: shutdown must not hang because the queue is being refilled or
     * Redis is unreachable. A slow shutdown gets killed by the orchestrator anyway, and then
     * you lose the events regardless <em>and</em> take longer doing it.
     */
    @PreDestroy
    public void shutdown() {
        log.info("draining click queue before shutdown ({} events pending)", queue.depth());
        running.set(false);
        if (flusherThread != null) {
            flusherThread.interrupt();
        }

        long deadline = System.currentTimeMillis() + 5_000;
        int drained = 0;
        while (!queue.isEmpty() && System.currentTimeMillis() < deadline) {
            try {
                drained += flushOnce();
            } catch (RuntimeException e) {
                log.warn("failed to drain click queue during shutdown", e);
                break;
            }
        }
        log.info("shutdown drain complete: {} events flushed, {} lost", drained, queue.depth());
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
