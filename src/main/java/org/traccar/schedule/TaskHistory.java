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

import com.google.inject.Injector;
import com.google.inject.servlet.RequestScoper;
import com.google.inject.servlet.ServletScopes;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.traccar.config.Config;
import org.traccar.config.Keys;
import org.traccar.history.HistoryManager;

import jakarta.inject.Inject;
import java.time.Duration;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * Shortly after start, fills the daily summaries for every past day that has none (the first start fills all
 * history). Every night at history.hour, summarizes the previous days and deletes positions and events older than
 * history.days.
 */
public class TaskHistory extends SingleScheduleTask {

    private static final Logger LOGGER = LoggerFactory.getLogger(TaskHistory.class);

    private static final long STARTUP_DELAY_MINUTES = 2;

    private final Config config;
    private final Injector injector;

    @Inject
    public TaskHistory(Config config, Injector injector) {
        this.config = config;
        this.injector = injector;
    }

    /**
     * HistoryManager depends on the request scoped PermissionsService (through ReportUtils), so it is created inside
     * a request scope for each use, like TaskReports does. Injecting it directly stops the server on start.
     */
    private <T> T withHistoryManager(Function<HistoryManager, T> action) {
        RequestScoper scope = ServletScopes.scopeRequest(Map.of());
        try (RequestScoper.CloseableScope ignored = scope.open()) {
            return action.apply(injector.getInstance(HistoryManager.class));
        }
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
        ZoneId zone;
        try {
            zone = withHistoryManager(HistoryManager::getZone);
        } catch (RuntimeException e) {
            LOGGER.warn("History time zone error", e);
            zone = ZoneId.systemDefault();
        }
        long delay = delayUntil(ZonedDateTime.now(zone), hour);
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
            withHistoryManager(historyManager -> historyManager.run(delete));
        } catch (RuntimeException e) {
            LOGGER.warn("History task error", e);
        }
    }

    @Override
    public void run() {
        safeRun(true);
    }

}
