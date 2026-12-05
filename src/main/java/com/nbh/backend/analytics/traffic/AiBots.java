package com.nbh.backend.analytics.traffic;

import java.util.List;
import java.util.Locale;

/**
 * AI assistants' fetchers, told apart by their user agent (owner, 5 Dec 2026: which AI sends the "direct" visits). LIVE
 * ones read a page because a person asked the assistant just now, so a visit to that page soon after probably came from
 * that assistant. SEARCH ones build the assistant's own search index; TRAINING ones collect pages for training. Order
 * matters: the first that fits wins ("Claude-User" before "ClaudeBot").
 */
public final class AiBots {

    public enum Kind { LIVE, SEARCH, TRAINING }

    public record Bot(String name, String assistant, Kind kind) {}

    private record Rule(String needle, Bot bot) {}

    private static final List<Rule> RULES = List.of(
            rule("chatgpt-user", "ChatGPT-User", "chatgpt", Kind.LIVE),
            rule("oai-searchbot", "OAI-SearchBot", "chatgpt", Kind.SEARCH),
            rule("gptbot", "GPTBot", "chatgpt", Kind.TRAINING),
            rule("perplexity-user", "Perplexity-User", "perplexity", Kind.LIVE),
            rule("perplexitybot", "PerplexityBot", "perplexity", Kind.SEARCH),
            rule("claude-user", "Claude-User", "claude", Kind.LIVE),
            rule("claude-searchbot", "Claude-SearchBot", "claude", Kind.SEARCH),
            rule("claudebot", "ClaudeBot", "claude", Kind.TRAINING),
            rule("meta-externalfetcher", "Meta-ExternalFetcher", "meta-ai", Kind.LIVE),
            rule("meta-externalagent", "Meta-ExternalAgent", "meta-ai", Kind.TRAINING),
            rule("meta-webindexer", "Meta-WebIndexer", "meta-ai", Kind.SEARCH),
            rule("facebookbot", "FacebookBot", "meta-ai", Kind.TRAINING),
            rule("mistralai-user", "MistralAI-User", "mistral", Kind.LIVE),
            rule("duckassistbot", "DuckAssistBot", "duckduckgo", Kind.LIVE),
            rule("bytespider", "Bytespider", "bytedance", Kind.TRAINING),
            // Applebot feeds Siri and Spotlight; "Applebot-Extended" is only a robots.txt name, never sent.
            rule("applebot", "Applebot", "apple", Kind.SEARCH));

    private AiBots() {}

    private static Rule rule(String needle, String name, String assistant, Kind kind) {
        return new Rule(needle, new Bot(name, assistant, kind));
    }

    /** The AI fetcher this user agent belongs to, or null when it is not one. */
    public static Bot of(String userAgent) {
        if (userAgent == null || userAgent.isBlank()) return null;
        String ua = userAgent.toLowerCase(Locale.ROOT);
        for (Rule r : RULES) {
            if (ua.contains(r.needle())) return r.bot();
        }
        return null;
    }

    /** A known bot's details by its stored name, or null. */
    public static Bot byName(String name) {
        for (Rule r : RULES) {
            if (r.bot().name().equals(name)) return r.bot();
        }
        return null;
    }

    /** Names of the LIVE fetchers, for the "probably from" match. */
    public static List<String> liveNames() {
        return RULES.stream().map(Rule::bot).filter(b -> b.kind() == Kind.LIVE).map(Bot::name).toList();
    }
}
