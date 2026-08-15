package com.urlshortener.service;

/**
 * Produces the short code for a new link.
 *
 * <p>The interface exists so Phase 2 can swap the implementation and re-run the identical
 * concurrency test against both, rather than asking you to take the improvement on faith.
 */
public interface CodeGenerator {

    /**
     * Returns a candidate code for a link that is about to be inserted.
     *
     * @param linkId the id already reserved for this link. The Phase 1 implementation
     *               ignores it; the Phase 2 implementation is built entirely on it, and
     *               that difference is the whole lesson.
     */
    String generate(long linkId);

    /**
     * Whether a caller must be prepared for this generator to produce a code that already
     * exists, and retry.
     *
     * <p>{@code true} for the random generator, {@code false} for the sequence-derived one.
     * {@link LinkService} branches on this, so the retry loop simply stops existing once
     * the generator can guarantee uniqueness.
     */
    boolean mayCollide();

    /** Human-readable name, surfaced in the stats endpoint so you can see which one is live. */
    String name();
}
