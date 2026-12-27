package cn.pixeltail.whitelist;

import cn.pixeltail.whitelist.WhitelistHttp.Backend;
import cn.pixeltail.whitelist.WsFrames.Frame;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** One player request may reach multiple authenticated peers. Only one reply can win. */
final class BindingRequests {
    private static final int MAX_PENDING = 512;
    private static final long LIFETIME = TimeUnit.SECONDS.toNanos(30);
    private static final long COOLDOWN = TimeUnit.SECONDS.toNanos(3);
    private static final String PREFIX = "[PixelTail] 绑定状态：";
    private static final String HELP = "[PixelTail] 绑定帮助：输入 /qqbind 获取本服认领码，"
            + "输入 /qqbind status 查询状态。只在指定 QQ 群向机器人提交认领码，请勿转发。";
    private static final String OFFLINE = PREFIX + "服务暂不可用，请稍后再试。";
    private final Backend backend;
    private final BridgeTelemetry telemetry;
    private final Map<UUID, Pending> pending = new ConcurrentHashMap<>();
    private final Map<UUID, Long> cooldowns = new ConcurrentHashMap<>();

    private static final class Pending {
        final long deadline;
        final String name, action;
        final WeakReference<Object> player;
        final Consumer<String> reply;
        final Map<WsSession, String> peers = new ConcurrentHashMap<>();

        Pending(long deadline, String name, String action, Object player, Consumer<String> reply) {
            this.deadline = deadline;
            this.name = name;
            this.action = action;
            this.player = new WeakReference<>(player);
            this.reply = reply;
        }
    }

    BindingRequests(Backend backend, BridgeTelemetry telemetry) {
        this.backend = backend;
        this.telemetry = telemetry;
    }

    static String nonce() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    private static void send(Consumer<String> reply, String text) {
        try { reply.accept(text); }
        catch (RuntimeException ignored) { /* A retired player connection cannot receive a fallback. */ }
    }

    private synchronized boolean admit(UUID id, long now) {
        Long until = cooldowns.get(id);
        if ((until != null && now - until < 0) || cooldowns.size() >= MAX_PENDING * 4) return false;
        cooldowns.put(id, now + COOLDOWN);
        return true;
    }

    void request(UUID id, String name, Object player, String action, Consumer<String> reply,
            Executor game, Set<WsSession> clients) {
        if (reply == null || player == null || id == null || name == null || !name.matches("[A-Za-z0-9_]{1,16}")) return;
        if (!"code".equals(action) && !"status".equals(action)) {
            send(reply, HELP);
            return;
        }
        if (telemetry == null || telemetry.ending() || clients.isEmpty()) {
            send(reply, OFFLINE);
            return;
        }
        long now = telemetry.nowNanos();
        if (!admit(id, now)) {
            send(reply, PREFIX + "操作太快，请稍后再试。");
            return;
        }
        Pending next = new Pending(now + LIFETIME, name, action, player, reply);
        try {
            game.execute(() -> {
                try {
                    if (!backend.supportsBindingCommand() || backend.bindingPlayer(id, name) != player
                            || !publish(id, next, clients)) send(reply, OFFLINE);
                } catch (IOException | RuntimeException failed) {
                    pending.remove(id, next);
                    send(reply, OFFLINE);
                }
            });
        } catch (RuntimeException busy) { send(reply, OFFLINE); }
    }

    private boolean publish(UUID id, Pending request, Set<WsSession> clients) {
        // Share the telemetry cursor lock with session subscriptions and join/leave events.
        synchronized (telemetry) {
            if (telemetry.ending() || telemetry.nowNanos() - request.deadline >= 0
                    || pending.size() >= MAX_PENDING) return false;
            for (WsSession session : clients) {
                if (session.canReceive()) request.peers.put(session, nonce());
            }
            if (request.peers.isEmpty()) return false;
            pending.put(id, request);
            JsonObject event = telemetry.bindingEvent(id, request.name, request.action);
            request.peers.forEach((session, requestId) -> {
                event.addProperty("request_id", requestId);
                session.push(Frame.text(event.toString().getBytes(StandardCharsets.UTF_8)));
            });
            if (request.peers.keySet().stream().anyMatch(WsSession::canReceive)) return true;
            pending.remove(id, request);
            return false;
        }
    }

    private Pending take(UUID id, String name, WsSession client, String key, boolean forCode) throws IOException {
        Pending request = pending.get(id);
        if (request == null || !request.name.equals(name) || !key.equals(request.peers.get(client))
                || (forCode && !"code".equals(request.action)) || !backend.supportsBindingCommand()) return null;
        Object player = request.player.get();
        if (player == null || player != backend.bindingPlayer(id, name)
                || telemetry.nowNanos() - request.deadline >= 0 || !client.canReceive()) return null;
        return pending.remove(id, request) ? request : null;
    }

    boolean authorize(UUID id, String name, WsSession client, String key, Object player) throws IOException {
        Pending request = take(id, name, client, key, true);
        return request != null && request.player.get() == player;
    }

    boolean reply(UUID id, String name, WsSession client, String key, String message) throws IOException {
        Pending request = take(id, name, client, key, false);
        if (request == null) return false;
        request.reply.accept(PREFIX + message);
        return true;
    }

    void disconnect(WsSession client) {
        pending.forEach((id, request) -> {
            request.peers.remove(client);
            if (request.peers.isEmpty() && pending.remove(id, request) && !telemetry.ending()) {
                send(request.reply, OFFLINE);
            }
        });
    }

    void playerChanged(UUID id) { pending.remove(id); }

    void expire(long now) {
        cooldowns.forEach((id, until) -> {
            if (now - until >= 0) cooldowns.remove(id, until);
        });
        pending.forEach((id, request) -> {
            if (now - request.deadline >= 0 && pending.remove(id, request)) send(request.reply, OFFLINE);
        });
    }
}
