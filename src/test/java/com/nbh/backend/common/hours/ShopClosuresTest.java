package com.nbh.backend.common.hours;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;

class ShopClosuresTest {

    private static final String CHRISTMAS = "2026-12-24T18:00:00+03:00|2026-12-28T07:00:00+03:00|Christmas";

    private static ShopClosures at(String spec, String now) {
        return new ShopClosures(spec, Clock.fixed(Instant.parse(now), ZoneOffset.UTC));
    }

    @Test
    void closedFromTheStartUpToButNotAtTheReopening() {
        assertThat(at(CHRISTMAS, "2026-12-24T14:59:59Z").current()).isEmpty();
        assertThat(at(CHRISTMAS, "2026-12-24T15:00:00Z").current()).isPresent();
        assertThat(at(CHRISTMAS, "2026-12-28T03:59:59Z").current()).isPresent();
        assertThat(at(CHRISTMAS, "2026-12-28T04:00:00Z").current()).isEmpty();
    }

    @Test
    void namesTheReasonAndTheReopeningDayInNairobi() {
        ShopClosures.Closure closure = at(CHRISTMAS, "2026-12-26T09:00:00Z").current().orElseThrow();
        assertThat(closure.reason()).isEqualTo("Christmas");
        assertThat(closure.reopenDay()).isEqualTo("Monday 28 December");
    }

    @Test
    void badEntriesAreLeftOutAndTheGoodOnesKept() {
        String spec = "nonsense,x|y|z,2026-12-28T00:00:00Z|2026-12-20T00:00:00Z|Backwards,|||," + CHRISTMAS;
        assertThat(at(spec, "2026-12-26T09:00:00Z").current()).get()
                .extracting(ShopClosures.Closure::reason).isEqualTo("Christmas");
        assertThat(at("", "2026-12-26T09:00:00Z").current()).isEmpty();
    }
}
