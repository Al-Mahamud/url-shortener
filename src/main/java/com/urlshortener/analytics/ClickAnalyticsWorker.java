package com.urlshortener.analytics;

import com.urlshortener.domain.ClickEvent;
import com.urlshortener.mapper.ClickEventMapper;
import com.urlshortener.mapper.LinkDailyStatMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.apache.ibatis.session.ExecutorType;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.PendingMessage;
import org.springframework.data.redis.connection.stream.PendingMessages;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Consumes the click stream and writes it to Oracle.
 *
 * <p>Runs on its own thread, entirely outside the request path. Nothing here can slow down a
 * redirect: if this worker stops completely, redirects continue at full speed and events
 * accumulate in the stream until it comes back.
 *
 * <h2>Consumer groups, and why not a plain read</h2>
 *
 * A plain {@code XREAD} would give every consumer every message and remember nothing across
 * restarts. A consumer group ({@code XREADGROUP}) gives three things this needs:
 *
 * <ul>
 *   <li><b>Work splitting</b> — run N workers and each entry goes to exactly one of them.</li>
 *   <li><b>Server-side progress</b> — Redis tracks what the group has consumed, so a restart
 *       resumes rather than replaying from the beginning or skipping to the end.</li>
 *   <li><b>A pending list</b> — delivered-but-unacknowledged entries are remembered, so work
 *       in flight when a consumer dies can be recovered instead of vanishing. See
 *       {@link #reclaimStalledEntries()}.</li>
 * </ul>
 *
 * <p>The cost is at-least-once delivery: an entry can be processed twice. That is handled by
 * the unique {@code stream_id} column rather than wished away — see {@link #persist}.
 */
@Component
@ConditionalOnProperty(name = "app.analytics.worker.enabled", havingValue = "true",
        matchIfMissing = true)
public class ClickAnalyticsWorker {

    private static final Logger log = LoggerFactory.getLogger(ClickAnalyticsWorker.class);

    private final StringRedisTemplate redis;
    private final SqlSessionFactory sqlSessionFactory;
    private final String streamKey;
    private final String groupName;
    private final String consumerName;
    private final int readBatchSize;
    private final Duration blockTimeout;
    private final Duration reclaimIdleAfter;

    private final Counter consumed;
    private final Counter persisted;
    private final Counter duplicates;
    private final Counter reclaimed;
    private final Counter errors;

    private final AtomicBoolean running = new AtomicBoolean(true);
    private Thread workerThread;
    private long cycles;

    public ClickAnalyticsWorker(@Qualifier("blockingRedisTemplate") StringRedisTemplate redis,
                                SqlSessionFactory sqlSessionFactory,
                                MeterRegistry registry,
                                @Value("${app.analytics.stream-key:clicks}") String streamKey,
                                @Value("${app.analytics.group:analytics}") String groupName,
                                @Value("${app.analytics.read-batch-size:500}") int readBatchSize,
                                @Value("${app.analytics.block-timeout-ms:2000}") long blockMs,
                                @Value("${app.analytics.reclaim-idle-ms:30000}") long reclaimIdleMs) {
        this.redis = redis;
        this.sqlSessionFactory = sqlSessionFactory;
        this.streamKey = streamKey;
        this.groupName = groupName;
        this.readBatchSize = readBatchSize;
        this.blockTimeout = Duration.ofMillis(blockMs);
        this.reclaimIdleAfter = Duration.ofMillis(reclaimIdleMs);
        // Must be unique per worker instance, and must be stable for that instance so its own
        // pending entries can be found again after a restart.
        this.consumerName = "worker-" + java.util.UUID.randomUUID().toString().substring(0, 8);

        this.consumed = Counter.builder("shortener.analytics.consumed")
                .description("stream entries read by this worker").register(registry);
        this.persisted = Counter.builder("shortener.analytics.persisted")
                .description("click events written to Oracle").register(registry);
        this.duplicates = Counter.builder("shortener.analytics.duplicates")
                .description("redelivered entries recognised and skipped").register(registry);
        this.reclaimed = Counter.builder("shortener.analytics.reclaimed")
                .description("entries claimed from a stalled consumer").register(registry);
        this.errors = Counter.builder("shortener.analytics.errors").register(registry);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        ensureGroupExists();
        workerThread = new Thread(this::consumeLoop, "click-analytics-worker");
        workerThread.setDaemon(true);
        workerThread.start();
        log.info("click analytics worker started (stream={}, group={}, consumer={})",
                streamKey, groupName, consumerName);
    }

    /**
     * Creates the consumer group if it is not already there.
     *
     * <p>{@code MKSTREAM} so the group can be created before any event has ever been
     * published — otherwise a fresh deployment fails to start until the first click arrives.
     * A "BUSYGROUP" error just means another instance won the race, which is fine.
     */
    private void ensureGroupExists() {
        try {
            redis.opsForStream().createGroup(streamKey, ReadOffset.from("0"), groupName);
            log.info("created consumer group '{}' on stream '{}'", groupName, streamKey);
        } catch (RuntimeException e) {
            if (e.getMessage() != null && e.getMessage().contains("BUSYGROUP")) {
                log.debug("consumer group '{}' already exists", groupName);
            } else {
                log.warn("could not create consumer group (will retry on first read): {}",
                        e.getMessage());
            }
        }
    }

    private void consumeLoop() {
        while (running.get()) {
            try {
                int handled = consumeOnce();

                // Periodically look for work abandoned by a dead consumer. Not every cycle:
                // XPENDING is not free, and stalled entries are by definition not urgent.
                if (++cycles % 20 == 0) {
                    reclaimStalledEntries();
                }
                if (handled == 0) {
                    // The BLOCK on XREADGROUP already parked us for up to blockTimeout, so
                    // there is nothing to sleep for here.
                    continue;
                }
            } catch (RuntimeException e) {
                errors.increment();
                log.error("analytics consume cycle failed; continuing", e);
                sleepQuietly(1000);
            }
        }
        log.info("click analytics worker loop exiting");
    }

    private int consumeOnce() {
        List<MapRecord<String, Object, Object>> records;
        try {
            records = redis.opsForStream().read(
                    Consumer.from(groupName, consumerName),
                    StreamReadOptions.empty().count(readBatchSize).block(blockTimeout),
                    // ">" means "entries never delivered to any consumer in this group".
                    StreamOffset.create(streamKey, ReadOffset.lastConsumed()));
        } catch (RuntimeException e) {
            // NOGROUP means the stream or the group has vanished underneath us. Without this
            // branch the worker logs the same error forever and silently stops consuming:
            // redirects stay fast, the stream grows without bound, and nothing on the request
            // path looks wrong. Discovered exactly that way — a stray FLUSHALL wedged the
            // worker permanently while every dashboard stayed green.
            //
            // It is not only an operator mistake: a failover to an empty replica, an eviction,
            // or a restart without persistence all produce the same state. A consumer must be
            // able to rebuild the thing it consumes from.
            if (isMissingGroup(e)) {
                log.warn("consumer group '{}' disappeared — recreating", groupName);
                ensureGroupExists();
                return 0;
            }
            throw e;
        }

        if (records == null || records.isEmpty()) {
            return 0;
        }
        consumed.increment(records.size());
        return processRecords(records);
    }

    private int processRecords(List<MapRecord<String, Object, Object>> records) {
        List<ClickEvent> events = new ArrayList<>(records.size());
        List<RecordId> ids = new ArrayList<>(records.size());

        for (MapRecord<String, Object, Object> record : records) {
            try {
                events.add(toEvent(record));
                ids.add(record.getId());
            } catch (RuntimeException e) {
                // A malformed entry must not block the group forever. Acknowledge it so it
                // leaves the pending list, and count it — a poison message that is retried
                // indefinitely is how a queue stops moving entirely.
                errors.increment();
                log.warn("discarding malformed stream entry {}: {}", record.getId(), e.getMessage());
                redis.opsForStream().acknowledge(streamKey, groupName, record.getId());
            }
        }
        if (events.isEmpty()) {
            return 0;
        }

        int written = persist(events);

        // ACK only after the database has the data. Acknowledging first would mean a crash
        // between ack and commit loses those events permanently — the pending list is the
        // safety net, and acking early throws it away.
        redis.opsForStream().acknowledge(streamKey, groupName, ids.toArray(new RecordId[0]));
        return written;
    }

    /**
     * Writes a batch to Oracle: raw events, then rollup increments.
     *
     * <h2>Batching</h2>
     *
     * Uses {@link ExecutorType#BATCH}, which sends the whole list as a single JDBC batch
     * instead of one round trip per row. This is where the throughput comes from — and it is
     * only possible because nothing here is waiting on a user.
     *
     * <h2>Idempotency</h2>
     *
     * At-least-once delivery means this method can be handed work it has already done. The
     * unique index on {@code stream_id} makes that detectable. On a duplicate the batch is
     * retried row by row so that one repeated entry cannot discard the genuinely new ones
     * alongside it — a slow path that only runs after a crash, which is exactly when
     * correctness matters more than speed.
     */
    private int persist(List<ClickEvent> events) {
        try (SqlSession session = sqlSessionFactory.openSession(ExecutorType.BATCH)) {
            ClickEventMapper mapper = session.getMapper(ClickEventMapper.class);
            for (ClickEvent event : events) {
                mapper.insert(event);
            }
            session.commit();
            persisted.increment(events.size());
            applyRollups(events);
            return events.size();
        } catch (DataIntegrityViolationException e) {
            // Catching the parent rather than DuplicateKeyException specifically. Oracle
            // reports a batch-level ORA-00001 in ways that do not always translate to the
            // narrower Spring exception, and treating a missed duplicate as a fatal error
            // would stall the consumer group on an entry it can never get past.
            log.info("constraint violation in batch — falling back to row-by-row insert");
            return persistIndividually(events);
        }
    }

    private int persistIndividually(List<ClickEvent> events) {
        List<ClickEvent> written = new ArrayList<>(events.size());
        try (SqlSession session = sqlSessionFactory.openSession(ExecutorType.SIMPLE)) {
            ClickEventMapper mapper = session.getMapper(ClickEventMapper.class);
            for (ClickEvent event : events) {
                try {
                    mapper.insert(event);
                    session.commit();
                    written.add(event);
                } catch (DataIntegrityViolationException dup) {
                    // Already processed on an earlier delivery. Not an error — this is the
                    // deduplication working exactly as intended.
                    duplicates.increment();
                    session.rollback();
                }
            }
        }
        persisted.increment(written.size());
        applyRollups(written);
        return written.size();
    }

    /**
     * Increments the daily rollup, once per (link, day) rather than once per click.
     *
     * <p>Aggregating in memory first turns a 500-event batch into a handful of MERGEs. It also
     * keeps the rollup consistent with the raw events: only rows that actually landed are
     * counted, so a redelivered duplicate cannot inflate the total.
     */
    private void applyRollups(List<ClickEvent> events) {
        if (events.isEmpty()) {
            return;
        }
        Map<RollupKey, Long> counts = new LinkedHashMap<>();
        for (ClickEvent event : events) {
            RollupKey key = new RollupKey(event.getLinkId(), event.getOccurredAt().toLocalDate().toString());
            counts.merge(key, 1L, Long::sum);
        }

        try (SqlSession session = sqlSessionFactory.openSession(ExecutorType.SIMPLE)) {
            LinkDailyStatMapper mapper = session.getMapper(LinkDailyStatMapper.class);
            for (Map.Entry<RollupKey, Long> entry : counts.entrySet()) {
                mapper.incrementClicks(entry.getKey().linkId(), entry.getKey().day(), entry.getValue());
            }
            session.commit();
        } catch (RuntimeException e) {
            errors.increment();
            // The raw events are already safely stored, so the rollup can be rebuilt from
            // them. Losing a rollup increment is a recoverable inconsistency; losing the
            // events would not be. Derived data should always be the part you are willing
            // to lose.
            log.error("failed to apply rollups; raw events are stored and can be re-aggregated", e);
        }
    }

    /**
     * Takes over entries delivered to a consumer that never acknowledged them.
     *
     * <p>Without this, a worker that dies mid-batch leaves its in-flight entries stranded in
     * the pending list forever: delivered, so never redelivered by {@code >}, and
     * unacknowledged, so never dropped. They would simply never be written, and nothing
     * would report an error.
     */
    private void reclaimStalledEntries() {
        try {
            PendingMessages pending = redis.opsForStream()
                    .pending(streamKey, groupName, Range.unbounded(), 100L);
            if (pending == null || pending.isEmpty()) {
                return;
            }

            List<RecordId> stalled = new ArrayList<>();
            for (PendingMessage message : pending) {
                if (message.getElapsedTimeSinceLastDelivery().compareTo(reclaimIdleAfter) > 0) {
                    stalled.add(message.getId());
                }
            }
            if (stalled.isEmpty()) {
                return;
            }

            log.info("reclaiming {} stalled stream entries", stalled.size());
            List<MapRecord<String, Object, Object>> claimed = redis.opsForStream().claim(
                    streamKey, groupName, consumerName,
                    org.springframework.data.redis.connection.RedisStreamCommands.XClaimOptions
                            .minIdle(reclaimIdleAfter)
                            .ids(stalled.toArray(new RecordId[0])));

            if (claimed != null && !claimed.isEmpty()) {
                reclaimed.increment(claimed.size());
                processRecords(claimed);
            }
        } catch (RuntimeException e) {
            errors.increment();
            log.warn("failed to reclaim stalled entries: {}", e.getMessage());
        }
    }

    /** Walks the cause chain, because the driver wraps the server's reply. */
    private static boolean isMissingGroup(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t.getMessage() != null && t.getMessage().contains("NOGROUP")) {
                return true;
            }
        }
        return false;
    }

    private static ClickEvent toEvent(MapRecord<String, Object, Object> record) {
        Map<String, String> map = new HashMap<>();
        record.getValue().forEach((k, v) -> map.put(String.valueOf(k), String.valueOf(v)));

        ClickEvent event = new ClickEvent();
        event.setLinkId(Long.parseLong(map.get("linkId")));
        event.setCode(map.get("code"));
        event.setOccurredAt(OffsetDateTime.parse(map.get("ts")));
        event.setIpHash(map.get("ip"));
        event.setUserAgent(map.get("ua"));
        event.setReferer(map.get("ref"));
        event.setStreamId(record.getId().getValue());
        return event;
    }

    @PreDestroy
    public void shutdown() {
        running.set(false);
        if (workerThread != null) {
            workerThread.interrupt();
        }
    }

    public String consumerName() {
        return consumerName;
    }

    private record RollupKey(long linkId, String day) {
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
