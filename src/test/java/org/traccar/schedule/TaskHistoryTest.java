package org.traccar.schedule;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.ZoneId;
import java.time.ZonedDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;

public class TaskHistoryTest {

    private static final ZoneId ZONE = ZoneId.of("Africa/Casablanca");

    @Test
    public void testDelayUntilNightlyRun() {
        var evening = ZonedDateTime.of(2026, 12, 26, 22, 0, 0, 0, ZONE);
        assertEquals(Duration.ofHours(5).toMillis(), TaskHistory.delayUntil(evening, 3));

        var early = ZonedDateTime.of(2026, 12, 26, 1, 30, 0, 0, ZONE);
        assertEquals(Duration.ofMinutes(90).toMillis(), TaskHistory.delayUntil(early, 3));

        var exact = ZonedDateTime.of(2026, 12, 26, 3, 0, 0, 0, ZONE);
        assertEquals(Duration.ofHours(24).toMillis(), TaskHistory.delayUntil(exact, 3));
    }

}
