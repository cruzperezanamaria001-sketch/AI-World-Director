package com.aiworlddirector.events;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

class WorldEventLogTest {
    @BeforeEach
    void resetLog() {
        WorldEventLog.reset();
    }

    @Test
    void retainsOnlyTheMostRecentTwoHundredEvents() {
        for (int i = 1; i <= 250; i++) {
            WorldEventLog.add("tick", "event-" + i);
        }

        List<JsonObject> recent = WorldEventLog.recent(500);

        assertEquals(200, recent.size());
        assertEquals(51, recent.get(0).get("id").getAsInt());
        assertEquals("event-51", recent.get(0).get("description").getAsString());
        assertEquals(250, recent.get(199).get("id").getAsInt());
    }

    @Test
    void clampsRequestedHistorySize() {
        WorldEventLog.add("one", "first");
        WorldEventLog.add("two", "second");

        assertEquals(1, WorldEventLog.recent(0).size());
        assertEquals(2, WorldEventLog.recent(999).size());
    }

    @Test
    void truncatesUntrustedEventText() {
        WorldEventLog.add("t".repeat(80), "d".repeat(600));

        JsonObject event = WorldEventLog.recent(1).get(0);

        assertEquals(64, event.get("type").getAsString().length());
        assertEquals(512, event.get("description").getAsString().length());
        assertNotEquals("", event.get("timestamp").getAsString());
    }

    @Test
    void callersCannotMutateStoredEvents() {
        WorldEventLog.add("test", "original");
        JsonObject exposed = WorldEventLog.recent(1).get(0);
        exposed.addProperty("description", "tampered");

        assertEquals("original", WorldEventLog.recent(1).get(0).get("description").getAsString());
    }

    @Test
    void resetClearsHistoryAndRestartsEventIds() {
        WorldEventLog.add("before", "old");
        WorldEventLog.reset();
        WorldEventLog.add("after", "new");

        List<JsonObject> recent = WorldEventLog.recent(10);
        assertEquals(1, recent.size());
        assertEquals(1, recent.get(0).get("id").getAsInt());
        assertEquals("new", recent.get(0).get("description").getAsString());
    }
}
