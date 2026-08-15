package com.urlshortener.cache;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicLongArray;

/**
 * A Bloom filter over every code that exists, used to answer "definitely not here" without
 * touching Redis or Oracle.
 *
 * <h2>Why negative caching was not enough</h2>
 *
 * Negative caching remembers <em>specific</em> missing keys. It defends beautifully against
 * the same dead link being requested a million times — a deleted link still being shared, a
 * broken href on a popular page.
 *
 * <p>It does nothing against a flood of <em>distinct</em> random codes. Every request is a
 * different key, so every request is a genuine cache miss, so every request reaches the
 * database. Measured on this project: 18,165 random-code requests produced 18,165 database
 * reads with negative caching fully working. The cache was not broken — the attack simply
 * never asks for anything twice, and a cache can only help with repetition.
 *
 * <p>This is the useful lesson. "Add a cache" is not a defence; it is a defence against
 * repeated reads. An attacker who controls the keys chooses not to repeat.
 *
 * <h2>Why a Bloom filter is the right shape</h2>
 *
 * The question we need answered is not "what is this code?" but "does this code exist at
 * all?" — one bit, for which an exact answer is unnecessary. A Bloom filter gives that bit in
 * a few nanoseconds from a few megabytes of memory, with one crucial asymmetry:
 *
 * <ul>
 *   <li><b>No false negatives.</b> If a code was added, the filter always says "maybe". A real
 *       link can therefore never be wrongly rejected — the failure that would actually
 *       matter is impossible.</li>
 *   <li><b>False positives are allowed</b>, at a rate we choose. A false positive costs one
 *       cache lookup and possibly one database read, after which the negative cache absorbs
 *       the repeat. The error falls on the harmless side.</li>
 * </ul>
 *
 * Getting the direction of the uncertainty right is the whole design. A structure that
 * occasionally said "definitely absent" about a link that existed would be unusable, however
 * rarely it did it.
 *
 * <h2>Limits worth stating</h2>
 *
 * <ul>
 *   <li><b>Per-instance.</b> A link created on instance A is unknown to instance B's filter
 *       until it is rebuilt. With multiple instances you would publish creates over Redis
 *       pub/sub, or move the filter into Redis itself (RedisBloom's {@code BF.*}). Left
 *       in-process here because the single-node behaviour is what makes the mechanism
 *       legible.</li>
 *   <li><b>No removal.</b> Standard Bloom filters cannot unset bits without risking false
 *       negatives for other keys. Deleted codes therefore stay "maybe present" — which costs
 *       one database read that the negative cache then absorbs. A counting or cuckoo filter
 *       supports deletion if that ever matters.</li>
 *   <li><b>Fills up.</b> The false-positive rate is only the configured one at or below the
 *       expected insert count. Past that it degrades, silently, toward useless. Monitor
 *       {@link #approximateFillRatio()}.</li>
 * </ul>
 */
public final class CodeExistenceFilter {

    private final AtomicLongArray bits;
    private final long bitCount;
    private final int hashCount;
    private final long expectedInsertions;

    private volatile long insertions;

    /**
     * @param expectedInsertions how many codes this filter is sized for
     * @param falsePositiveRate  acceptable false-positive probability at that size, e.g. 0.01
     */
    public CodeExistenceFilter(long expectedInsertions, double falsePositiveRate) {
        if (expectedInsertions <= 0) {
            throw new IllegalArgumentException("expectedInsertions must be positive");
        }
        if (falsePositiveRate <= 0 || falsePositiveRate >= 1) {
            throw new IllegalArgumentException("falsePositiveRate must be in (0,1)");
        }
        this.expectedInsertions = expectedInsertions;

        // Standard sizing. m = -n ln(p) / (ln 2)^2 bits, k = (m/n) ln 2 hashes.
        double ln2 = Math.log(2);
        long m = (long) Math.ceil(-expectedInsertions * Math.log(falsePositiveRate) / (ln2 * ln2));
        int k = Math.max(1, (int) Math.round((double) m / expectedInsertions * ln2));

        this.bitCount = m;
        this.hashCount = k;
        this.bits = new AtomicLongArray((int) ((m + 63) / 64));
    }

    /**
     * Records that a code exists.
     *
     * <p>Uses compare-and-set rather than a plain write. A lost update here would clear a bit
     * another thread had just set, and a cleared bit is a false <em>negative</em> — the one
     * error this structure is not allowed to make. Adds happen only on link creation, so the
     * CAS loop is off the hot path.
     */
    public void add(String code) {
        long[] h = hash(code);
        for (int i = 0; i < hashCount; i++) {
            long bit = Math.floorMod(h[0] + (long) i * h[1], bitCount);
            int word = (int) (bit >>> 6);
            long mask = 1L << (bit & 63);
            long current;
            do {
                current = bits.get(word);
                if ((current & mask) != 0) {
                    break; // already set
                }
            } while (!bits.compareAndSet(word, current, current | mask));
        }
        insertions++;
    }

    /**
     * @return false only if the code is <b>definitely</b> absent; true if it may be present.
     */
    public boolean mightContain(String code) {
        long[] h = hash(code);
        for (int i = 0; i < hashCount; i++) {
            long bit = Math.floorMod(h[0] + (long) i * h[1], bitCount);
            if ((bits.get((int) (bit >>> 6)) & (1L << (bit & 63))) == 0) {
                return false; // a single clear bit proves absence
            }
        }
        return true;
    }

    /**
     * Two independent 64-bit hashes, from which all k bit positions are derived as
     * {@code h1 + i*h2}.
     *
     * <p>Kirsch and Mitzenmacher showed this gives the same false-positive behaviour as k
     * independent hashes, so we pay for two instead of k. FNV-1a with two different offset
     * bases is plenty here: the input is short, and a Bloom filter needs good distribution,
     * not cryptographic strength.
     */
    private static long[] hash(String code) {
        byte[] data = code.getBytes(StandardCharsets.UTF_8);

        long h1 = 0xcbf29ce484222325L;
        long h2 = 0x9e3779b97f4a7c15L;
        for (byte b : data) {
            h1 = (h1 ^ (b & 0xff)) * 0x100000001b3L;
            h2 = (h2 ^ (b & 0xff)) * 0xc2b2ae3d27d4eb4fL;
            h2 = Long.rotateLeft(h2, 31);
        }
        // Final avalanche so nearby inputs do not produce nearby hashes — short base62 codes
        // differ in very few bits, and the whole point is to scatter them.
        h1 = mix(h1);
        h2 = mix(h2);
        // h2 must be odd and non-zero, or h1 + i*h2 would revisit the same bit repeatedly.
        return new long[]{h1, h2 | 1};
    }

    private static long mix(long z) {
        z = (z ^ (z >>> 33)) * 0xff51afd7ed558ccdL;
        z = (z ^ (z >>> 33)) * 0xc4ceb9fe1a85ec53L;
        return z ^ (z >>> 33);
    }

    public long bitCount() {
        return bitCount;
    }

    public int hashCount() {
        return hashCount;
    }

    public long insertions() {
        return insertions;
    }

    /**
     * How full the filter is relative to what it was sized for. Past 1.0 the configured
     * false-positive rate no longer holds and the filter needs rebuilding at a larger size.
     */
    public double approximateFillRatio() {
        return (double) insertions / expectedInsertions;
    }
}
