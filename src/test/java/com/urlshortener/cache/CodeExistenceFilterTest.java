package com.urlshortener.cache;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CodeExistenceFilterTest {

    /**
     * The property everything else depends on. A false negative would mean a real link
     * returning 404 from memory, without ever consulting the database — a wrong answer that
     * no amount of retrying would fix.
     */
    @Test
    @DisplayName("NEVER produces a false negative")
    void neverFalseNegative() {
        CodeExistenceFilter filter = new CodeExistenceFilter(100_000, 0.01);
        List<String> added = new ArrayList<>();
        for (int i = 0; i < 100_000; i++) {
            String code = "code" + i;
            filter.add(code);
            added.add(code);
        }
        for (String code : added) {
            assertTrue(filter.mightContain(code), "FALSE NEGATIVE for " + code);
        }
    }

    @Test
    @DisplayName("false positive rate stays near the configured target")
    void honoursFalsePositiveRate() {
        int n = 100_000;
        double target = 0.01;
        CodeExistenceFilter filter = new CodeExistenceFilter(n, target);
        for (int i = 0; i < n; i++) {
            filter.add("present" + i);
        }

        int falsePositives = 0;
        int trials = 100_000;
        for (int i = 0; i < trials; i++) {
            if (filter.mightContain("absent" + i)) {
                falsePositives++;
            }
        }
        double observed = (double) falsePositives / trials;
        // Generous bound — this is a probabilistic structure and the test must not be flaky.
        // The point is that it lands near 1%, not near 50%.
        assertTrue(observed < target * 3,
                "false positive rate " + observed + " is far above the configured " + target);
    }

    @Test
    @DisplayName("an empty filter rejects everything")
    void emptyFilterRejectsAll() {
        // Which is exactly why the filter MUST be fully warmed before serving traffic:
        // an empty filter answers "definitely absent" for every real link in the database.
        CodeExistenceFilter filter = new CodeExistenceFilter(1000, 0.01);
        assertFalse(filter.mightContain("anything"));
    }

    @Test
    @DisplayName("concurrent adds never lose a bit")
    void isThreadSafe() throws Exception {
        // A lost update would clear a bit another thread just set, turning a benign race into
        // a false negative. Hence compare-and-set rather than a plain write.
        CodeExistenceFilter filter = new CodeExistenceFilter(50_000, 0.01);
        int threads = 8;
        int perThread = 5_000;

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);

        for (int t = 0; t < threads; t++) {
            final int id = t;
            pool.submit(() -> {
                try {
                    start.await();
                    for (int i = 0; i < perThread; i++) {
                        filter.add("t" + id + "-" + i);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertTrue(done.await(60, TimeUnit.SECONDS));
        pool.shutdown();

        for (int t = 0; t < threads; t++) {
            for (int i = 0; i < perThread; i++) {
                assertTrue(filter.mightContain("t" + t + "-" + i),
                        "FALSE NEGATIVE after concurrent adds: t" + t + "-" + i);
            }
        }
    }

    @Test
    @DisplayName("sizing follows the standard Bloom formulas")
    void sizesCorrectly() {
        CodeExistenceFilter filter = new CodeExistenceFilter(1_000_000, 0.01);
        // m = -n ln p / (ln 2)^2 ~= 9.58 bits per element; k = (m/n) ln 2 ~= 7
        assertTrue(filter.bitCount() > 9_000_000 && filter.bitCount() < 10_500_000,
                "unexpected bit count: " + filter.bitCount());
        assertEquals(7, filter.hashCount());
    }
}
