package com.urlshortener.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SequenceCodeGeneratorTest {

    private final SequenceCodeGenerator generator = new SequenceCodeGenerator(7);

    @Test
    @DisplayName("declares that it cannot collide")
    void neverCollides() {
        // LinkService branches on this to decide whether a retry loop is needed at all.
        assertFalse(generator.mayCollide());
    }

    @Test
    @DisplayName("codes are always exactly 7 characters")
    void producesFixedWidthCodes() {
        for (long id = 1; id <= 10_000; id++) {
            assertEquals(7, generator.generate(id).length(), "wrong width for id " + id);
        }
    }

    @Test
    @DisplayName("a code maps back to the id that produced it")
    void isReversible() {
        for (long id : new long[]{1, 2, 42, 100_000, 987_654_321L}) {
            assertEquals(id, generator.idFromCode(generator.generate(id)));
        }
    }

    @Test
    @DisplayName("100k sequential ids give 100k distinct codes")
    void isCollisionFreeOverSequentialIds() {
        // Sequential input is the worst case for a bad scrambler and a non-issue for a
        // bijective one — which is exactly the situation a real sequence produces.
        Set<String> codes = new HashSet<>(140_000);
        for (long id = 1; id <= 100_000; id++) {
            assertTrue(codes.add(generator.generate(id)), "collision at id " + id);
        }
    }

    @Test
    @DisplayName("consecutive ids do not produce guessable neighbouring codes")
    void doesNotLeakOrdering() {
        // If this failed, anyone with one link could walk to the next by incrementing.
        String first = generator.generate(500_000);
        String second = generator.generate(500_001);
        assertTrue(differing(first, second) >= 4,
                "adjacent ids produced similar codes: " + first + " / " + second);
    }

    @Test
    @DisplayName("uses only base62 characters, so generated codes need no URL escaping")
    void producesUrlSafeCodes() {
        for (long id = 1; id <= 5_000; id++) {
            assertTrue(generator.generate(id).matches("^[0-9A-Za-z]{7}$"));
        }
    }

    @Test
    @DisplayName("capacity is 3.52 trillion codes")
    void reportsCapacity() {
        assertEquals(3_521_614_606_208L, generator.capacity());
    }

    private static int differing(String a, String b) {
        int n = 0;
        for (int i = 0; i < a.length(); i++) {
            if (a.charAt(i) != b.charAt(i)) {
                n++;
            }
        }
        return n;
    }
}
