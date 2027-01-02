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
package org.traccar.history;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.traccar.api.security.PermissionsService;
import org.traccar.config.Config;
import org.traccar.config.Keys;
import org.traccar.helper.model.AttributeUtil;
import org.traccar.helper.model.PositionUtil;
import org.traccar.model.DailySummary;
import org.traccar.model.Device;
import org.traccar.model.Event;
import org.traccar.model.Position;
import org.traccar.model.Server;
import org.traccar.reports.common.ReportUtils;
import org.traccar.reports.common.TripsConfig;
import org.traccar.reports.model.TripReportItem;
import org.traccar.storage.Storage;
import org.traccar.storage.StorageException;
import org.traccar.storage.query.Columns;
import org.traccar.storage.query.Condition;
import org.traccar.storage.query.Order;
import org.traccar.storage.query.Request;

import jakarta.inject.Inject;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;

/**
 * Keeps one summary row per device per local day and deletes detailed positions and events older than the
 * configured number of days. A day's positions are only deleted once that day has a summary row.
 * <p>
 * Uses the request scoped {@link PermissionsService}, so outside an HTTP request it must be created inside a request
 * scope, as {@link org.traccar.schedule.TaskHistory} does.
 */
public class HistoryManager {

    private static final Logger LOGGER = LoggerFactory.getLogger(HistoryManager.class);

    /** Recent days are calculated again every run, so positions that arrive late are counted. */
    static final int RECALCULATE_DAYS = 3;

    /** Deletes run in slices of this length so a single statement never touches a whole day of data. */
    static final Duration DELETE_SLICE = Duration.ofHours(1);

    /** A new instance is created for every run, so runs are kept apart with a shared lock. */
    private static final Object LOCK = new Object();

    private final Config config;
    private final Storage storage;
    private final ReportUtils reportUtils;
    private final PermissionsService permissionsService;

    @Inject
    public HistoryManager(
            Config config, Storage storage, ReportUtils reportUtils, PermissionsService permissionsService) {
        this.config = config;
        this.storage = storage;
        this.reportUtils = reportUtils;
        this.permissionsService = permissionsService;
    }

    public record Result(int summarizedDays, int deletedDays) {
    }

    public ZoneId getZone() {
        String value = config.getString(Keys.HISTORY_TIMEZONE);
        if (value == null || value.isBlank()) {
            try {
                Server server = permissionsService.getServer();
                value = server != null ? server.getString("timezone") : null;
            } catch (StorageException e) {
                LOGGER.warn("History time zone lookup error", e);
            }
        }
        if (value != null && !value.isBlank()) {
            try {
                return ZoneId.of(value.trim());
            } catch (DateTimeException e) {
                LOGGER.warn("Invalid history time zone {}", value);
            }
        }
        return ZoneId.systemDefault();
    }

    /**
     * Summarizes every device and, when {@code delete} is set and history.days is positive, deletes positions and
     * events from days before the retention window.
     */
    public Result run(boolean delete) {
        ZoneId zone = getZone();
        LocalDate today = LocalDate.now(zone);
        int days = config.getInteger(Keys.HISTORY_DAYS);
        return run(today, zone, delete && days > 0 ? today.minusDays(days) : null);
    }

    /**
     * @param cutoffDay first local day to keep; positions and events before it are deleted. {@code null} deletes
     *                  nothing.
     */
    public Result run(LocalDate today, ZoneId zone, LocalDate cutoffDay) {
        synchronized (LOCK) {
            return runLocked(today, zone, cutoffDay);
        }
    }

    private Result runLocked(LocalDate today, ZoneId zone, LocalDate cutoffDay) {
        int summarized = 0;
        int deleted = 0;
        List<Device> devices;
        try {
            devices = storage.getObjects(Device.class, new Request(new Columns.All()));
        } catch (StorageException e) {
            LOGGER.warn("History device list error", e);
            return new Result(0, 0);
        }
        for (Device device : devices) {
            try {
                summarized += summarize(device, today, zone, cutoffDay);
                if (cutoffDay != null) {
                    deleted += deleteHistory(device, zone, cutoffDay);
                }
            } catch (StorageException | RuntimeException e) {
                LOGGER.warn("History processing error for device {}", device.getId(), e);
            }
        }
        LOGGER.info("History: {} device days summarized, {} device days deleted", summarized, deleted);
        return new Result(summarized, deleted);
    }

    private static Date dayStart(LocalDate day, ZoneId zone) {
        return Date.from(day.atStartOfDay(zone).toInstant());
    }

    private static LocalDate localDay(Date time, ZoneId zone) {
        return time.toInstant().atZone(zone).toLocalDate();
    }

