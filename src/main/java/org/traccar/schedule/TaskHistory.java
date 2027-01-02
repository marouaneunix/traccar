/*
 * Copyright 2026 Traccar contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.traccar.schedule;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.traccar.config.Config;
import org.traccar.config.Keys;
import org.traccar.history.HistoryManager;

import jakarta.inject.Inject;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Shortly after start, fills the daily summaries for every past day that has none (the first start fills all
 * history). Every night at history.hour, summarizes the previous days and deletes positions and events older than
 * history.days.
 */
public class TaskHistory extends SingleScheduleTask {

    private static final Logger LOGGER = LoggerFactory.getLogger(TaskHistory.class);

    private static final long STARTUP_DELAY_MINUTES = 2;

    private final Config config;
    private final HistoryManager historyManager;

    @Inject
    public TaskHistory(Config config, HistoryManager historyManager) {
        this.config = config;
        this.historyManager = historyManager;
    }

    @Override
    public void schedule(ScheduledExecutorService executor) {
        executor.schedule(() -> safeRun(false), STARTUP_DELAY_MINUTES, TimeUnit.MINUTES);
        scheduleNight(executor);
    }

    static long delayUntil(ZonedDateTime now, int hour) {
        ZonedDateTime next = now.truncatedTo(ChronoUnit.DAYS).withHour(hour);
        if (!next.isAfter(now)) {
            next = now.truncatedTo(ChronoUnit.DAYS).plusDays(1).withHour(hour);
        }
        return Duration.between(now, next).toMillis();
    }

    private void scheduleNight(ScheduledExecutorService executor) {
        int hour = Math.max(0, Math.min(23, config.getInteger(Keys.HISTORY_HOUR)));
        long delay = delayUntil(ZonedDateTime.now(historyManager.getZone()), hour);
        try {
            executor.schedule(() -> {
                run();
                scheduleNight(executor);
            }, delay, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException e) {
            LOGGER.debug("History task not scheduled, executor stopped");
        }
    }

    private void safeRun(boolean delete) {
        try {
            historyManager.run(delete);
        } catch (RuntimeException e) {
            LOGGER.warn("History task error", e);
        }
    }

    @Override
    public void run() {
        safeRun(true);
    }

}
