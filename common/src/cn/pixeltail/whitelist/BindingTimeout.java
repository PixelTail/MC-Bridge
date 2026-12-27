package cn.pixeltail.whitelist;

import cn.pixeltail.whitelist.WhitelistHttp.Backend;
import cn.pixeltail.whitelist.WhitelistHttp.Change;
import cn.pixeltail.whitelist.WhitelistHttp.ClaimState;
import cn.pixeltail.whitelist.WhitelistHttp.ClaimTarget;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/**
 * AstrBot owns opt-in, cumulative online time and deletion authorization. The bridge
 * never initiates a timeout. A delivered countdown supplies a second, session-local
 * lower bound on when the same authenticated connection may request removal.
 */
final class BindingTimeout {
    private static final int MAX_ENTRIES = 16384;
    private static final Set<String> REASONS = new HashSet<>(Arrays.asList("disabled", "unlisted", "bound",
            "protected", "unavailable", "cooldown", "pending", "eligible", "unknown"));

    /** Stable only for the exact native object. A logout does not replace a whitelist entry. */
    private static final class Entry {
        final String key = BindingRequests.nonce();
        final WeakReference<Object> original;
        Entry(Object entry) { original = new WeakReference<>(entry); }
    }

    private static final class Guard {
        final String key = BindingRequests.nonce();
        final WsSession client;
        final Entry entry;
        final WeakReference<Object> player;
        final long earliest;
        // A reminder without a timer revokes the credential. Retain its earliest
        // deadline so toggling reminders cannot shorten the same login's grant.
        volatile boolean armed = true;

        Guard(WsSession client, Entry entry, Object player, long earliest) {
            this.client = client;
            this.entry = entry;
            this.player = new WeakReference<>(player);
            this.earliest = earliest;
        }

        boolean matches(WsSession ws, Entry current, ClaimTarget target) {
            return client == ws && entry == current && player.get() == target.player()
                    && entry.original.get() == target.entry();
        }
    }

    private final Backend backend;
    private final BridgeTelemetry telemetry;
    private final BindingRequests requests;
    private final Map<UUID, Entry> entries = new ConcurrentHashMap<>();
    private final Map<UUID, Guard> guards = new ConcurrentHashMap<>();
    private final Map<UUID, Attempt> notices = new ConcurrentHashMap<>();

    BindingTimeout(Backend backend, BridgeTelemetry telemetry, BindingRequests requests) {
        this.backend = backend;
        this.telemetry = telemetry;
        this.requests = requests;
    }

    static boolean validReason(String reason) { return REASONS.contains(reason); }

    private static String remaining(int seconds) {
        return "剩余 " + ((seconds + 59) / 60) + " 分钟。";
    }

    private static String responseText(JsonObject params) {
        String body;
        switch (params.get("reason").getAsString()) {
            case "disabled": return "本服未开放认领，请联系管理员。";
            case "unlisted": return "没有可认领的本服手工记录，请在关联 QQ 群申请。";
            case "bound": return "该账号已绑定。请在 QQ 群查询本服资格。";
            case "protected": return "该条目由服主管理，无需自行认领。";
            case "unavailable": return "服务暂不可用，请稍后再试。";
            case "cooldown": return "取码过于频繁，请稍后重试。";
            case "pending": body = "正在核验，请稍后查询。"; break;
            case "eligible": body = "可输入 /qqbind 获取认领码。"; break;
            default: return "目前无法确认绑定情况，请联系管理员。";
        }
        return params.has("remaining_seconds") ? body + remaining(params.get("remaining_seconds").getAsInt()) : body;
    }

    private static String noticeText(JsonObject params, int seconds) {
        String group = params.has("group_hint") ? "「" + params.get("group_hint").getAsString() + "」" : "已关联的 ";
        String message = "[PixelTail] 绑定提醒：输入 /qqbind 获取认领码，再到" + group
                + "QQ 群发送 @机器人 /mc 认领 <认领码>。请勿转发。";
        return seconds < 0 ? message : message + remaining(seconds)
                + "累计在线时间到期仍未绑定，将移除本服白名单并尝试断开本次连接。";
    }

    void playerChanged(UUID id) {
        guards.remove(id);
        notices.remove(id);
    }

    void disconnect(WsSession client) {
        guards.forEach((id, value) -> {
            if (value.client == client) guards.remove(id, value);
        });
        notices.forEach((id, value) -> {
            if (value.client == client) notices.remove(id, value);
        });
    }

    void clean() {
        entries.forEach((id, entry) -> {
            if (entry.original.get() == null) entries.remove(id, entry);
        });
        guards.forEach((id, guard) -> {
            if (guard.player.get() == null || guard.entry.original.get() == null) guards.remove(id, guard);
        });
    }

    private boolean exempt(ClaimTarget target) {
        try { return backend.bindingExempt(target); }
        catch (RuntimeException | LinkageError unavailable) { return true; }
    }

