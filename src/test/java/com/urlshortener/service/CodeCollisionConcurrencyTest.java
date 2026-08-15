package com.urlshortener.service;

import com.urlshortener.codec.Base62;
import com.urlshortener.codec.IdScrambler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Runs the same concurrent-insert workload against both code generators and compares them.
 *
 * <h2>Why the keyspace is deliberately tiny</h2>
 *
 * The honest problem with demonstrating this: at the real 62^7 keyspace, the random generator
 * will not collide during a test. 3.52 trillion slots against a few thousand rows gives a
 * collision probability of roughly one in a billion. Run it a thousand times and it stays
 * green.
 *
 * <p><b>That is precisely what makes it dangerous.</b> A design whose failure mode cannot be
 * reproduced at test scale, but grows with production table size and production concurrency,
 * is one that passes every check you have and then fails on a Friday two years in.
 *
 * <p>So these tests shrink the code length to 3 characters — 238,328 slots. Same algorithm,
 * same code path, same constraint, birthday statistics compressed into a range where they are
 * visible in ten seconds. Roughly {@code n^2 / 2M} collisions are expected, so ~134 for 8,000
 * inserts. Making a rare failure reproducible by shrinking the space it hides in is a
 * technique worth keeping.
 *
 * <p>Uses its own table and sequence rather than the real {@code link} table, so it cannot
 * disturb application data and is repeatable.
 */
@Tag("integration")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class CodeCollisionConcurrencyTest {

    /** 62^3 = 238,328 slots — small enough for collisions to actually happen. */
    private static final int SHORT_CODE_LENGTH = 3;

    private static final int THREADS = 8;
    private static final int INSERTS_PER_THREAD = 1_000;
    private static final int TOTAL = THREADS * INSERTS_PER_THREAD;

    /** Matches the Phase 1 retry budget in {@link LinkService}. */
    private static final int MAX_ATTEMPTS = 5;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        dropQuietly();
        jdbc.execute("""
                CREATE TABLE code_collision_test (
                    id   NUMBER(19)   NOT NULL,
                    code VARCHAR2(16) NOT NULL,
                    CONSTRAINT pk_cct PRIMARY KEY (id),
                    CONSTRAINT uq_cct_code UNIQUE (code)
                )""");
        // CACHE 100 so the sequence itself is not the bottleneck we accidentally measure.
        jdbc.execute("CREATE SEQUENCE cct_seq START WITH 1 INCREMENT BY 1 CACHE 100 NOCYCLE");
    }

    @AfterEach
    void tearDown() {
        dropQuietly();
    }

    private void dropQuietly() {
        try {
            jdbc.execute("DROP TABLE code_collision_test PURGE");
        } catch (Exception ignored) {
            // first run — table does not exist yet
        }
        try {
            jdbc.execute("DROP SEQUENCE cct_seq");
        } catch (Exception ignored) {
            // first run — sequence does not exist yet
        }
    }

    // ------------------------------------------------------------------ the two runs

    @Test
    @DisplayName("random generator: collides under concurrency and needs retries to survive")
    void randomGeneratorCollides() throws Exception {
        CodeGenerator generator = new RandomRetryCodeGenerator(SHORT_CODE_LENGTH);
        Result result = runWorkload(generator);

        System.out.printf("""

                ==================== random-retry generator ====================
                  inserts requested : %d
                  rows written      : %d
                  RETRIES           : %d      <-- wasted database round trips
                  hard failures     : %d      <-- users who got a 503
                  distinct codes    : %d
                ================================================================
                %n""",
                TOTAL, result.rows, result.retries.get(), result.failures.get(), result.distinctCodes);

        // The unique constraint did its job: whatever was written is distinct.
        assertEquals(result.rows, result.distinctCodes, "the database let a duplicate through");

        // The point of the test. At this keyspace collisions are not a remote possibility,
        // they are routine — and every one of them cost a round trip to discover.
        assertTrue(result.retries.get() > 0,
                "expected collisions at a 238,328-slot keyspace but saw none");
    }

    @Test
    @DisplayName("sequence generator: zero collisions, zero retries, no retry loop needed")
    void sequenceGeneratorNeverCollides() throws Exception {
        CodeGenerator generator = new SequenceCodeGenerator(
                SHORT_CODE_LENGTH, new IdScrambler(SHORT_CODE_LENGTH));
        Result result = runWorkload(generator);

        System.out.printf("""

                =================== sequence-scrambled generator ===============
                  inserts requested : %d
                  rows written      : %d
                  RETRIES           : %d
                  hard failures     : %d
                  distinct codes    : %d
                ================================================================
                %n""",
                TOTAL, result.rows, result.retries.get(), result.failures.get(), result.distinctCodes);

        // Every single insert landed, first time.
        assertEquals(TOTAL, result.rows, "some inserts did not land");
        assertEquals(TOTAL, result.distinctCodes, "duplicate codes were written");
        assertEquals(0, result.retries.get(),
                "the sequence generator must never need a retry — if this fires the bijection is broken");
        assertEquals(0, result.failures.get(), "no insert should have failed");
    }

    // ------------------------------------------------------------------ workload

    private Result runWorkload(CodeGenerator generator) throws Exception {
        AtomicInteger retries = new AtomicInteger();
        AtomicInteger failures = new AtomicInteger();

        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        // Every thread waits on this, so the inserts start simultaneously rather than
        // trickling in as threads spin up. Concurrency bugs do not show up in a queue.
        CountDownLatch startGun = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(THREADS);

        for (int t = 0; t < THREADS; t++) {
            pool.submit(() -> {
                try {
                    startGun.await();
                    for (int i = 0; i < INSERTS_PER_THREAD; i++) {
                        insertOne(generator, retries, failures);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }

        startGun.countDown();
        assertTrue(done.await(5, TimeUnit.MINUTES), "workload did not finish in time");
        pool.shutdown();

        Integer rows = jdbc.queryForObject("SELECT COUNT(*) FROM code_collision_test", Integer.class);
        Integer distinct = jdbc.queryForObject(
                "SELECT COUNT(DISTINCT code) FROM code_collision_test", Integer.class);
        return new Result(rows == null ? 0 : rows, distinct == null ? 0 : distinct, retries, failures);
    }

    /** Mirrors {@link LinkService#create} exactly, including the retry loop. */
    private void insertOne(CodeGenerator generator, AtomicInteger retries, AtomicInteger failures) {
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            Long id = jdbc.queryForObject("SELECT cct_seq.NEXTVAL FROM dual", Long.class);
            String code = generator.generate(id);
            try {
                jdbc.update("INSERT INTO code_collision_test (id, code) VALUES (?, ?)", id, code);
                return;
            } catch (DuplicateKeyException e) {
                retries.incrementAndGet();
                if (!generator.mayCollide()) {
                    // A generator that promised uniqueness and delivered a duplicate is a
                    // broken invariant, not a transient fault. Fail loudly rather than
                    // quietly re-rolling and hiding it.
                    throw new AssertionError(
                            "generator '" + generator.name() + "' produced a duplicate: " + code, e);
                }
            }
        }
        failures.incrementAndGet();
    }

    private record Result(int rows, int distinctCodes, AtomicInteger retries, AtomicInteger failures) {
    }

    /** Sanity check on the premise: 3 characters really is 238,328 slots. */
    @Test
    @DisplayName("the shrunken keyspace is the size the maths assumes")
    void keyspaceIsAsAdvertised() {
        assertEquals(238_328L, Base62.capacity(SHORT_CODE_LENGTH));
    }
}
