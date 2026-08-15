package com.urlshortener.domain;

import java.time.OffsetDateTime;

/**
 * One recorded redirect.
 *
 * <p>In Phase 1 these are inserted synchronously inside the redirect request — the mistake
 * the project exists to correct. Phase 4 turns this same object into the payload that goes
 * onto a bounded queue and then a Redis Stream, so the shape stays deliberately small and
 * cheap to serialize.
 */
public class ClickEvent {

    private Long id;
    private Long linkId;
    private String code;
    private OffsetDateTime occurredAt;
    private String ipHash;
    private String userAgent;
    private String referer;

    /**
     * The Redis Stream entry id this event came from, e.g. {@code 1723712345678-0}.
     *
     * <p>Carries a UNIQUE constraint in the database, which is what makes the consumer
     * idempotent. Redis Streams deliver at-least-once, so a consumer that crashes between
     * writing and acknowledging will see the same entries again; storing the id lets the
     * database recognise and reject the repeat rather than double-counting it.
     *
     * <p>Null for Phase 1 rows, which were written synchronously and never touched a stream.
     */
    private String streamId;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public Long getLinkId() {
        return linkId;
    }

    public void setLinkId(Long linkId) {
        this.linkId = linkId;
    }

    public String getCode() {
        return code;
    }

    public void setCode(String code) {
        this.code = code;
    }

    public OffsetDateTime getOccurredAt() {
        return occurredAt;
    }

    public void setOccurredAt(OffsetDateTime occurredAt) {
        this.occurredAt = occurredAt;
    }

    public String getIpHash() {
        return ipHash;
    }

    public void setIpHash(String ipHash) {
        this.ipHash = ipHash;
    }

    public String getUserAgent() {
        return userAgent;
    }

    public void setUserAgent(String userAgent) {
        this.userAgent = userAgent;
    }

    public String getReferer() {
        return referer;
    }

    public void setReferer(String referer) {
        this.referer = referer;
    }

    public String getStreamId() {
        return streamId;
    }

    public void setStreamId(String streamId) {
        this.streamId = streamId;
    }
}
