package com.nbh.backend.analytics.traffic;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * The website's server reports here each page an AI assistant's fetcher reads (deploy/nginx.conf in the site's repo):
 * the bot's own User-Agent and the page in X-Original-URI. Nothing about any person is sent or kept. Always 204; what
 * is not a known AI fetcher, not a page, or over the limit is dropped without a word. When AI_FETCH_KEY is set, only a
 * request carrying the same key in X-Ai-Log-Key is kept.
 */
@RestController
@RequestMapping("/api/v1/public/ai-fetches")
public class PublicAiFetchController {

    private final AiFetchService aiFetches;
    private final byte[] key;

    public PublicAiFetchController(AiFetchService aiFetches, @Value("${AI_FETCH_KEY:}") String key) {
        this.aiFetches = aiFetches;
        this.key = key == null ? new byte[0] : key.trim().getBytes(StandardCharsets.UTF_8);
    }

    @PostMapping
    public ResponseEntity<Void> fetched(HttpServletRequest http) {
        if (keyMatches(http.getHeader("X-Ai-Log-Key"))) {
            aiFetches.record(http.getHeader("User-Agent"), http.getHeader("X-Original-URI"));
        }
        return ResponseEntity.noContent().build();
    }

    private boolean keyMatches(String given) {
        if (key.length == 0) return true;
        byte[] g = given == null ? new byte[0] : given.trim().getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(key, g);
    }
}
