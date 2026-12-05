package com.nbh.backend.analytics.traffic;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class AiBotsTest {

    @Test
    void tellsAiFetchersApartByUserAgent() {
        assertThat(AiBots.of("Mozilla/5.0 AppleWebKit/537.36 (KHTML, like Gecko); compatible; ChatGPT-User/1.0; +https://openai.com/bot").name())
                .isEqualTo("ChatGPT-User");
        assertThat(AiBots.of("Mozilla/5.0 (compatible; OAI-SearchBot/1.0; +https://openai.com/searchbot)").kind())
                .isEqualTo(AiBots.Kind.SEARCH);
        assertThat(AiBots.of("Mozilla/5.0 (compatible; GPTBot/1.2)").kind()).isEqualTo(AiBots.Kind.TRAINING);
        assertThat(AiBots.of("Mozilla/5.0 (compatible; Perplexity-User/1.0)").assistant()).isEqualTo("perplexity");
        assertThat(AiBots.of("Mozilla/5.0 (compatible; PerplexityBot/1.0)").kind()).isEqualTo(AiBots.Kind.SEARCH);
        assertThat(AiBots.of("Mozilla/5.0 (compatible; Claude-User/1.0; +Claude-User@anthropic.com)").kind())
                .isEqualTo(AiBots.Kind.LIVE);
        assertThat(AiBots.of("Mozilla/5.0 (compatible; ClaudeBot/1.0; +claudebot@anthropic.com)").kind())
                .isEqualTo(AiBots.Kind.TRAINING);
        assertThat(AiBots.of("meta-externalfetcher/1.1 (+https://developers.facebook.com/docs/sharing/webmasters/crawler)").assistant())
                .isEqualTo("meta-ai");
        assertThat(AiBots.of("meta-externalagent/1.1").kind()).isEqualTo(AiBots.Kind.TRAINING);
        assertThat(AiBots.of("Mozilla/5.0 (compatible; meta-webindexer/1.1 (+https://developers.facebook.com/docs/sharing/webmasters/crawler))").kind())
                .isEqualTo(AiBots.Kind.SEARCH);
        assertThat(AiBots.of("Mozilla/5.0 (compatible; Bytespider; spider-feedback@bytedance.com)").name()).isEqualTo("Bytespider");
        assertThat(AiBots.of("Mozilla/5.0 (Macintosh) Safari/605.1.15 (Applebot/0.1)").assistant()).isEqualTo("apple");
        assertThat(AiBots.of("DuckAssistBot/1.2").kind()).isEqualTo(AiBots.Kind.LIVE);
        assertThat(AiBots.of("Mozilla/5.0 (compatible; MistralAI-User/1.0)").assistant()).isEqualTo("mistral");
    }

    @Test
    void shoppersAndOtherBotsAreNotAiFetchers() {
        assertThat(AiBots.of("Mozilla/5.0 (Linux; Android 14) Chrome/131 Mobile Safari/537.36")).isNull();
        assertThat(AiBots.of("Mozilla/5.0 (compatible; Googlebot/2.1)")).isNull();
        assertThat(AiBots.of("WhatsApp/2.23.20.0")).isNull();
        assertThat(AiBots.of(null)).isNull();
    }

    @Test
    void liveFetchersAreTheOnesUsedForMatching() {
        assertThat(AiBots.liveNames()).contains("ChatGPT-User", "Perplexity-User", "Claude-User", "Meta-ExternalFetcher")
                .doesNotContain("GPTBot", "OAI-SearchBot", "ClaudeBot");
    }

    @Test
    void pagePathMatchesHowVisitsKeepTheirLandingPage() {
        assertThat(AiFetchService.pagePath("/shop/lashes/?utm_source=chatgpt.com")).isEqualTo("/shop/lashes");
        assertThat(AiFetchService.pagePath("/shop/lashes")).isEqualTo("/shop/lashes");
        assertThat(AiFetchService.pagePath("/shop/lashes/index.html")).isEqualTo("/shop/lashes");
        assertThat(AiFetchService.pagePath("/about.html")).isEqualTo("/about");
        assertThat(AiFetchService.pagePath("/")).isEqualTo("/");
        assertThat(AiFetchService.pagePath("/robots.txt")).isNull();
        assertThat(AiFetchService.pagePath("/images/a.webp")).isNull();
        assertThat(AiFetchService.pagePath("https://evil.example/")).isNull();
        assertThat(AiFetchService.pagePath(null)).isNull();
    }

    @Test
    void referrerHostKeepsOnlyABareHost() {
        assertThat(TrafficService.referrerHost("chatgpt.com")).isEqualTo("chatgpt.com");
        assertThat(TrafficService.referrerHost("WWW.Perplexity.AI")).isEqualTo("perplexity.ai");
        assertThat(TrafficService.referrerHost("com.openai.chatgpt")).isEqualTo("com.openai.chatgpt");
        assertThat(TrafficService.referrerHost("chatgpt.com/c/123?q=phone")).isNull();
        assertThat(TrafficService.referrerHost("someone@example.com")).isNull();
        assertThat(TrafficService.referrerHost("")).isNull();
    }
}
