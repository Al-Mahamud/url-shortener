package com.urlshortener.service;

/**
 * Thrown when a user-supplied custom alias is already in use.
 *
 * <p>Worth noticing that this exception has no counterpart for generated codes. A caller
 * who asks for a specific name can be told "taken" — that is a legitimate 409. A caller who
 * asks for <em>any</em> name should never be told the system could not find one, and from
 * Phase 2 on it structurally cannot happen.
 */
public class AliasTakenException extends RuntimeException {

    private final String alias;

    public AliasTakenException(String alias) {
        super("alias already in use: " + alias);
        this.alias = alias;
    }

    public String getAlias() {
        return alias;
    }
}
