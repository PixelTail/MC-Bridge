package cn.pixeltail.whitelist;

import cn.pixeltail.whitelist.TelemetryStore.Observation;
import cn.pixeltail.whitelist.TelemetryStore.Previous;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;

/**
 * One instance per running bridge. The server thread supplies observations, never performs
 * telemetry file I/O or socket writes. All times on the wire are Unix milliseconds except
 * explicitly named durations. Native play time is a count of game ticks, not wall time.
 */
public final class BridgeTelemetry implements AutoCloseable {
    static final String RELEASE = "0.6.0";
    private static final long STALL_NANOS = TimeUnit.SECONDS.toNanos(30);
    private final String instance = UUID.randomUUID().toString();
    private final LongSupplier nanos;
    private final LongSupplier millis;
    private final long startedAt;
    private final long startedNanos;
    private final TickWindow window = new TickWindow();
    private final TelemetryStore store;
    private final Map<UUID, Observation> players = new ConcurrentHashMap<>();
    private final CountDownLatch ready = new CountDownLatch(1);
    private final ScheduledExecutorService writer = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "PixelTail-Telemetry-Store");
        thread.setDaemon(true);
        return thread;
    });
    private final Thread shutdown = new Thread(this::awaitClose, "PixelTail-Telemetry-Flush");
    private volatile Previous previous = Previous.UNKNOWN;
    // Only the store worker touches pending writes. A successful save for one UUID
    // cannot clear another UUID's failure or a missing instance marker.
    private final Map<UUID, Observation> unsaved = new LinkedHashMap<>();
    private String unsavedExit;
    private volatile boolean storageError;
    private volatile BiConsumer<UUID, JsonObject> history;
    private String identity;
    private List<String> extensions = Collections.emptyList();
    private Consumer<JsonObject> publish;
    private long seq;
    private long progressNanos;
    private boolean paused;
    private boolean stalled;
    private boolean stopping;
    private boolean crashed;
    private boolean closed;

    public BridgeTelemetry(Path dataDir, Path statsDir) {
        this(dataDir, statsDir, System::nanoTime, System::currentTimeMillis);
    }

    BridgeTelemetry(Path dataDir, Path statsDir, LongSupplier nanos, LongSupplier millis) {
        this.nanos = nanos;
        this.millis = millis;
        startedAt = millis.getAsLong();
        startedNanos = progressNanos = nanos.getAsLong();
        store = new TelemetryStore(dataDir, statsDir);
    }

    String instanceId() {
        return instance;
    }

    long nowNanos() {
        return nanos.getAsLong();
    }

    synchronized void start(String server, Consumer<JsonObject> sink, List<String> features) {
        if (closed || identity != null) {
            throw new IllegalStateException("Telemetry is already attached or closed.");
        }
        identity = server;
        extensions = Collections.unmodifiableList(new ArrayList<>(features));
        publish = sink;
        Runtime.getRuntime().addShutdownHook(shutdown);
        writer.execute(() -> {
            try {
                previous = store.previous(identity);
                // A hard kill leaves an unfinished marker, never affirmative evidence of a crash.
                mark("unclean");
            } finally {
                ready.countDown();
            }
        });
        writer.scheduleWithFixedDelay(this::retryStorage, 5, 5, TimeUnit.SECONDS);
    }

    private void mark(String exit) {
        try {
            store.mark(identity, instance, startedAt, exit);
            unsavedExit = null;
        } catch (IOException | RuntimeException failure) {
            unsavedExit = exit;
        }
        storageError = unsavedExit != null || !unsaved.isEmpty();
    }

    private void save(UUID id, Observation current) {
        try {
            Observation merged = current.fill(store.load(identity, id));
            // A previous session's counter must not replace a missing live value.
            players.replace(id, current, new Observation(
                    current.name(), current.ticks(), merged.joined(), merged.left()));
            store.save(identity, id, merged);
            unsaved.remove(id);
        } catch (IOException | RuntimeException failure) {
            unsaved.remove(id);
            unsaved.put(id, current);
        }
        storageError = unsavedExit != null || !unsaved.isEmpty();
    }

    private void retryStorage() {
        if (unsavedExit != null) {
            mark(unsavedExit);
        }
        // Move persistent failures to the tail. Avoid an unbounded burst on recovery.
        for (UUID id : unsaved.keySet().stream().limit(16).collect(Collectors.toList())) {
            save(id, unsaved.get(id));
        }
    }

    /** Only a connection worker waits for initial disk evidence. */
    boolean awaitReady() {
        try {
            return ready.await(2, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** Read under the same lock used to publish events when a client subscribes. */
    synchronized long cursor() {
        return seq;
    }

    synchronized boolean ending() {
        return stopping || crashed || closed;
    }

    /** Optional loader-specific, read-only lookup, called off the server thread. */
    public void history(BiConsumer<UUID, JsonObject> source) {
        history = source;
    }

    public synchronized void tick() {
        if (closed || stopping || crashed) {
            return;
        }
        paused = false;
        progressNanos = nanos.getAsLong();
        window.tick(progressNanos);
        resume();
    }

    /** A server-thread pulse during an intentional empty-world pause is still progress. */
    public synchronized void paused(boolean value) {
        if (closed || stopping || crashed || (!value && !paused)) {
            return;
        }
        if (value && !paused) {
            window.reset();
        }
        paused = value;
        progressNanos = nanos.getAsLong();
        resume();
    }

    private void resume() {
        if (stalled) {
            stalled = false;
            serverEvent("resumed");
        }
    }

    synchronized void checkProgress() {
        if (!closed && !stopping && !crashed && !stalled && nanos.getAsLong() - progressNanos >= STALL_NANOS) {
            paused = false;
            stalled = true;
            serverEvent("stalled");
        }
    }

    public void join(UUID id, String name, long playTicks) {
        observe(id, name, playTicks, true);
    }

    public void leave(UUID id, String name, long playTicks) {
        observe(id, name, playTicks, false);
    }

    private synchronized void observe(UUID id, String name, long ticks, boolean join) {
        if (closed || crashed || identity == null) {
            return;
        }
        long now = millis.getAsLong();
        Observation old = players.getOrDefault(id, Observation.NONE);
        Observation current = new Observation(name, ticks >= 0 ? ticks : null,
                join ? Long.valueOf(now) : old.joined(), join ? old.left() : Long.valueOf(now));
        players.put(id, current);
        JsonObject event = event("player_event", join ? "join" : "leave", now);
        JsonObject player = new JsonObject();
        current.put(player, id);
        event.add("player", player);
        publish.accept(event);
        writer.execute(() -> save(id, current));
    }

    /** Enrich the loader's roster row. Never manufacture a login from a roster refresh. */
    public void onlineRow(JsonObject row, UUID id, long playTicks) {
        Observation known = players.getOrDefault(id, Observation.NONE);
        row.addProperty("play_ticks", playTicks >= 0 ? Long.valueOf(playTicks) : null);
        if (known.joined() != null || !row.has("last_join_ms")) {
            row.addProperty("last_join_ms", known.joined());
        }
        row.addProperty("last_leave_ms", known.left());
    }

    /** Capture the native counters and event cursor together on the server thread. */
    JsonObject captureStats(List<UUID> ids, JsonArray online) {
        Map<String, JsonObject> roster = new HashMap<>();
        for (JsonElement element : online) {
            JsonObject row = element.getAsJsonObject();
            roster.put(row.get("uuid").getAsString(), row);
        }
        JsonArray rows = new JsonArray();
        for (UUID id : ids) {
            JsonObject row = new JsonObject();
            players.getOrDefault(id, Observation.NONE).put(row, id);
            JsonObject live = roster.get(id.toString());
            // Only a fresh native roster value takes precedence over the world
            // file. Preserve the captured event value as an I/O failure fallback.
            row.addProperty("_live_ticks", live != null && live.has("play_ticks")
                    && !live.get("play_ticks").isJsonNull());
            if (live != null) {
                for (String key : Arrays.asList("name", "play_ticks", "first_join_ms", "last_join_ms", "last_leave_ms",
                        "last_seen_ms")) {
                    if (live.has(key) && !live.get(key).isJsonNull()) {
                        row.add(key, live.get(key));
                    }
                }
            }
            rows.add(row);
        }
        JsonObject result = new JsonObject();
        result.add("players", rows);
        describe(result);
        return result;
    }

    /** Finish a bounded, UUID-only query on the connection worker after the roster snapshot. */
    void completeStats(JsonObject result) {
        for (JsonElement element : result.getAsJsonArray("players")) {
            JsonObject row = element.getAsJsonObject();
            UUID id = UUID.fromString(row.get("uuid").getAsString());
            Observation saved = store.load(identity, id);
            if (!row.remove("_live_ticks").getAsBoolean()) {
                Long ticks = store.playTicks(id);
                if (ticks != null) {
                    row.addProperty("play_ticks", ticks);
                } else if (row.get("play_ticks").isJsonNull()) {
                    row.addProperty("play_ticks", saved.ticks());
                }
            }
            if (row.get("name").isJsonNull()) {
                row.addProperty("name", saved.name());
            }
            if (row.get("last_join_ms").isJsonNull()) {
                row.addProperty("last_join_ms", saved.joined());
            }
            if (row.get("last_leave_ms").isJsonNull()) {
                row.addProperty("last_leave_ms", saved.left());
            }
            BiConsumer<UUID, JsonObject> reader = history;
            if (reader != null) {
                try {
                    reader.accept(id, row);
                } catch (RuntimeException unavailable) {
                    // Incomplete loader data must not discard the other players' counters.
                }
            }
        }
    }

    private JsonObject event(String type, String action, long now) {
        JsonObject row = new JsonObject();
        row.addProperty("type", type);
        row.addProperty("action", action);
        row.addProperty("at_ms", now);
        ++seq;
        describe(row);
        return row;
    }

    synchronized JsonObject bindingEvent(UUID id, String name, String action) {
        JsonObject row = event("binding_request", action, millis.getAsLong());
        row.addProperty("uuid", id.toString());
        row.addProperty("name", name);
        return row;
    }

    private void serverEvent(String action) {
        if (publish != null) {
            publish.accept(event("server_event", action, millis.getAsLong()));
        }
    }

    synchronized void describe(JsonObject row) {
        row.addProperty("protocol", 2);
        row.addProperty("bridge_version", 2);
        row.addProperty("bridge_release", RELEASE);
        row.addProperty("server_identity", identity);
        row.addProperty("instance_id", instance);
        row.addProperty("started_at_ms", startedAt);
        row.addProperty("previous_instance_id", previous.id());
        row.addProperty("previous_exit", previous.exit());
        row.addProperty("seq", seq);
        row.addProperty("tick_stalled", stalled);
        row.addProperty("tick_paused", paused);
        row.addProperty("telemetry_storage_error", storageError);
        long now = nanos.getAsLong();
        row.addProperty("uptime_seconds", TimeUnit.NANOSECONDS.toSeconds(now - startedNanos));
        window.describe(row, now);
        JsonArray capabilities = new JsonArray();
        extensions.forEach(feature -> capabilities.add(new JsonPrimitive(feature)));
        row.add("capabilities", capabilities);
    }

    public synchronized void stopping() {
        if (!closed && !stopping && !crashed) {
            stopping = true;
            serverEvent("stopping");
        }
    }

    /** Called only on affirmative evidence from the loader, never a transport timeout. */
    public synchronized void crash() {
        if (!closed && !crashed) {
            crashed = true;
            serverEvent("crash");
            if (identity != null) {
                writer.execute(() -> mark("crash"));
            }
        }
    }

    @Override
    public void close() {
        finish(true);
    }

    synchronized void finish(boolean clean) {
        if (closed) {
            return;
        }
        if (clean) {
            stopping();
        }
        closed = true;
        if (identity != null) {
            writer.execute(() -> {
                retryStorage();
                if (clean && !crashed) {
                    mark("clean");
                }
                try {
                    Runtime.getRuntime().removeShutdownHook(shutdown);
                } catch (IllegalStateException exiting) {
                    // The VM is already draining shutdown hooks.
                }
            });
        }
        writer.shutdown();
    }

    void awaitClose() {
        try {
            writer.awaitTermination(2, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
