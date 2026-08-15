package com.urlshortener.codec;

import java.math.BigInteger;

/**
 * Turns a sequential id into a scattered-looking one, reversibly and without collisions.
 *
 * <h2>The problem this solves</h2>
 *
 * Deriving the short code straight from {@code link_id_seq} would give collision-freedom for
 * free, but the codes would be {@code 0000001}, {@code 0000002}, {@code 0000003}… That leaks
 * two things you should not leak:
 *
 * <ul>
 *   <li><b>Enumerability.</b> Anyone can walk your entire link database by counting. Every
 *       private-but-unlisted link you host is one loop away from being public.</li>
 *   <li><b>Your business metrics.</b> Create two links a week apart, subtract the ids, and
 *       you know exactly how many links the service issued in between. Competitors do read
 *       this; it has embarrassed real companies.</li>
 * </ul>
 *
 * <h2>How it works</h2>
 *
 * Multiplication modulo M is a <i>bijection</i> whenever the multiplier is coprime with M:
 *
 * <pre>
 *   scramble(id) = (id * K + C) mod M         where M = 62^codeLength, gcd(K, M) = 1
 * </pre>
 *
 * Because {@code gcd(K, M) = 1}, K has a modular inverse, so the map can be undone —
 * and a map that can be undone is one-to-one. One-to-one is exactly the property we need:
 * <b>distinct ids cannot produce the same code, ever.</b> Not "with high probability".
 *
 * <p>M is chosen as {@code 62^codeLength} so the scrambled value always fits in exactly
 * that many base62 characters, keeping every generated code the same width.
 *
 * <p>{@code C} is a constant offset. It contributes nothing to collision-freedom — adding a
 * constant is trivially reversible — but it stops id 0 mapping to code 0 and makes the
 * pattern marginally less obvious.
 *
 * <h2>What this is NOT</h2>
 *
 * This is <b>obfuscation, not encryption</b>, and the difference matters. An attacker who
 * collects a couple of (id, code) pairs can solve for K and C with schoolbook algebra, and
 * then predict every code you will ever issue. That is fine for the threat model here —
 * stopping casual enumeration — and completely inadequate if codes are meant to be secret.
 *
 * <p>The real fix is a keyed Feistel network: same bijection guarantee, but recovering the
 * mapping requires breaking the round function rather than solving a linear equation. That
 * is the Phase 6 upgrade. Being able to say precisely which threat a mechanism does and does
 * not address is worth more than the mechanism.
 */
public final class IdScrambler {

    /**
     * Chosen near {@code M / φ} (the golden ratio) because that spreads consecutive inputs
     * about as evenly as a multiplier can — successive ids land far apart rather than in
     * visible arithmetic runs.
     *
     * <p>Coprimality with every {@code 62^n} is easy to satisfy and easy to check:
     * {@code 62 = 2 x 31}, so {@code 62^n} has no prime factors except 2 and 31. Any odd K
     * that is not a multiple of 31 is therefore coprime with all of them. This one is odd
     * and leaves remainder 26 mod 31.
     */
    public static final long MULTIPLIER = 2_176_477_521_915L;

    /** Arbitrary. Bijection is unaffected by an additive constant. */
    public static final long ADDEND = 1_442_695_040_888L;

    private final int codeLength;
    private final long modulus;
    private final long multiplier;
    private final long inverse;
    private final long addend;

    public IdScrambler(int codeLength) {
        this(codeLength, MULTIPLIER, ADDEND);
    }

    public IdScrambler(int codeLength, long multiplier, long addend) {
        if (codeLength < 1 || codeLength > 10) {
            throw new IllegalArgumentException("codeLength must be 1..10, got " + codeLength);
        }
        this.codeLength = codeLength;
        this.modulus = Base62.capacity(codeLength);

        BigInteger m = BigInteger.valueOf(modulus);
        BigInteger k = BigInteger.valueOf(multiplier).mod(m);

        // Fail loudly at construction rather than silently producing a non-injective map.
        // A scrambler whose multiplier shares a factor with the modulus WILL map different
        // ids onto the same code, and it will do so quietly — which is precisely the class
        // of bug this whole design exists to eliminate.
        if (!k.gcd(m).equals(BigInteger.ONE)) {
            throw new IllegalArgumentException(
                    "multiplier " + multiplier + " is not coprime with 62^" + codeLength
                            + " (" + modulus + ") — the mapping would not be injective");
        }

        this.multiplier = k.longValueExact();
        this.inverse = k.modInverse(m).longValueExact();
        this.addend = Math.floorMod(addend, modulus);
    }

    /**
     * Maps an id to its scrambled equivalent in {@code [0, 62^codeLength)}.
     *
     * @throws IllegalArgumentException if the id is outside the representable range — see
     *                                  {@link #capacity()}
     */
    public long scramble(long id) {
        if (id < 0 || id >= modulus) {
            throw new IllegalArgumentException(
                    "id " + id + " is outside the keyspace [0, " + modulus + ") for "
                            + codeLength + "-character codes");
        }
        return mulMod(id, multiplier, modulus, addend);
    }

    /** Recovers the original id. Inverse of {@link #scramble}. */
    public long unscramble(long scrambled) {
        if (scrambled < 0 || scrambled >= modulus) {
            throw new IllegalArgumentException("value out of range: " + scrambled);
        }
        long withoutAddend = Math.floorMod(scrambled - addend, modulus);
        return mulMod(withoutAddend, inverse, modulus, 0);
    }

    /**
     * Computes {@code (a * b + c) mod m} without overflowing.
     *
     * <p>The overflow here is not theoretical. With 7-character codes both operands approach
     * 3.5e12, so the product approaches 1.2e25 — while a Java long tops out at 9.2e18. Doing
     * this multiplication in {@code long} arithmetic silently wraps, and a wrapped product is
     * no longer a bijection: you get duplicate codes from a design whose entire selling point
     * is that duplicates are impossible. The bug would surface as rare unique-constraint
     * violations, months later, with no obvious cause.
     *
     * <p>BigInteger is the unglamorous, obviously-correct answer. It costs perhaps a
     * microsecond, on the create path only, next to a database round trip that costs a
     * thousand times more.
     */
    private static long mulMod(long a, long b, long m, long c) {
        return BigInteger.valueOf(a)
                .multiply(BigInteger.valueOf(b))
                .add(BigInteger.valueOf(c))
                .mod(BigInteger.valueOf(m))
                .longValueExact();
    }

    /**
     * Total number of ids this scrambler can represent.
     *
     * <p>Unlike the random generator's "we will probably not collide", exhausting this is a
     * hard, predictable, checkable event: at 62^7 you get 3.52 trillion links before the
     * generator refuses to issue another. At a million new links a day that is roughly ten
     * thousand years' notice.
     */
    public long capacity() {
        return modulus;
    }

    public int codeLength() {
        return codeLength;
    }
}
