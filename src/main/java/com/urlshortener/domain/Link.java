package com.urlshortener.domain;

import java.time.OffsetDateTime;

/**
 * A shortened link.
 *
 * <p>A mutable POJO rather than a record because MyBatis auto-mapping populates results
 * through setters; record support needs explicit constructor mapping and buys nothing here.
 *
 * <p>{@code active} and {@code custom} are {@code int} rather than {@code boolean} on
 * purpose. They are stored as Oracle {@code NUMBER(1)}, and binding a Java boolean to a
 * NUMBER column depends on driver-specific coercion. Keeping the field an int makes the
 * JDBC binding unambiguous; the {@code isActive()} / {@code isCustom()} helpers give
 * callers the boolean they actually want.
 */
public class Link {

    private Long id;
    private String code;
    private String longUrl;
    private OffsetDateTime createdAt;
    private OffsetDateTime expiresAt;
    private int active = 1;
    private int custom = 0;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getCode() {
        return code;
    }

    public void setCode(String code) {
        this.code = code;
    }

    public String getLongUrl() {
        return longUrl;
    }

    public void setLongUrl(String longUrl) {
        this.longUrl = longUrl;
    }

    public OffsetDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(OffsetDateTime createdAt) {
        this.createdAt = createdAt;
    }

    public OffsetDateTime getExpiresAt() {
        return expiresAt;
    }

    public void setExpiresAt(OffsetDateTime expiresAt) {
        this.expiresAt = expiresAt;
    }

    public int getActive() {
        return active;
    }

    public void setActive(int active) {
        this.active = active;
    }

    public int getCustom() {
        return custom;
    }

    public void setCustom(int custom) {
        this.custom = custom;
    }

    // The convenience readers below are deliberately NOT named isActive()/isCustom().
    //
    // Pairing `int getActive()` with `boolean isActive()` gives one JavaBeans property two
    // getters of different types, which MyBatis rejects outright:
    //   "Illegal overloaded getter method with ambiguous type for property 'active'".
    // Anything reflective over beans — MyBatis, Jackson, Spring's binder — has the same
    // problem, so the names have to stay distinct from the property names.

    public boolean enabled() {
        return active == 1;
    }

    public boolean userChosenCode() {
        return custom == 1;
    }

    /** True when the link carries an expiry that has already passed. */
    public boolean expired() {
        return expiresAt != null && expiresAt.isBefore(OffsetDateTime.now());
    }

    /** A link is only followable when it is both active and unexpired. */
    public boolean followable() {
        return enabled() && !expired();
    }

    @Override
    public String toString() {
        return "Link{id=" + id + ", code='" + code + "', active=" + active + '}';
    }
}
