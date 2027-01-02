package org.traccar.history;

import com.fasterxml.jackson.databind.ObjectMapper;
import liquibase.Contexts;
import liquibase.Liquibase;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.DirectoryResourceAccessor;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.traccar.api.security.PermissionsService;
import org.traccar.config.Config;
import org.traccar.model.DailySummary;
import org.traccar.model.Device;
import org.traccar.model.Event;
import org.traccar.model.Position;
import org.traccar.model.Server;
import org.traccar.reports.common.ReportUtils;
import org.traccar.reports.model.TripReportItem;
import org.traccar.storage.DatabaseStorage;
import org.traccar.storage.Storage;
import org.traccar.storage.query.Columns;
import org.traccar.storage.query.Condition;
import org.traccar.storage.query.Order;
import org.traccar.storage.query.Request;

import java.io.File;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class HistoryManagerTest {

    private static final ZoneId ZONE = ZoneId.of("Africa/Casablanca");
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 26);

    private Storage storage;
    private HistoryManager historyManager;
    private Device device;

    @BeforeEach
    public void init() throws Exception {
        var dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        try (var connection = dataSource.getConnection();
                var resources = new DirectoryResourceAccessor(new File("."))) {
            var database = DatabaseFactory.getInstance()
                    .findCorrectDatabaseImplementation(new JdbcConnection(connection));
            try (var liquibase = new Liquibase("schema/changelog-master.xml", resources, database)) {
                liquibase.update(new Contexts());
            }
        }
        var config = new Config();
        storage = new DatabaseStorage(config, dataSource, new ObjectMapper());

        var permissionsService = mock(PermissionsService.class);
        when(permissionsService.getServer()).thenReturn(new Server());
        var reportUtils = mock(ReportUtils.class);
        // One 30 minute trip for every day that has positions
        when(reportUtils.slowTripsAndStops(any(), any(), any(), eq(TripReportItem.class))).thenAnswer(invocation -> {
            var trip = new TripReportItem();
            trip.setDuration(30 * 60 * 1000L);
            return List.of(trip);
        });
        historyManager = new HistoryManager(config, storage, reportUtils, permissionsService);

        device = new Device();
        device.setName("Taxi");
        device.setUniqueId("123456789012345");
        device.setId(storage.addObject(device, new Request(new Columns.Exclude("id"))));
    }

    private static Date time(LocalDate day, int hour, int minute) {
        return Date.from(LocalDateTime.of(day, java.time.LocalTime.of(hour, minute)).atZone(ZONE).toInstant());
    }

    private long addPosition(Date time, double totalDistance, double speed) throws Exception {
        var position = new Position();
        position.setProtocol("teltonika");
        position.setDeviceId(device.getId());
        position.setTime(time);
        position.setValid(true);
        position.setSpeed(speed);
        position.set(Position.KEY_TOTAL_DISTANCE, totalDistance);
        position.set(Position.KEY_HOURS, totalDistance * 10);
        position.setId(storage.addObject(position, new Request(new Columns.Exclude("id"))));
        return position.getId();
    }

    private long addEvent(Date time, long positionId) throws Exception {
        var event = new Event(Event.TYPE_IGNITION_ON, device.getId());
        event.setEventTime(time);
        event.setPositionId(positionId);
        return storage.addObject(event, new Request(new Columns.Exclude("id")));
    }

    /** Adds positions on the given day, 300 km apart from the first to the last. */
    private void addDay(LocalDate day, double startDistance) throws Exception {
        addPosition(time(day, 0, 30), startDistance, 0);
        addPosition(time(day, 12, 0), startDistance + 150000, 60);
        addPosition(time(day, 23, 30), startDistance + 300000, 10);
    }

    private List<DailySummary> summaries() throws Exception {
        return storage.getObjects(DailySummary.class, new Request(
                new Columns.All(), new Condition.Equals("deviceId", device.getId()), new Order("summaryDay")));
    }

    private List<Position> positions() throws Exception {
        return storage.getObjects(Position.class, new Request(
                new Columns.All(), new Condition.Equals("deviceId", device.getId()), new Order("fixTime")));
    }

    @Test
    public void testCalculateDay() throws Exception {
        LocalDate day = TODAY.minusDays(1);
        addDay(day, 1000);
        addPosition(time(day.minusDays(1), 23, 59), 500, 0);
        addPosition(time(TODAY, 0, 0), 999999, 0);

        var summary = historyManager.calculate(device, day, ZONE);

        assertEquals("2026-12-25", summary.getSummaryDay());
        assertEquals(time(day, 0, 0), summary.getStartTime());
        assertEquals(time(TODAY, 0, 0), summary.getEndTime());
        assertEquals(300000, summary.getDistance(), 0.1);
        assertEquals(3, summary.getPositionCount());
        assertEquals(60, summary.getMaxSpeed(), 0.1);
        assertEquals(1, summary.getTripCount());
        assertEquals(30 * 60 * 1000L, summary.getDrivingTime());
        assertEquals(3000000, summary.getEngineHours());
        assertEquals(1000, summary.getStartOdometer(), 0.1);
        assertEquals(301000, summary.getEndOdometer(), 0.1);
    }

    @Test
    public void testBackfillIsIdempotent() throws Exception {
        addDay(TODAY.minusDays(40), 0);
        addDay(TODAY.minusDays(10), 300000);
        addDay(TODAY.minusDays(1), 600000);
        addDay(TODAY, 900000);

        var first = historyManager.run(TODAY, ZONE, null);
        assertEquals(3, first.summarizedDays());
        assertEquals(0, first.deletedDays());

        var rows = summaries();
        assertEquals(List.of("2026-11-16", "2026-12-16", "2026-12-25"),
                rows.stream().map(DailySummary::getSummaryDay).toList());
        rows.forEach(row -> assertEquals(300000, row.getDistance(), 0.1));

        // Second run only recalculates the latest days and never duplicates a row
        historyManager.run(TODAY, ZONE, null);
        historyManager.run(TODAY, ZONE, null);
        assertEquals(3, summaries().size());
        assertEquals(12, positions().size());

        // A late position for yesterday is picked up by the next run
        addPosition(time(TODAY.minusDays(1), 23, 45), 1000000, 0);
        historyManager.run(TODAY, ZONE, null);
        var yesterday = summaries().get(2);
        assertEquals(400000, yesterday.getDistance(), 0.1);
        assertEquals(4, yesterday.getPositionCount());
        assertEquals(3, summaries().size());
    }

    @Test
    public void testDeletionKeepsSummariesAndProtectedPositions() throws Exception {
        LocalDate old = TODAY.minusDays(200);
        LocalDate recent = TODAY.minusDays(20);
        addDay(old, 0);
        addDay(recent, 300000);
        addEvent(time(old, 12, 0), positions().get(1).getId());
        long eventPosition = addPosition(time(old.plusDays(1), 10, 0), 300000, 0);
        // An event inside the kept period still points to an old position
        addEvent(time(recent, 8, 0), eventPosition);

        // The device's latest position is an old one, as for a taxi parked for months
        long latest = positions().get(0).getId();
        device.setPositionId(latest);
        storage.updateObject(device, new Request(
                new Columns.Include("positionId"), new Condition.Equals("id", device.getId())));

        var result = historyManager.run(TODAY, ZONE, TODAY.minusDays(180));

        assertEquals(3, result.summarizedDays());
        assertEquals(2, result.deletedDays());

        var remaining = positions().stream().map(Position::getId).collect(Collectors.toSet());
        assertTrue(remaining.contains(latest));
        assertTrue(remaining.contains(eventPosition));
        assertEquals(5, remaining.size());
        assertTrue(positions().stream().noneMatch(
                position -> position.getId() != latest && position.getId() != eventPosition
                        && position.getFixTime().before(time(TODAY.minusDays(180), 0, 0))));

        var events = storage.getObjects(Event.class, new Request(new Columns.All()));
        assertEquals(1, events.size());
        assertEquals(eventPosition, events.get(0).getPositionId());

        var rows = summaries();
        assertEquals(3, rows.size());
        assertEquals(old.toString(), rows.get(0).getSummaryDay());
        assertEquals(300000, rows.get(0).getDistance(), 0.1);

        // Running again deletes nothing more and keeps every summary
        var second = historyManager.run(TODAY, ZONE, TODAY.minusDays(180));
        assertEquals(3, summaries().size());
        assertEquals(5, positions().size());
        assertEquals(300000, summaries().get(0).getDistance(), 0.1);
        assertEquals(0, second.summarizedDays());
    }

    @Test
    public void testDaySummarizedBeforeDeletion() throws Exception {
        LocalDate old = TODAY.minusDays(300);
        addDay(old, 0);
        addDay(TODAY.minusDays(1), 300000);

        // Simulate a summary already written for a later day, so the backfill would not reach the old day
        var later = historyManager.calculate(device, TODAY.minusDays(1), ZONE);
        historyManager.writeSummary(later);

        int deleted = historyManager.deleteHistory(device, ZONE, TODAY.minusDays(180));
        assertEquals(1, deleted);

        var rows = summaries();
        assertEquals(2, rows.size());
        assertEquals(old.toString(), rows.get(0).getSummaryDay());
        assertEquals(300000, rows.get(0).getDistance(), 0.1);
        assertEquals(3, positions().size());
    }

    @Test
    public void testNothingDeletedWithoutRetention() throws Exception {
        addDay(TODAY.minusDays(400), 0);
        addEvent(time(TODAY.minusDays(400), 1, 0), 0);
        var result = historyManager.run(TODAY, ZONE, null);
        assertEquals(1, result.summarizedDays());
        assertEquals(3, positions().size());
        assertFalse(storage.getObjects(Event.class, new Request(new Columns.All())).isEmpty());
        assertNotNull(summaries().get(0).getStartTime());
    }

}
