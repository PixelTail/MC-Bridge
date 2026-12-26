package cn.pixeltail.whitelist;

import com.google.gson.JsonObject;
import java.util.ArrayDeque;
import java.util.concurrent.TimeUnit;

/** Event times in (now - 60s, now]. The first tick establishes the start of observation. */
final class TickWindow {
    private static final long WINDOW = TimeUnit.SECONDS.toNanos(60);
    private final ArrayDeque<Long> completed = new ArrayDeque<>();
    private long first;
    private boolean started;

    void reset() {
        completed.clear();
        started = false;
    }

    void tick(long now) {
        if (!started) {
            first = now;
            started = true;
            return;
        }
        expire(now);
        completed.addLast(now);
    }

    private void expire(long now) {
        while (!completed.isEmpty() && now - completed.peekFirst() >= WINDOW) {
            completed.removeFirst();
        }
    }

    void describe(JsonObject out, long now) {
        expire(now);
        long elapsed = started ? Math.min(now - first, WINDOW) : 0;
        double seconds = elapsed / 1_000_000_000.0;
        // Do not extrapolate a sub-second burst, estimate TPS from MSPT, or omit stalled time.
        Double tps = seconds >= 1.0 ? Math.round(completed.size() * 100.0 / seconds) / 100.0 : null;
        out.addProperty("tps_sample_seconds", seconds);
        out.addProperty("tps_1m", tps);
        out.addProperty("tps", tps);
    }
}
