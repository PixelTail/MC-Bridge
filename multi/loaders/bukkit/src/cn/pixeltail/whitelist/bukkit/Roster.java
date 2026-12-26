package cn.pixeltail.whitelist.bukkit;

import cn.pixeltail.whitelist.BridgeTelemetry;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;
import org.bukkit.Server;
import org.bukkit.Statistic;
import org.bukkit.entity.Player;

/** Raw Player getters are only called on the owning region (or ordinary Bukkit primary thread). */
final class Roster {
    static final class Online {
        final Player player;
        final UUID id;
        final String name;
        final long ticks, observed, ping, first, joined, seen;
        Online(Player player) {
            this.player = player;
            id = player.getUniqueId();
            name = player.getName();
            ticks = ticks(player);
            observed = System.nanoTime();
            ping = number(PING, player);
            first = player.getFirstPlayed();
            joined = number(LOGIN, player);
            seen = number(SEEN, player);
        }
        boolean fresh() { return System.nanoTime() - observed < TimeUnit.SECONDS.toNanos(15); }
    }

    private static final Statistic PLAY = playTime();
    private static final Method PING = optional(Player.class, "getPing");
    private static final Method LOGIN = optional(Player.class, "getLastLogin");
    private static final Method SEEN = optional(Player.class, "getLastSeen");
    private static final Method ROSTER = optional(Server.class, "getOnlinePlayers");
    private final ConcurrentMap<UUID,Online> online = new ConcurrentHashMap<>();
    private final BukkitThreads threads;
    private final Server server;
    private final BridgeTelemetry telemetry;
    private volatile boolean closed;

    Roster(Server server, BukkitThreads threads, BridgeTelemetry telemetry) {
        this.server = server;
        this.threads = threads;
        this.telemetry = telemetry;
    }

    private static Statistic playTime() {
        for (String field : new String[]{"PLAY_ONE_MINUTE", "PLAY_ONE_TICK"}) try {
            return (Statistic) Statistic.class.getField(field).get(null);
        } catch (ReflectiveOperationException | LinkageError absent) {
            // Historical enum names refer to the same native tick count.
        }
        return null;
    }

    private static long ticks(Player player) {
        if (PLAY != null) try { return Math.max(-1, player.getStatistic(PLAY)); }
        catch (RuntimeException | LinkageError unavailable) { /* unknown, never fabricate zero */ }
        return -1;
    }

    static Method optional(Class<?> type, String name) {
        try { return type.getMethod(name); }
        catch (NoSuchMethodException | LinkageError absent) { return null; }
    }

    private static long number(Method getter, Player player) {
        if (getter == null) return -1;
        try { return ((Number) getter.invoke(player)).longValue(); }
        catch (ReflectiveOperationException | RuntimeException unknown) { return -1; }
    }

    void join(Player player, boolean event) {
        if (closed || (!event && !player.isOnline())) return;
        Online sample = new Online(player);
        online.compute(sample.id, (id, previous) -> {
            if (closed) return null;
            if (!event && previous != null && previous.player != player) return previous;
            if (event && (previous == null || previous.player != player)) telemetry.join(id, sample.name, sample.ticks);
            return sample;
        });
    }

    void leave(Player player) {
        UUID id = player.getUniqueId();
        online.computeIfPresent(id, (key, current) -> {
            if (current.player != player) return current;
            if (!closed) telemetry.leave(id, current.name, ticks(player));
            return null;
        });
    }

    @SuppressWarnings("unchecked")
    private Collection<Player> connected() {
        try {
            Object players = ROSTER.invoke(server);
            return players instanceof Player[] ? Arrays.asList((Player[]) players)
                    : new ArrayList<>((Collection<Player>) players);
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Cannot read online roster", error);
        }
    }

    /** Called on the global region. Player identity comparisons never invoke equals(). */
    void sample() {
        if (!closed && threads.folia) {
            for (Player player : connected()) threads.entity(player, () -> join(player, false), () -> {});
        }
    }

    Online cached(UUID id) {
        Online sample = online.get(id);
        return sample != null && sample.fresh() && !closed ? sample : null;
    }

    Online current(UUID id) {
        if (closed) return null;
        if (!threads.folia) {
            Player player = server.getPlayer(id);
            if (player == null || !player.isOnline() || !id.equals(player.getUniqueId())) return null;
            join(player, false);
        }
        Online sample = cached(id);
        if (sample != null) for (Player player : connected()) if (player == sample.player) return sample;
        return null;
    }

    /** Take a complete global roster or explicitly mark it partial during region handoffs. */
    void append(JsonObject state) {
        Collection<Player> players = connected();
        java.util.IdentityHashMap<Player,Online> snapshots = new java.util.IdentityHashMap<>();
        if (threads.folia) {
            for (Online onlinePlayer : online.values()) if (onlinePlayer.fresh()) snapshots.put(onlinePlayer.player, onlinePlayer);
        }
        JsonArray rows = new JsonArray();
        Set<UUID> seen = new HashSet<>();
        for (Player player : players) {
            Online sample = threads.folia ? snapshots.get(player) : new Online(player);
            if (sample == null || !seen.add(sample.id)) continue;
            JsonObject row = new JsonObject();
            row.addProperty("uuid", sample.id.toString());
            row.addProperty("name", sample.name);
            if (sample.ping >= 0) row.addProperty("ping_ms", sample.ping);
            telemetry.onlineRow(row, sample.id, sample.ticks);
            PlayerHistory.merge(row, sample.first, sample.joined, sample.seen);
            rows.add(row);
        }
        state.add("players", rows);
        state.addProperty("online_count", players.size());
        state.addProperty("max_players", server.getMaxPlayers());
        state.addProperty("roster_complete", players.size() == rows.size());
    }

    void close() {
        closed = true;
        online.clear();
    }
}