    /**
     * Writes summaries for every day after the device's latest summary up to yesterday, plus the last few days
     * again. Without any summary yet, it starts at the device's oldest position (the one-time backfill). Days without
     * positions are skipped, so a run costs one query per day with data. Safe to run again: rows are updated in
     * place.
     */
    int summarize(Device device, LocalDate today, ZoneId zone, LocalDate cutoffDay) throws StorageException {
        DailySummary latest = storage.getObject(DailySummary.class, new Request(
                new Columns.Include("summaryDay"),
                new Condition.Equals("deviceId", device.getId()),
                new Order("summaryDay", true, 1)));
        LocalDate day;
        if (latest != null) {
            day = LocalDate.parse(latest.getSummaryDay()).plusDays(1);
            LocalDate recalculate = today.minusDays(RECALCULATE_DAYS);
            if (cutoffDay != null && recalculate.isBefore(cutoffDay)) {
                recalculate = cutoffDay;
            }
            if (recalculate.isBefore(day)) {
                day = recalculate;
            }
        } else {
            day = null;
        }

        int count = 0;
        while (true) {
            var conditions = new ArrayList<Condition>();
            conditions.add(new Condition.Equals("deviceId", device.getId()));
            if (day != null) {
                conditions.add(new Condition.Compare("fixTime", ">=", dayStart(day, zone)));
            }
            Position next = storage.getObject(Position.class, new Request(
                    new Columns.Include("fixTime"), Condition.merge(conditions), new Order("fixTime", false, 1)));
            if (next == null) {
                break;
            }
            LocalDate nextDay = localDay(next.getFixTime(), zone);
            if (!nextDay.isBefore(today)) {
                break;
            }
            writeSummary(calculate(device, nextDay, zone));
            count += 1;
            day = nextDay.plusDays(1);
        }
        return count;
    }

    public DailySummary calculate(Device device, LocalDate day, ZoneId zone) throws StorageException {
        Date from = dayStart(day, zone);
        Date end = dayStart(day.plusDays(1), zone);
        Date to = new Date(end.getTime() - 1);

        DailySummary summary = new DailySummary();
        summary.setDeviceId(device.getId());
        summary.setSummaryDay(day.toString());
        summary.setStartTime(from);
        summary.setEndTime(end);

        Position first = null;
        Position last = null;
        int count = 0;
        double maxSpeed = 0;
        try (var positions = PositionUtil.getPositionsStream(storage, device.getId(), from, to, 0, 0)) {
            for (var iterator = positions.iterator(); iterator.hasNext();) {
                Position position = iterator.next();
                if (first == null) {
                    first = position;
                }
                maxSpeed = Math.max(maxSpeed, position.getSpeed());
                last = position;
                count += 1;
            }
        }
        summary.setPositionCount(count);
        summary.setMaxSpeed(maxSpeed);
        if (first == null) {
            return summary;
        }

        // Same rules as the summary report, so a day here matches a daily summary report for that day
        TripsConfig tripsConfig = new TripsConfig(
                new AttributeUtil.StorageProvider(config, storage, permissionsService, device));
        boolean ignoreOdometer = tripsConfig.getIgnoreOdometer();
        summary.setDistance(PositionUtil.calculateDistance(first, last, !ignoreOdometer));
        if (!ignoreOdometer
                && first.getDouble(Position.KEY_ODOMETER) != 0 && last.getDouble(Position.KEY_ODOMETER) != 0) {
            summary.setStartOdometer(first.getDouble(Position.KEY_ODOMETER));
            summary.setEndOdometer(last.getDouble(Position.KEY_ODOMETER));
        } else {
            summary.setStartOdometer(first.getDouble(Position.KEY_TOTAL_DISTANCE));
            summary.setEndOdometer(last.getDouble(Position.KEY_TOTAL_DISTANCE));
        }
        if (first.hasAttribute(Position.KEY_HOURS) && last.hasAttribute(Position.KEY_HOURS)) {
            summary.setEngineHours(Math.max(0, last.getLong(Position.KEY_HOURS) - first.getLong(Position.KEY_HOURS)));
        }

        // Same trip detection as the trips report for a single day
        List<TripReportItem> trips = reportUtils.slowTripsAndStops(device, from, to, TripReportItem.class);
        summary.setTripCount(trips.size());
        summary.setDrivingTime(trips.stream().mapToLong(TripReportItem::getDuration).sum());
        return summary;
    }

