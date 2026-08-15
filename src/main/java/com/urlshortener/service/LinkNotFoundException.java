package com.urlshortener.service;

public class LinkNotFoundException extends RuntimeException {

    private final String code;

    public LinkNotFoundException(String code) {
        super("no link for code: " + code);
        this.code = code;
    }

    public String getCode() {
        return code;
    }
}
