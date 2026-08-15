package com.urlshortener.web.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.OffsetDateTime;

public class CreateLinkRequest {

    @NotBlank(message = "url is required")
    @Size(max = 2048, message = "url must be at most 2048 characters")
    @Pattern(regexp = "^https?://.+", message = "url must start with http:// or https://")
    private String url;

    /**
     * Optional user-chosen code.
     *
     * <p>Length is capped below the generated-code length floor and validated here rather
     * than at the database, so a bad alias is a 400 (your input is wrong) instead of a 500
     * (our constraint blew up).
     */
    @Size(min = 3, max = 16, message = "customAlias must be between 3 and 16 characters")
    @Pattern(regexp = "^[A-Za-z0-9_-]*$",
            message = "customAlias may only contain letters, digits, hyphen and underscore")
    private String customAlias;

    private OffsetDateTime expiresAt;

    public String getUrl() {
        return url;
    }

    public void setUrl(String url) {
        this.url = url;
    }

    public String getCustomAlias() {
        return customAlias;
    }

    public void setCustomAlias(String customAlias) {
        this.customAlias = customAlias;
    }

    public OffsetDateTime getExpiresAt() {
        return expiresAt;
    }

    public void setExpiresAt(OffsetDateTime expiresAt) {
        this.expiresAt = expiresAt;
    }
}
