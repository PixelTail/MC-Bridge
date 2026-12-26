package cn.pixeltail.whitelist.bukkit;

import com.google.gson.JsonObject;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * The whitelist mutation is already verified. An entity scheduler accepting a
 * task does not prove that the same session was kicked. A cancelled/expired
 * task keeps the verified removal and reports no confirmed kick.
 */
final class KickEvidence {
    final Object player;
    final CompletableFuture<JsonObject> receipt = new CompletableFuture<>();
    private final JsonObject result;
    private final long until;
    private boolean started, accepted;

    KickEvidence(Object player, JsonObject result, long now) {
        this.player = player;
        this.result = result;
        until = now + TimeUnit.SECONDS.toNanos(3);
    }

    synchronized boolean begin(long now) {
        if (started || receipt.isDone() || now - until >= 0) return false;
        started = true;
        return true;
    }

    synchronized void event(Object target, boolean cancelled) {
        if (target != player || !started || receipt.isDone()) return;
        if (cancelled) finish(false);
        else accepted = true;
    }

    synchronized void quit(Object target) {
        if (target == player && started && accepted) finish(true);
    }

    synchronized void returned(boolean offline) {
        if (started && offline) finish(true);
    }

    synchronized void expire(long now) {
        if (now - until >= 0) finish(false);
    }

    synchronized void reject() { finish(false); }

    private void finish(boolean kicked) {
        if (receipt.isDone()) return;
        result.addProperty("kicked_online", kicked);
        if (kicked) result.addProperty("detail", "Verified removal and disconnect of the same online session.");
        receipt.complete(result);
    }
}