    private JsonObject result(JsonObject params, boolean ok, String state) {
        JsonObject row = new JsonObject();
        row.addProperty("instance_id", telemetry.instanceId());
        row.addProperty("uuid", params.get("uuid").getAsString());
        row.addProperty("name", params.get("name").getAsString());
        row.addProperty("ok", ok);
        row.addProperty("verified", ok);
        row.addProperty("state", state);
        return row;
    }

    JsonObject failed(JsonObject params, String error) {
        JsonObject row = result(params, false, "exempt".equals(error) ? "exempt" : "error");
        row.addProperty("error_code", error);
        row.addProperty("retryable", false);
        return row;
    }

    void start(String method, JsonObject params, WsSession client, BooleanSupplier active,
            Predicate<String> consumeLease, Executor game, CompletableFuture<JsonObject> receipt) {
        Attempt attempt = new Attempt(params, client, active, game, receipt);
        try {
            if (!active.getAsBoolean()) {
                attempt.fail("unavailable");
            } else if (!backend.supportsBindingCommand()) {
                playerChanged(attempt.id);
                requests.playerChanged(attempt.id);
                attempt.fail("unavailable");
            } else if ("whitelist.bind_reply".equals(method)) {
                if (requests.reply(attempt.id, attempt.name, client, params.get("request_id").getAsString(),
                        responseText(params))) {
                    receipt.complete(result(params, true, "replied"));
                } else attempt.fail("invalid_request_id");
            } else if ("whitelist.bind_notice".equals(method)) {
                attempt.notice();
            } else if ("whitelist.bind_expire".equals(method)) {
                attempt.remove(consumeLease);
            } else attempt.fail("unsupported");
        } catch (IOException | RuntimeException | LinkageError failure) {
            attempt.fail("unavailable");
        }
    }

    /** Native reads and writes happen only on the server thread. Deferred callbacks enqueue a fresh check. */
    private final class Attempt {
        final JsonObject params;
        final UUID id;
        final String name;
        final WsSession client;
        final BooleanSupplier active;
        final Executor game;
        final CompletableFuture<JsonObject> receipt;

        Attempt(JsonObject params, WsSession client, BooleanSupplier active, Executor game,
                CompletableFuture<JsonObject> receipt) {
            this.params = params;
            this.id = UUID.fromString(params.get("uuid").getAsString());
            this.name = params.get("name").getAsString();
            this.client = client;
            this.active = active;
            this.game = game;
            this.receipt = receipt;
        }

        void fail(String error) { receipt.complete(failed(params, error)); }

        private ClaimTarget target() throws IOException {
            if (!backend.whitelistEnabled()) return null;
            ClaimTarget live = backend.claimTarget(id, name);
            return live != null && live.entry() != null && live.player() != null
                    && live.player() == backend.bindingPlayer(id, name) ? live : null;
        }

        private void finishOnGameThread(Runnable task) {
            if (!active.getAsBoolean()) { fail("unknown"); return; }
            try {
                game.execute(() -> {
                    try {
                        if (active.getAsBoolean() && backend.supportsBindingCommand()) task.run();
                        else fail("unknown");
                    } catch (RuntimeException | LinkageError failure) { fail("unknown"); }
                });
            } catch (RuntimeException rejected) { fail("unknown"); }
        }

        private void sendReceipt(Entry entry, Guard guard, String state) {
            JsonObject row = result(params, true, state);
            row.addProperty("entry_id", entry.key);
            if (guard != null) row.addProperty("guard", guard.key);
            receipt.complete(row);
        }

        private boolean maySend(ClaimTarget target) {
            if (!active.getAsBoolean() || notices.get(id) != this) return false;
            try {
                return backend.promptTargetCurrent(id, name, target) && active.getAsBoolean()
                        && notices.get(id) == this;
            } catch (IOException | RuntimeException unavailable) { return false; }
        }

