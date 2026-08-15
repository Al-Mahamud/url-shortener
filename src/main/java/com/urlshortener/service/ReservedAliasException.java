package com.urlshortener.service;

/**
 * Thrown when a custom alias falls inside the keyspace reserved for generated codes.
 *
 * <h2>The bug this prevents</h2>
 *
 * Phase 2 removed the retry loop from the generated-code path, because the sequence
 * generator cannot collide with <em>itself</em>. But custom aliases are written into the
 * same {@code code} column, and they come from users, who can type anything.
 *
 * <p>So: a user reserves the alias {@code aB3xY9z}. Six months later the sequence reaches
 * the id that scrambles to exactly {@code aB3xY9z}. The insert hits the unique constraint —
 * and there is no retry any more, by design. A user creating an ordinary link gets a 500,
 * for a reason nothing in the logs will explain, six months after the cause.
 *
 * <p>This is worth dwelling on: making the generator collision-free did not remove the
 * collision risk, it <em>relocated</em> it. A guarantee that holds within one code path is
 * not a guarantee about the column.
 *
 * <p>The fix is to make the two keyspaces disjoint by construction. Generated codes are
 * always exactly {@code app.code-length} characters of pure base62, so custom aliases are
 * required to differ in at least one of those respects — a different length, or containing
 * a hyphen or underscore (neither is a base62 character). Cheap to check, impossible to get
 * wrong later, and it turns a latent six-month time bomb into an immediate 400 with an
 * explanation.
 */
public class ReservedAliasException extends RuntimeException {

    private final String alias;

    public ReservedAliasException(String alias, int reservedLength) {
        super("alias '" + alias + "' is inside the reserved generated-code keyspace ("
                + reservedLength + " base62 characters)");
        this.alias = alias;
    }

    public String getAlias() {
        return alias;
    }
}
