package com.urlshortener.service;

/**
 * Thrown when the random generator failed to find a free code within the retry budget.
 *
 * <p>This class is a Phase 1 artifact. Phase 2 deletes the code path that throws it, and
 * that deletion is the deliverable: a whole category of runtime failure — plus the alerting,
 * the runbook entry, and the "what do we tell the user?" conversation that comes with it —
 * stops existing because the design changed, not because the handling improved.
 */
public class CodeExhaustedException extends RuntimeException {

    public CodeExhaustedException(int attempts) {
        super("could not find a free short code after " + attempts + " attempts");
    }
}