        void notice() throws IOException {
            int seconds = params.get("remaining_seconds").getAsInt();
            boolean probe = params.has("probe") && params.get("probe").getAsBoolean();
            ClaimTarget live = target();
            if (live == null) { playerChanged(id); fail("ineligible"); return; }
            Entry entry = entries.get(id);
            if (entry == null || entry.original.get() != live.entry()) {
                if (entry == null && entries.size() >= MAX_ENTRIES) { fail("rate_limited"); return; }
                playerChanged(id);
                entry = new Entry(live.entry());
                entries.put(id, entry);
            }
            if (params.has("entry_id") && !entry.key.equals(params.get("entry_id").getAsString())) {
                fail("changed");
                return;
            }
            Guard prior = guards.get(id);
            if (seconds >= 0 && exempt(live)) {
                if (prior != null) prior.armed = false;
                fail("exempt");
                return;
            }
            if (probe) {
                sendReceipt(entry, prior != null && prior.armed && prior.matches(client, entry, live)
                        ? prior : null, "checked");
                return;
            }
            if (prior != null && prior.client != client && prior.client.canReceive()) {
                fail("changed");
                return;
            }
            if (notices.putIfAbsent(id, this) != null) { fail("rate_limited"); return; }
            receipt.whenComplete((row, error) -> notices.remove(id, this));
            if (seconds < 0 && prior != null) prior.armed = false;
            Entry captured = entry;
            CompletionStage<Boolean> sent = backend.promptClaimAsync(live, noticeText(params, seconds),
                    () -> maySend(live));
            sent.whenComplete((delivered, error) -> {
                if (error != null || !Boolean.TRUE.equals(delivered)) { fail("unknown"); return; }
                finishOnGameThread(() -> {
                    try {
                        ClaimTarget fresh = target();
                        if (notices.get(id) != this || entries.get(id) != captured || fresh == null
                                || fresh.player() != live.player() || fresh.entry() != live.entry()) {
                            fail("changed");
                            return;
                        }
                        Guard guard = guards.get(id);
                        if (guard != null && !guard.matches(client, captured, fresh)) guard = null;
                        if (seconds >= 0 && exempt(fresh)) {
                            if (guard != null) guard.armed = false;
                            fail("exempt");
                            return;
                        }
                        // The roster and privilege checks can themselves outlast the delivery deadline.
                        if (!active.getAsBoolean() || notices.get(id) != this) {
                            fail("unknown");
                            return;
                        }
                        // Zero is a final reminder, never permission to create an immediately usable guard.
                        if (seconds > 0 && (guard == null || !guard.armed)) {
                            long earliest = telemetry.nowNanos() + TimeUnit.SECONDS.toNanos(seconds);
                            if (guard != null && guard.earliest - earliest > 0) earliest = guard.earliest;
                            guard = new Guard(client, captured, live.player(), earliest);
                            guards.put(id, guard);
                        }
                        sendReceipt(captured, seconds >= 0 && guard != null && guard.armed ? guard : null, "notified");
                    } catch (IOException errorReading) { fail("unknown"); }
                });
            });
        }

        private void compensate(String owner) {
            try {
                if (backend.checkClaim(id, name, owner) == ClaimState.OWNED) backend.releaseClaim(id, name, owner);
            } catch (IOException | RuntimeException | LinkageError unavailable) {
                // No replay and no removal without exact, verified evidence of this temporary ownership.
            }
        }

        void remove(Predicate<String> consumeLease) throws IOException {
            Guard guard = guards.get(id);
            if (guard == null || !guard.armed || guard.client != client
                    || !guard.key.equals(params.get("guard").getAsString())) {
                fail("expired_guard");
                return;
            }
            ClaimTarget live = target();
            if (live == null || !guard.matches(client, entries.get(id), live)) {
                guards.remove(id, guard);
                fail("changed");
                return;
            }
            if (!guard.entry.key.equals(params.get("entry_id").getAsString())) { fail("changed"); return; }
            if (exempt(live)) { guard.armed = false; fail("exempt"); return; }
            if (telemetry.nowNanos() - guard.earliest < 0) { fail("too_early"); return; }
            String owner = BindingRequests.nonce();
            if (backend.checkClaim(id, name, owner) != ClaimState.MANUAL) { fail("changed"); return; }
            if (!active.getAsBoolean() || !consumeLease.test(params.get("lease_id").getAsString())) {
                fail("expired_lease");
                return;
            }
            if (!guards.remove(id, guard)) { fail("expired_guard"); return; }
            try {
                if (!backend.convertClaim(id, name, owner, live)
                        || backend.checkClaim(id, name, owner) != ClaimState.OWNED
                        || !backend.whitelistEnabled() || backend.bindingPlayer(id, name) != live.player()
                        || exempt(live) || !active.getAsBoolean()) {
                    compensate(owner);
                    fail("unknown");
                    return;
                }
                // applyAsync must mutate synchronously. Only disconnect evidence may arrive later.
                CompletionStage<JsonObject> stage = backend.applyAsync(new Change(id, name, false, owner, false), active);
                if (backend.checkClaim(id, name, owner) != ClaimState.MISSING) {
                    compensate(owner);
                    fail("unknown");
                    return;
                }
                stage.whenComplete((answer, error) -> {
                    if (error != null || !confirmed(answer)) { fail("unknown"); return; }
                    finishOnGameThread(() -> {
                        try {
                            if (backend.checkClaim(id, name, owner) != ClaimState.MISSING) { fail("unknown"); return; }
                            JsonObject row = result(params, true, "removed");
                            row.addProperty("kicked_online", answer.get("kicked_online").getAsBoolean());
                            receipt.complete(row);
                        } catch (IOException unavailable) { fail("unknown"); }
                    });
                });
            } catch (IOException | RuntimeException | LinkageError uncertain) {
                compensate(owner);
                fail("unknown");
            }
        }

        private boolean confirmed(JsonObject answer) {
            try {
                return answer != null && "absent".equals(answer.get("state").getAsString())
                        && id.toString().equals(answer.get("uuid").getAsString())
                        && answer.getAsJsonPrimitive("verified").isBoolean() && answer.get("verified").getAsBoolean()
                        && answer.getAsJsonPrimitive("kicked_online").isBoolean();
            } catch (RuntimeException malformed) { return false; }
        }
    }
}
