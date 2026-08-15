package com.urlshortener.analytics;

import com.urlshortener.domain.ClickEvent;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The hand-off point between the redirect and everything analytics.
 *
 * <p>This class is one field and two methods, and the entire design is in the choice of
 * {@link BlockingQueue#offer} over {@link BlockingQueue#put}.
 *
 * <h2>offer(), never put()</h2>
 *
 * {@code put()} blocks when the queue is full. On a request thread that means: analytics
 * consumers fall behind → queue fills → every redirect blocks waiting for space → the site
 * goes down because a dashboard was slow. The dependency runs exactly the wrong way.
 *
 * <p>{@code offer()} returns {@code false} instead, and we drop the event. That is a real
 * loss and it is the right trade:
 *
 * <ul>
 *   <li>A dropped click means a slightly low number on a chart.</li>
 *   <li>A blocked redirect means a user staring at a spinner.</li>
 * </ul>
 *
 * Analytics are lossy by design; redirects are not. Deciding <em>in advance</em> which of two
 * coupled subsystems is allowed to fail is most of what "resilient" means in practice — and
 * a bounded queue is how that decision gets written down in code rather than left to
 * whichever component happens to exhaust its memory first.
 *
 * <p>The drop counter is not decoration. Silent loss is how you end up trusting a number that
 * has been wrong for months; the counter is what turns a drop from data corruption into a
 * visible, alertable capacity signal.
 */
@Component
public class ClickEventQueue {

    private static final Logger log = LoggerFactory.getLogger(ClickEventQueue.class);

    private final BlockingQueue<ClickEvent> queue;
    private final Counter accepted;
    private final Counter dropped;
    private final AtomicLong lastDropLogged = new AtomicLong();

    public ClickEventQueue(MeterRegistry registry,
                           @Value("${app.analytics.queue-capacity:100000}") int capacity) {
        // ArrayBlockingQueue, not LinkedBlockingQueue: the capacity is allocated up front, so
        // the memory cost is known at startup rather than discovered during an incident.
        this.queue = new ArrayBlockingQueue<>(capacity);

        this.accepted = Counter.builder("shortener.clicks.queued")
                .description("click events accepted onto the in-memory queue").register(registry);
        this.dropped = Counter.builder("shortener.clicks.dropped")
                .description("click events discarded because the queue was full").register(registry);

        Gauge.builder("shortener.clicks.queue_depth", queue, java.util.Collection::size)
                .description("events waiting to be flushed to Redis").register(registry);

        log.info("click event queue initialised with capacity {}", capacity);
    }

    /**
     * Called from the redirect thread. Must never block, never throw, never do I/O.
     *
     * @return true if the event was accepted
     */
    public boolean submit(ClickEvent event) {
        if (queue.offer(event)) {
            accepted.increment();
            return true;
        }
        dropped.increment();
        logDropOccasionally();
        return false;
    }

    /**
     * Moves up to {@code max} events out of the queue in one go.
     *
     * <p>{@code drainTo} is a single operation over the queue's lock rather than {@code max}
     * separate {@code poll()} calls, so the flusher spends as little time as possible
     * contending with the request threads that are trying to add to it.
     */
    public List<ClickEvent> drain(int max) {
        List<ClickEvent> batch = new ArrayList<>(Math.min(max, 1024));
        queue.drainTo(batch, max);
        return batch;
    }

    public int depth() {
        return queue.size();
    }

    public boolean isEmpty() {
        return queue.isEmpty();
    }

    /**
     * Rate-limited to one line per 10 seconds.
     *
     * <p>A full queue means events are arriving faster than they drain, so an unthrottled
     * log line here would fire thousands of times a second — turning a capacity problem into
     * a disk-space problem, and burying the evidence under the symptom.
     */
    private void logDropOccasionally() {
        long now = System.currentTimeMillis();
        long last = lastDropLogged.get();
        if (now - last > 10_000 && lastDropLogged.compareAndSet(last, now)) {
            log.warn("click event queue is full — dropping events (total dropped: {}). "
                    + "The consumer is not keeping up.", (long) dropped.count());
        }
    }
}
