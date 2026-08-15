package com.urlshortener.codec;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class Base62Test {

    @Test
    @DisplayName("encode then decode returns the original value")
    void roundTrips() {
        long[] samples = {0, 1, 61, 62, 63, 3843, 3844, 1_000_000, 999_999_999L, Base62.capacity(7) - 1};
        for (long value : samples) {
            String encoded = Base62.encode(value, 7);
            assertEquals(value, Base62.decode(encoded), "round trip failed for " + value);
        }
    }

    @Test
    @DisplayName("output is always exactly the requested width")
    void isFixedWidth() {
        for (long value = 0; value < 5000; value++) {
            assertEquals(7, Base62.encode(value, 7).length());
        }
    }

    /**
     * The property Phase 2's collision-freedom argument actually rests on.
     *
     * <p>Base62 encoding at a fixed width is injective: distinct inputs give distinct
     * outputs. So if the numbers going in are unique, the codes coming out are unique — no
     * database lookup required. This test is the "no collisions" half of that claim; the
     * scrambler test in Phase 2 supplies the other half.
     */
    @Test
    @DisplayName("distinct values encode to distinct codes")
    void isInjective() {
        Set<String> seen = new HashSet<>();
        for (long value = 0; value < 200_000; value++) {
            assertTrue(seen.add(Base62.encode(value, 7)), "collision at " + value);
        }
        assertEquals(200_000, seen.size());
    }

    @Test
    @DisplayName("uses only URL-safe characters")
    void isUrlSafe() {
        // No +, /, or = — the characters that make base64 unusable in a URL path without
        // escaping. Anything matching this class can sit in a path segment untouched.
        assertTrue(Base62.ALPHABET.matches("^[0-9A-Za-z]+$"));
        assertEquals(62, Base62.ALPHABET.length());
        assertEquals(62, Base62.ALPHABET.chars().distinct().count(), "alphabet has duplicates");
    }

    @Test
    @DisplayName("encoding is case sensitive")
    void isCaseSensitive() {
        // Worth asserting explicitly: it is what buys 62 characters instead of 36, and it
        // is also why these codes cannot be safely read aloud over a phone.
        assertNotEquals(Base62.decode("aaaaaaa"), Base62.decode("AAAAAAA"));
    }

    @Test
    @DisplayName("capacity matches 62^n")
    void reportsCapacity() {
        assertEquals(62L, Base62.capacity(1));
        assertEquals(3_844L, Base62.capacity(2));
        assertEquals(3_521_614_606_208L, Base62.capacity(7));
    }

    @Test
    @DisplayName("rejects values too large for the requested width")
    void rejectsOverflow() {
        assertThrows(IllegalArgumentException.class, () -> Base62.encode(Base62.capacity(3), 3));
    }

    @Test
    @DisplayName("rejects negative values and non-alphabet characters")
    void rejectsBadInput() {
        assertThrows(IllegalArgumentException.class, () -> Base62.encode(-1, 7));
        assertThrows(IllegalArgumentException.class, () -> Base62.decode("abc-def"));
    }
}
