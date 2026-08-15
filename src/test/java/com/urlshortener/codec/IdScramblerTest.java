package com.urlshortener.codec;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * These tests are the collision-freedom claim. Everything else in Phase 2 is plumbing
 * around the property proved here.
 */
class IdScramblerTest {

    @Test
    @DisplayName("scramble then unscramble returns the original id")
    void roundTrips() {
        IdScrambler scrambler = new IdScrambler(7);
        long[] samples = {0, 1, 2, 999, 1_000_000, 123_456_789L, scrambler.capacity() - 1};
        for (long id : samples) {
            assertEquals(id, scrambler.unscramble(scrambler.scramble(id)),
                    "round trip failed for id " + id);
        }
    }

    /**
     * The headline property, checked exhaustively rather than by sampling.
     *
     * <p>A 3-character keyspace is only 238,328 values, small enough to scramble every
     * single one and confirm the outputs are a permutation of the inputs. That is a complete
     * proof for this modulus — not evidence, a proof — and the same algebra holds for
     * 62^7 because coprimality is all the argument ever depended on.
     */
    @Test
    @DisplayName("is a bijection over the ENTIRE 3-character keyspace (exhaustive)")
    void isBijectiveExhaustively() {
        IdScrambler scrambler = new IdScrambler(3);
        int capacity = (int) scrambler.capacity();
        assertEquals(238_328, capacity);

        boolean[] seen = new boolean[capacity];
        for (int id = 0; id < capacity; id++) {
            long scrambled = scrambler.scramble(id);
            assertTrue(scrambled >= 0 && scrambled < capacity, "out of range: " + scrambled);
            assertTrue(!seen[(int) scrambled],
                    "COLLISION: id " + id + " scrambled onto an already-used value " + scrambled);
            seen[(int) scrambled] = true;
        }
        // Every slot filled exactly once == a permutation. No id was left out, none doubled up.
        for (int i = 0; i < capacity; i++) {
            assertTrue(seen[i], "value " + i + " was never produced — not a permutation");
        }
    }

    @Test
    @DisplayName("one million distinct ids give one million distinct 7-char codes")
    void producesDistinctCodesAtScale() {
        IdScrambler scrambler = new IdScrambler(7);
        Set<String> codes = new HashSet<>(1_400_000);
        for (long id = 1; id <= 1_000_000; id++) {
            String code = Base62.encode(scrambler.scramble(id), 7);
            assertTrue(codes.add(code), "COLLISION at id " + id + " -> " + code);
        }
        assertEquals(1_000_000, codes.size());
    }

    @Test
    @DisplayName("consecutive ids do not produce consecutive-looking codes")
    void scattersConsecutiveIds() {
        IdScrambler scrambler = new IdScrambler(7);
        // The whole reason the scrambler exists. Without it these would be 0000001, 0000002,
        // 0000003 and the database would be walkable by counting.
        String a = Base62.encode(scrambler.scramble(1000), 7);
        String b = Base62.encode(scrambler.scramble(1001), 7);
        String c = Base62.encode(scrambler.scramble(1002), 7);

        assertTrue(differingPositions(a, b) >= 4,
                "codes for adjacent ids look too similar: " + a + " vs " + b);
        assertTrue(differingPositions(b, c) >= 4,
                "codes for adjacent ids look too similar: " + b + " vs " + c);
    }

    @Test
    @DisplayName("rejects a multiplier that is not coprime with the modulus")
    void rejectsNonCoprimeMultiplier() {
        // 62 shares both its prime factors with 62^n, so it can never be a valid multiplier.
        // Constructing this scrambler must fail loudly — a non-injective mapping that
        // silently produced duplicate codes is the exact failure this design forbids.
        assertThrows(IllegalArgumentException.class,
                () -> new IdScrambler(5, 62L, 0L));
        // ...and an even multiplier, since 62^n is always even.
        assertThrows(IllegalArgumentException.class,
                () -> new IdScrambler(5, 1_000_000L, 0L));
    }

    @Test
    @DisplayName("refuses ids beyond the keyspace instead of wrapping onto an existing code")
    void rejectsExhaustedKeyspace() {
        IdScrambler scrambler = new IdScrambler(3);
        // Exhaustion is a hard, predictable boundary — unlike "we will probably not collide",
        // it can be checked, alerted on, and planned for. Wrapping silently would reissue a
        // code that already belongs to another link.
        assertThrows(IllegalArgumentException.class,
                () -> scrambler.scramble(scrambler.capacity()));
    }

    @Test
    @DisplayName("7-character capacity is 3.52 trillion")
    void reportsCapacity() {
        assertEquals(3_521_614_606_208L, new IdScrambler(7).capacity());
    }

    private static int differingPositions(String a, String b) {
        int n = 0;
        for (int i = 0; i < a.length(); i++) {
            if (a.charAt(i) != b.charAt(i)) {
                n++;
            }
        }
        return n;
    }
}
