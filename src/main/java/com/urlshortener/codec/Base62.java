package com.urlshortener.codec;

/**
 * Base62 encoding for short codes.
 *
 * <p>62 characters is not arbitrary. Base64 is out because {@code +} and {@code /} need
 * percent-encoding in a URL path, and its {@code =} padding is noise. Base62 is the largest
 * alphabet that is URL-safe, case-preserving, and needs no escaping anywhere in a URL:
 * {@code 0-9A-Za-z}.
 *
 * <p>Capacity, which is what actually decides the code length:
 * <pre>
 *   62^5 =            916 million
 *   62^6 =         56.8 billion
 *   62^7 =        3.52 trillion
 * </pre>
 * Seven characters is the sweet spot — short enough to look like a real shortener, large
 * enough that Phase 2's keyspace argument holds without a second thought.
 */
public final class Base62 {

    public static final String ALPHABET = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz";
    public static final int BASE = 62;

    /** Reverse lookup table, indexed by ASCII value. -1 means "not a base62 character". */
    private static final int[] DECODE_TABLE = new int[128];

    static {
        java.util.Arrays.fill(DECODE_TABLE, -1);
        for (int i = 0; i < ALPHABET.length(); i++) {
            DECODE_TABLE[ALPHABET.charAt(i)] = i;
        }
    }

    private Base62() {
    }

    /**
     * Encodes a non-negative value, left-padded with the zero character to {@code length}.
     *
     * <p>Fixed-width output matters: it keeps every generated code the same length (so they
     * look uniform) and it makes the encoding injective for a fixed length, which is what
     * Phase 2's collision-freedom argument leans on.
     */
    public static String encode(long value, int length) {
        if (value < 0) {
            throw new IllegalArgumentException("value must be non-negative, got " + value);
        }
        char[] buf = new char[length];
        java.util.Arrays.fill(buf, ALPHABET.charAt(0));
        int i = length - 1;
        while (value > 0) {
            if (i < 0) {
                throw new IllegalArgumentException(
                        "value " + value + " does not fit in " + length + " base62 characters");
            }
            buf[i--] = ALPHABET.charAt((int) (value % BASE));
            value /= BASE;
        }
        return new String(buf);
    }

    /** Decodes a base62 string back to its numeric value. Inverse of {@link #encode}. */
    public static long decode(String code) {
        long value = 0;
        for (int i = 0; i < code.length(); i++) {
            char c = code.charAt(i);
            int digit = (c < 128) ? DECODE_TABLE[c] : -1;
            if (digit < 0) {
                throw new IllegalArgumentException("not a base62 character: '" + c + "'");
            }
            value = value * BASE + digit;
        }
        return value;
    }

    /** The number of distinct values representable in {@code length} characters, i.e. 62^length. */
    public static long capacity(int length) {
        long cap = 1;
        for (int i = 0; i < length; i++) {
            cap *= BASE;
        }
        return cap;
    }
}
