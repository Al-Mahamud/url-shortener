package com.urlshortener.service;

import com.urlshortener.codec.Base62;
import com.urlshortener.codec.IdScrambler;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Phase 2: the code is a pure function of an id the database already guaranteed is unique.
 *
 * <pre>
 *   link_id_seq.NEXTVAL  →  scramble()  →  base62 encode  →  "3fKp2Xz"
 *        unique              bijective       injective          unique
 * </pre>
 *
 * <h2>The argument</h2>
 *
 * Every step preserves distinctness, so the composition does too:
 *
 * <ol>
 *   <li>Oracle's sequence never issues the same value twice — across sessions, transactions,
 *       restarts, and RAC instances. This is not a property we implemented; it is one we are
 *       borrowing from a system that has had decades to get it right.</li>
 *   <li>{@link IdScrambler} multiplies modulo 62^n by a factor coprime with the modulus. That
 *       map is invertible, and invertible implies one-to-one.</li>
 *   <li>Fixed-width base62 encoding is injective (see {@code Base62Test}).</li>
 * </ol>
 *
 * Distinct ids in, distinct codes out. Not "unlikely to collide" — <b>cannot</b> collide.
 *
 * <h2>What that actually buys</h2>
 *
 * The latency win is real but secondary. What matters is that a whole branch of the system
 * stops existing: no retry loop, no retry budget to tune, no {@code CodeExhaustedException},
 * no 503 to explain to a user, no alert, no runbook entry, no "collisions spiked" dashboard.
 * The failure mode is not handled better — it is <em>absent</em>.
 *
 * <p>That is the difference between a probabilistic design and a structural one, and it is
 * the whole reason this phase exists.
 */
@Component
@ConditionalOnProperty(name = "app.code-generator", havingValue = "sequence")
public class SequenceCodeGenerator implements CodeGenerator {

    private final IdScrambler scrambler;
    private final int codeLength;

    // With two constructors and neither annotated, Spring will not guess — it looks for a
    // no-arg constructor and fails. @Autowired names the one the container should use.
    @Autowired
    public SequenceCodeGenerator(@Value("${app.code-length:7}") int codeLength) {
        this.codeLength = codeLength;
        this.scrambler = new IdScrambler(codeLength);
    }

    /** Test constructor, so the concurrency test can drive a deliberately tiny keyspace. */
    public SequenceCodeGenerator(int codeLength, IdScrambler scrambler) {
        this.codeLength = codeLength;
        this.scrambler = scrambler;
    }

    @Override
    public String generate(long linkId) {
        return Base62.encode(scrambler.scramble(linkId), codeLength);
    }

    /**
     * Always false — and {@link LinkService} treats a duplicate from this generator as a
     * hard programming error rather than something to retry. If this ever fires, the
     * invariant is broken and quietly re-rolling would hide that.
     */
    @Override
    public boolean mayCollide() {
        return false;
    }

    @Override
    public String name() {
        return "sequence-scrambled";
    }

    /**
     * Recovers the link id from a code. Not needed for the redirect (the cache and the
     * database are both keyed by code), but it makes the bijection testable end to end,
     * which is how the collision-freedom claim gets verified rather than asserted.
     */
    public long idFromCode(String code) {
        return scrambler.unscramble(Base62.decode(code));
    }

    public long capacity() {
        return scrambler.capacity();
    }
}
