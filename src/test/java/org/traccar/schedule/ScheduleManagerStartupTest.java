package org.traccar.schedule;

import com.google.inject.Guice;
import com.google.inject.Injector;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.traccar.MainModule;
import org.traccar.model.DailySummary;
import org.traccar.model.Device;
import org.traccar.model.Position;
import org.traccar.storage.DatabaseModule;
import org.traccar.storage.Storage;
import org.traccar.storage.query.Columns;
import org.traccar.storage.query.Request;
import org.traccar.web.WebModule;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Date;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Builds the server's real injector, as Main does, so tasks that need request scoped services outside a request
 * fail here instead of stopping the server on start.
 */
public class ScheduleManagerStartupTest {

    @TempDir
    private Path directory;

    private Injector injector;
    private ScheduleManager scheduleManager;

    @BeforeEach
    public void init() throws Exception {
        Path configFile = directory.resolve("traccar.xml");
        Files.writeString(configFile, """
                <?xml version='1.0' encoding='UTF-8'?>
                <!DOCTYPE properties SYSTEM 'http://java.sun.com/dtd/properties.dtd'>
                <properties>
                    <entry key='database.driver'>org.h2.Driver</entry>
                    <entry key='database.url'>jdbc:h2:mem:%s;DB_CLOSE_DELAY=-1</entry>
                    <entry key='database.user'>sa</entry>
                    <entry key='database.password'></entry>
                    <entry key='database.changelog'>%s</entry>
                    <entry key='history.timezone'>Africa/Casablanca</entry>
                    <entry key='history.days'>180</entry>
                    <entry key='logger.console'>true</entry>
                </properties>
                """.formatted(UUID.randomUUID(), new File("schema/changelog-master.xml").getAbsolutePath()));
        injector = Guice.createInjector(
                new MainModule(configFile.toString()), new DatabaseModule(), new WebModule());
    }

    @AfterEach
    public void stop() {
        if (scheduleManager != null) {
            scheduleManager.stop();
        }
    }

    @Test
    public void testScheduleManagerStarts() {
        scheduleManager = injector.getInstance(ScheduleManager.class);
        assertDoesNotThrow(() -> scheduleManager.start());
    }

    @Test
    public void testHistoryTaskRunsOutsideRequest() throws Exception {
        var storage = injector.getInstance(Storage.class);
        var device = new Device();
        device.setName("Taxi");
        device.setUniqueId("123456789012345");
        device.setId(storage.addObject(device, new Request(new Columns.Exclude("id"))));
        var position = new Position();
        position.setProtocol("teltonika");
        position.setDeviceId(device.getId());
        position.setTime(new Date(System.currentTimeMillis() - 3 * 86400000L));
        position.setValid(true);
        storage.addObject(position, new Request(new Columns.Exclude("id")));

        var task = injector.getInstance(TaskHistory.class);
        assertDoesNotThrow(task::run);

        assertEquals(1, storage.getObjects(DailySummary.class, new Request(new Columns.All())).size());
        assertEquals(1, storage.getObjects(Position.class, new Request(new Columns.All())).size());
    }

}
