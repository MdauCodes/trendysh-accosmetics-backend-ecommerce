package com.nbh.backend.common.hours;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * The times the shops are closed while orders stay open, from {@code app.shop-closures}: comma-separated
 * {@code from|until|reason} entries, each time with its offset. A bad entry is logged and left out.
 */
@Slf4j
@Component
public class ShopClosures {

    private static final DateTimeFormatter DAY =
            DateTimeFormatter.ofPattern("EEEE d MMMM", Locale.ENGLISH).withZone(ZoneId.of("Africa/Nairobi"));

    /** Closed from {@code from} (included) until {@code until} (not included). */
    public record Closure(Instant from, Instant until, String reason) {
        /** "Monday 28 December". */
        public String reopenDay() {
            return DAY.format(until);
        }
    }

    private final List<Closure> closures;
    private final Clock clock;

    public ShopClosures(@Value("${app.shop-closures:}") String spec, Clock clock) {
        this.closures = parse(spec);
        this.clock = clock;
    }

    public Optional<Closure> current() {
        Instant now = Instant.now(clock);
        return closures.stream().filter(c -> !now.isBefore(c.from()) && now.isBefore(c.until())).findFirst();
    }

    private static List<Closure> parse(String spec) {
        List<Closure> parsed = new ArrayList<>();
        for (String entry : spec.split(",")) {
            if (entry.isBlank()) {
                continue;
            }
            try {
                String[] parts = entry.split("\\|");
                if (parts.length != 3 || parts[2].isBlank()) {
                    log.warn("Ignoring shop closure \"{}\": expected from|until|reason", entry);
                    continue;
                }
                Instant from = OffsetDateTime.parse(parts[0].trim()).toInstant();
                Instant until = OffsetDateTime.parse(parts[1].trim()).toInstant();
                if (!until.isAfter(from)) {
                    log.warn("Ignoring shop closure \"{}\": it ends before it starts", entry);
                    continue;
                }
                parsed.add(new Closure(from, until, parts[2].trim()));
            } catch (DateTimeParseException e) {
                log.warn("Ignoring shop closure \"{}\": {}", entry, e.getMessage());
            }
        }
        return List.copyOf(parsed);
    }
}
