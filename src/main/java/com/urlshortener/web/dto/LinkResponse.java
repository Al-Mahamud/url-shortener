package com.urlshortener.web.dto;

import com.urlshortener.domain.Link;

import java.time.OffsetDateTime;

public record LinkResponse(
        String code,
        String shortUrl,
        String longUrl,
        OffsetDateTime createdAt,
        OffsetDateTime expiresAt,
        boolean active,
        boolean custom
) {

    public static LinkResponse from(Link link, String shortUrl) {
        return new LinkResponse(
                link.getCode(),
                shortUrl,
                link.getLongUrl(),
                link.getCreatedAt(),
                link.getExpiresAt(),
                link.enabled(),
                link.userChosenCode()
        );
    }
}
