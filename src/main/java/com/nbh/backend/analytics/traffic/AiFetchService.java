package com.nbh.backend.analytics.traffic;

import com.nbh.backend.analytics.traffic.TrafficDtos.AiBotRow;
import com.nbh.backend.analytics.traffic.TrafficDtos.AiMatch;
import com.nbh.backend.analytics.traffic.TrafficDtos.AiPageRow;
import com.nbh.backend.analytics.traffic.TrafficDtos.AiProbableRow;
import com.nbh.backend.analytics.traffic.TrafficDtos.AiReport;
import com.nbh.backend.analytics.traffic.TrafficDtos.ReferrerRow;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Pages read by AI assistants' fetchers, and DIRECT visits that probably came from an assistant (owner, 5 Dec 2026).
 * The website's server sends a copy of each AI fetcher's page request here (deploy/nginx.conf in the site's repo). A
 * DIRECT visit that lands on a page a LIVE fetcher read in the {@link #MATCH_WINDOW} before is shown as "probably" that
 * assistant: a person asked it, it read the page, and the person tapped the link in the app, which sends no referrer.
 * It is a likely match, not proof (two people at once, or a link copied from the answer, look the same).
 */
@Service
public class AiFetchService {

    static final Duration MATCH_WINDOW = Duration.ofMinutes(10);
    /** Most fetches kept per minute, so a flood of fake ones can't fill the table. */
    private static final int MAX_PER_MINUTE = 600;

    private final NamedParameterJdbcTemplate jdbc;
    private final Clock clock;
    private long windowStart;
    private int inWindow;

    public AiFetchService(NamedParameterJdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /** Keeps the read when the user agent is a known AI fetcher and the address is a page; false when dropped. */
    @Transactional
    public boolean record(String userAgent, String uri) {
        AiBots.Bot bot = AiBots.of(userAgent);
        String path = pagePath(uri);
        if (bot == null || path == null || !roomThisMinute()) return false;
        jdbc.update("INSERT INTO ai_fetch (bot, path, at) VALUES (:bot, :path, :at)", new MapSqlParameterSource()
                .addValue("bot", bot.name()).addValue("path", path).addValue("at", Timestamp.from(Instant.now(clock))));
        return true;
    }

    private synchronized boolean roomThisMinute() {
        long minute = Instant.now(clock).getEpochSecond() / 60;
        if (minute != windowStart) {
            windowStart = minute;
            inWindow = 0;
        }
        return ++inWindow <= MAX_PER_MINUTE;
    }

    /**
     * The page's path the way visits keep their landing page: no query or fragment, no closing slash (the site answers
     * both), "/x.html" and "/x/index.html" as "/x". Files (pictures, scripts, robots.txt) are not pages: null.
     */
    static String pagePath(String uri) {
        if (uri == null || uri.isBlank()) return null;
        String v = uri.trim();
        int cut = v.indexOf('?');
        if (cut >= 0) v = v.substring(0, cut);
        cut = v.indexOf('#');
        if (cut >= 0) v = v.substring(0, cut);
        if (!v.startsWith("/") || v.startsWith("//")) return null;
        v = v.replaceAll("/index\\.html$", "/").replaceAll("\\.html$", "");
        String last = v.substring(v.lastIndexOf('/') + 1);
        if (last.contains(".")) return null;
        v = trimSlash(v);
        return v.length() > 300 ? v.substring(0, 300) : v;
    }

    static String trimSlash(String path) {
        String v = path;
        while (v.length() > 1 && v.endsWith("/")) v = v.substring(0, v.length() - 1);
        return v;
    }

    @Transactional(readOnly = true)
    public AiReport report(LocalDate from, LocalDate to) {
        LocalDate end = to.isBefore(from) ? from : to;
        var p = new MapSqlParameterSource()
                .addValue("a", Timestamp.from(from.atStartOfDay(TrafficService.NAIROBI).toInstant()))
                .addValue("b", Timestamp.from(end.plusDays(1).atStartOfDay(TrafficService.NAIROBI).toInstant()))
                .addValue("live", AiBots.liveNames())
                .addValue("window", MATCH_WINDOW.toSeconds());

        Boolean any = jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM ai_fetch)", p, Boolean.class);

        List<AiBotRow> bots = jdbc.query("""
                SELECT bot, COUNT(*) AS reads, COUNT(DISTINCT path) AS pages, MAX(at) AS last FROM ai_fetch
                WHERE at >= :a AND at < :b GROUP BY bot ORDER BY reads DESC, bot
                """, p, (rs, i) -> {
            AiBots.Bot b = AiBots.byName(rs.getString("bot"));
            return new AiBotRow(rs.getString("bot"), b == null ? "" : b.assistant(), b == null ? "" : b.kind().name(),
                    rs.getLong("reads"), rs.getLong("pages"), rs.getTimestamp("last").toInstant());
        });

        Map<String, long[]> pageCounts = new LinkedHashMap<>();
        Map<String, Instant> pageLast = new HashMap<>();
        jdbc.query("""
                SELECT path, bot, COUNT(*) AS reads, MAX(at) AS last FROM ai_fetch
                WHERE at >= :a AND at < :b GROUP BY path, bot
                """, p, rs -> {
            AiBots.Bot b = AiBots.byName(rs.getString("bot"));
            String assistant = b == null ? "" : b.assistant();
            String key = rs.getString("path") + "\u0000" + assistant;
            long[] c = pageCounts.computeIfAbsent(key, k -> new long[2]);
            c[b != null && b.kind() == AiBots.Kind.LIVE ? 0 : 1] += rs.getLong("reads");
            Instant last = rs.getTimestamp("last").toInstant();
            pageLast.merge(key, last, (x, y) -> x.isAfter(y) ? x : y);
        });
        List<AiPageRow> pages = pageCounts.entrySet().stream()
                .map(e -> {
                    String[] k = e.getKey().split("\u0000", -1);
                    return new AiPageRow(k[0], k[1], e.getValue()[0], e.getValue()[1], pageLast.get(e.getKey()));
                })
                .sorted(Comparator.comparingLong((AiPageRow r) -> r.liveReads() + r.otherReads()).reversed()
                        .thenComparing(AiPageRow::path))
                .limit(50)
                .toList();

        Long direct = jdbc.queryForObject(
                "SELECT COUNT(*) FROM site_visit WHERE channel = 'DIRECT' AND started_at >= :a AND started_at < :b",
                p, Long.class);

        // Each DIRECT visit with the latest LIVE read of its landing page in the window just before it.
        record Hit(UUID visit, Instant visitAt, String landing, String bot, Instant fetchAt) {}
        List<Hit> hits = jdbc.query("""
                SELECT v.id, v.started_at, v.landing, f.bot, f.at
                FROM site_visit v
                JOIN LATERAL (
                    SELECT f.bot, f.at FROM ai_fetch f
                    -- The landing page normalised like pagePath(): no ".html" or "/index.html", no closing slash.
                    WHERE f.path = COALESCE(NULLIF(regexp_replace(regexp_replace(COALESCE(v.landing, ''),
                                        '(/index)?\\.html$', ''), '(.)/+$', '\\1'), ''), '/')
                      AND f.bot IN (:live)
                      AND f.at <= v.started_at
                      AND f.at >= v.started_at - make_interval(secs => :window)
                    ORDER BY f.at DESC LIMIT 1) f ON TRUE
                WHERE v.channel = 'DIRECT' AND v.started_at >= :a AND v.started_at < :b
                ORDER BY v.started_at DESC
                """, p, (rs, i) -> new Hit(rs.getObject("id", UUID.class), rs.getTimestamp("started_at").toInstant(),
                rs.getString("landing"), rs.getString("bot"), rs.getTimestamp("at").toInstant()));

        Map<UUID, Long> ordersByVisit = new HashMap<>();
        if (!hits.isEmpty()) {
            jdbc.query("""
                    SELECT o.visit_id, COUNT(*) AS n FROM customer_order o
                    WHERE o.visit_id IN (:ids) AND %s GROUP BY 1
                    """.formatted(TrafficService.REAL_OR_DEMO),
                    new MapSqlParameterSource("ids", hits.stream().map(Hit::visit).toList()),
                    rs -> { ordersByVisit.put(rs.getObject("visit_id", UUID.class), rs.getLong("n")); });
        }
        Map<String, long[]> perAssistant = new LinkedHashMap<>();
        List<AiMatch> matches = new ArrayList<>();
        for (Hit h : hits) {
            AiBots.Bot b = AiBots.byName(h.bot());
            String assistant = b == null ? h.bot() : b.assistant();
            long[] c = perAssistant.computeIfAbsent(assistant, k -> new long[2]);
            c[0]++;
            c[1] += ordersByVisit.getOrDefault(h.visit(), 0L);
            if (matches.size() < 30) {
                matches.add(new AiMatch(h.visitAt(), h.landing(), assistant, h.bot(),
                        Duration.between(h.fetchAt(), h.visitAt()).toMinutes()));
            }
        }
        List<AiProbableRow> probable = perAssistant.entrySet().stream()
                .map(e -> new AiProbableRow(e.getKey(), e.getValue()[0], e.getValue()[1]))
                .sorted(Comparator.comparingLong(AiProbableRow::visits).reversed())
                .toList();

        List<ReferrerRow> referrers = jdbc.query("""
                SELECT channel, COALESCE(referrer_host, '') AS host, COUNT(*) AS n FROM site_visit
                WHERE started_at >= :a AND started_at < :b GROUP BY 1, 2 ORDER BY n DESC, 1, 2 LIMIT 30
                """, p, (rs, i) -> new ReferrerRow(rs.getString("channel"), rs.getString("host"), rs.getLong("n")));

        return new AiReport(from, end, Boolean.TRUE.equals(any), bots, pages, direct == null ? 0 : direct, probable,
                matches, referrers);
    }

    /** AI reads are kept 13 months, like visits. */
    @Scheduled(cron = "0 55 3 * * *", zone = "Africa/Nairobi")
    @Transactional
    public int forgetOldReads() {
        Instant cutoff = Instant.now(clock).atZone(TrafficService.NAIROBI).minusMonths(13).toInstant()
                .truncatedTo(ChronoUnit.DAYS);
        return jdbc.update("DELETE FROM ai_fetch WHERE at < :cut",
                new MapSqlParameterSource("cut", Timestamp.from(cutoff)));
    }
}
