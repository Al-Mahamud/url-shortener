package com.urlshortener.web;

import com.urlshortener.domain.Link;
import com.urlshortener.service.LinkService;
import com.urlshortener.web.dto.CreateLinkRequest;
import com.urlshortener.web.dto.LinkResponse;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;

/**
 * Management API. Deliberately separate from {@link RedirectController}: this side is
 * low-volume and may talk to the database freely, while the redirect side is the hot path
 * and is held to much stricter rules.
 */
@RestController
@RequestMapping("/api/v1/links")
public class LinkController {

    private final LinkService linkService;

    public LinkController(LinkService linkService) {
        this.linkService = linkService;
    }

    @PostMapping
    public ResponseEntity<LinkResponse> create(@Valid @RequestBody CreateLinkRequest request) {
        Link link = linkService.create(
                request.getUrl(), request.getCustomAlias(), request.getExpiresAt());

        String shortUrl = linkService.shortUrlFor(link.getCode());
        return ResponseEntity
                .created(URI.create(shortUrl))
                .body(LinkResponse.from(link, shortUrl));
    }

    @GetMapping("/{code}")
    public LinkResponse get(@PathVariable String code) {
        Link link = linkService.findByCode(code);
        return LinkResponse.from(link, linkService.shortUrlFor(code));
    }

    @DeleteMapping("/{code}")
    public ResponseEntity<Void> delete(@PathVariable String code) {
        linkService.deactivate(code);
        return ResponseEntity.status(HttpStatus.NO_CONTENT).build();
    }
}
