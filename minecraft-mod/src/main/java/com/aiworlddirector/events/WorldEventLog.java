package com.aiworlddirector.events;

import com.google.gson.JsonObject;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicLong;

public final class WorldEventLog {
    private static final int MAX_EVENTS = 200;
    private static final int MAX_TYPE_LENGTH = 64;
    private static final int MAX_DESCRIPTION_LENGTH = 512;
    private static final ConcurrentLinkedDeque<JsonObject> EVENTS = new ConcurrentLinkedDeque<>();
    private static final AtomicLong NEXT_ID = new AtomicLong(1);

    private WorldEventLog() {}

    public static void reset() {
        EVENTS.clear();
        NEXT_ID.set(1);
    }

    public static void add(String type, String description) {
        JsonObject event = new JsonObject();
        String safeType = type == null ? "unknown" : type;
        String safeDescription = description == null ? "" : description;
        event.addProperty("id", NEXT_ID.getAndIncrement());
        event.addProperty("type", safeType.substring(0, Math.min(safeType.length(), MAX_TYPE_LENGTH)));
        event.addProperty("description", safeDescription.substring(0,
                Math.min(safeDescription.length(), MAX_DESCRIPTION_LENGTH)));
        event.addProperty("timestamp", Instant.now().toString());
        EVENTS.addLast(event);
        while (EVENTS.size() > MAX_EVENTS) {
            EVENTS.pollFirst();
        }
    }

    public static List<JsonObject> recent(int limit) {
        int safeLimit = Math.max(1, Math.min(limit, MAX_EVENTS));
        List<JsonObject> all = new ArrayList<>(EVENTS);
        int start = Math.max(0, all.size() - safeLimit);
        List<JsonObject> copy = new ArrayList<>();
        for (JsonObject event : all.subList(start, all.size())) {
            copy.add(event.deepCopy());
        }
        return copy;
    }
}