    private DailySummary findSummary(long deviceId, String day) throws StorageException {
        return storage.getObject(DailySummary.class, new Request(
                new Columns.Include("id"),
                new Condition.And(
                        new Condition.Equals("deviceId", deviceId),
                        new Condition.Equals("summaryDay", day))));
    }

    void writeSummary(DailySummary summary) throws StorageException {
        DailySummary existing = findSummary(summary.getDeviceId(), summary.getSummaryDay());
        if (existing != null) {
            summary.setId(existing.getId());
            storage.updateObject(summary, new Request(
                    new Columns.Exclude("id"), new Condition.Equals("id", existing.getId())));
        } else {
            summary.setId(storage.addObject(summary, new Request(new Columns.Exclude("id"))));
        }
    }

    private <T> T findFirst(Class<T> clazz, String timeColumn, long deviceId, Date from, Date to)
            throws StorageException {
        return storage.getObject(clazz, new Request(
                new Columns.Include(timeColumn),
                Condition.merge(List.of(
                        new Condition.Equals("deviceId", deviceId),
                        new Condition.Compare(timeColumn, ">=", from),
                        new Condition.Compare(timeColumn, "<", to))),
                new Order(timeColumn, false, 1)));
    }

    /**
     * Deletes positions and events of the device from days before {@code cutoffDay}, one local day at a time. A day
     * that has positions but no summary yet is summarized first. The device's latest and motion positions are kept,
     * and so is every position that a kept event still points to.
     */
    int deleteHistory(Device device, ZoneId zone, LocalDate cutoffDay) throws StorageException {
        Date cutoff = dayStart(cutoffDay, zone);

        Event firstKeptEvent = storage.getObject(Event.class, new Request(
                new Columns.Include("positionId"),
                Condition.merge(List.of(
                        new Condition.Equals("deviceId", device.getId()),
                        new Condition.Compare("eventTime", ">=", cutoff),
                        new Condition.Compare("positionId", ">", 0L))),
                new Order("positionId", false, 1)));
        long referencedFrom = firstKeptEvent != null ? firstKeptEvent.getPositionId() : 0;

        int count = 0;
        Date cursor = new Date(0);
        while (cursor.before(cutoff)) {
            Position position = findFirst(Position.class, "fixTime", device.getId(), cursor, cutoff);
            Event event = findFirst(Event.class, "eventTime", device.getId(), cursor, cutoff);
            if (position == null && event == null) {
                break;
            }
            Date next;
            if (position == null) {
                next = event.getEventTime();
            } else if (event == null) {
                next = position.getFixTime();
            } else {
                next = position.getFixTime().before(event.getEventTime())
                        ? position.getFixTime() : event.getEventTime();
            }
            LocalDate day = localDay(next, zone);
            Date start = dayStart(day, zone);
            Date end = dayStart(day.plusDays(1), zone);
            if (end.after(cutoff)) {
                end = cutoff;
            }

            if (position != null && localDay(position.getFixTime(), zone).equals(day)
                    && findSummary(device.getId(), day.toString()) == null) {
                writeSummary(calculate(device, day, zone));
            }

            Instant sliceStart = start.toInstant();
            while (sliceStart.isBefore(end.toInstant())) {
                Instant sliceEnd = sliceStart.plus(DELETE_SLICE);
                if (sliceEnd.isAfter(end.toInstant())) {
                    sliceEnd = end.toInstant();
                }
                deleteSlice(device, Date.from(sliceStart), Date.from(sliceEnd), referencedFrom);
                sliceStart = sliceEnd;
            }

            count += 1;
            cursor = end;
        }
        return count;
    }

    private void deleteSlice(Device device, Date from, Date to, long referencedFrom) throws StorageException {
        storage.removeObject(Event.class, new Request(Condition.merge(List.of(
                new Condition.Equals("deviceId", device.getId()),
                new Condition.Compare("eventTime", ">=", from),
                new Condition.Compare("eventTime", "<", to)))));

        var conditions = new ArrayList<Condition>();
        conditions.add(new Condition.Equals("deviceId", device.getId()));
        conditions.add(new Condition.Compare("fixTime", ">=", from));
        conditions.add(new Condition.Compare("fixTime", "<", to));
        if (device.getPositionId() > 0) {
            conditions.add(new Condition.Compare("id", "<>", device.getPositionId()));
        }
        if (device.getMotionPositionId() > 0) {
            conditions.add(new Condition.Compare("id", "<>", device.getMotionPositionId()));
        }
        if (referencedFrom > 0) {
            conditions.add(new Condition.Compare("id", "<", referencedFrom));
        }
        storage.removeObject(Position.class, new Request(Condition.merge(conditions)));
    }

}
