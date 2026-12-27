package cn.pixeltail.whitelist;

import cn.pixeltail.whitelist.WhitelistHttp.ClaimState;
import cn.pixeltail.whitelist.WhitelistHttp.ClaimTarget;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** Loopback-only synthetic adapter. Control and receipts never display credentials or message contents. */
public final class BindingProtocolProbe implements WhitelistHttp.Backend {
    private final ExecutorService game = Executors.newSingleThreadExecutor(job -> new Thread(job, "binding-game"));
    private final ExecutorService entity = Executors.newSingleThreadExecutor(job -> new Thread(job, "binding-entity"));
    private final UUID id;
    private final String name;
    private final String code;
    private volatile long now = TimeUnit.SECONDS.toNanos(1);
    private volatile Object player = new Object();
    private volatile Object entry = new Object();
    private volatile boolean enabled = true, op, command = true;
    private volatile String mode = "normal";
    private volatile String last = "none";
    private volatile Runnable deferred;
    private volatile int notices, codes;
    private int converted, removed, released;
    private String owner;
    private BridgeTelemetry telemetry;
    private WhitelistHttp bridge;

    private BindingProtocolProbe(String uuid, String name, String code) {
        this.id = UUID.fromString(uuid);
        this.name = name;
        this.code = code;
    }

    private static void onGame() {
        if (!"binding-game".equals(Thread.currentThread().getName())) throw new AssertionError("Off-thread action");
    }

    @Override public String version() { return "synthetic"; }
    @Override public boolean supportsBindingCommand() { return command; }
    @Override public boolean supportsWhitelistConvert() { return true; }
    @Override public boolean supportsWhitelistRelease() { return true; }
    @Override public boolean whitelistEnabled() { onGame(); return enabled; }
    @Override public boolean bindingExempt(ClaimTarget target) {
        onGame();
        if ("op-unknown".equals(mode)) throw new IllegalStateException("No authority evidence");
        return op || target.player() != player;
    }
    @Override public Object bindingPlayer(UUID uuid, String label) {
        onGame();
        return id.equals(uuid) && name.equals(label) ? player : null;
    }

    @Override public JsonArray entries() {
        onGame();
        return new JsonArray();
    }

    @Override public ClaimTarget claimTarget(UUID uuid, String label) {
        onGame();
        return !enabled || owner != null || entry == null || player == null || bindingPlayer(uuid, label) != player
                ? null : new ClaimTarget(player, entry);
    }

    @Override public boolean promptTargetCurrent(UUID uuid, String label, ClaimTarget target) {
        if (!"binding-entity".equals(Thread.currentThread().getName())) throw new AssertionError("Wrong entity thread");
        return id.equals(uuid) && name.equals(label) && player == target.player() && entry == target.entry() && enabled;
    }

    @Override public CompletionStage<Boolean> promptClaimAsync(ClaimTarget target, String text, BooleanSupplier active) {
        onGame();
        if ("delayed".equals(mode)) {
            CompletableFuture<Boolean> reply = new CompletableFuture<>();
            deferred = () -> {
                boolean allowed = active.getAsBoolean();
                if (allowed) notices++;
                reply.complete(allowed);
            };
            return reply;
        }
        return CompletableFuture.supplyAsync(() -> {
            if ("drop".equals(mode)) return false;
            if ("broken".equals(mode)) throw new IllegalStateException(text);
            if ("replaced".equals(mode)) entry = new Object();
            if (!active.getAsBoolean()) return false;
            if (text.contains(code)) {
                if (!text.contains("@机器人 /mc 认领 " + code + " ")) throw new AssertionError("Unexpected code prompt");
                codes++;
                last = "code-sent";
            } else {
                if (!text.startsWith("[PixelTail] 绑定提醒：") || !text.contains("/qqbind")
                        || !text.contains("QQ 群") || !text.contains("/mc 认领")) throw new AssertionError("Notice text");
                notices++;
                last = text.contains("移除本服白名单")
                        ? (text.contains("剩余 2 分钟") ? "two-minutes" : "countdown") : "reminder";
            }
            return true;
        }, entity);
    }

    @Override public boolean convertClaim(UUID uuid, String label, String token, ClaimTarget target) throws IOException {
        onGame();
        if (target.player() != player || target.entry() != entry || claimTarget(uuid, label) == null) return false;
        owner = token;
        converted++;
        if ("late-op".equals(mode)) op = true;
        if ("partial".equals(mode)) throw new IOException("Partial ownership write");
        return true;
    }

    @Override public ClaimState checkClaim(UUID uuid, String label, String token) {
        onGame();
        if (!id.equals(uuid) || !name.equals(label)) return ClaimState.CHANGED;
        if (entry == null) return ClaimState.MISSING;
        if (owner == null) return ClaimState.MANUAL;
        return owner.equals(token) ? ClaimState.OWNED : ClaimState.OTHER;
    }

    @Override public boolean releaseClaim(UUID uuid, String label, String token) {
        onGame();
        if (checkClaim(uuid, label, token) != ClaimState.OWNED) throw new AssertionError("Unexpected release target");
        owner = null;
        released++;
        return true;
    }

    @Override public JsonObject apply(WhitelistHttp.Change change) { throw new AssertionError("Expected applyAsync"); }

    @Override public CompletionStage<JsonObject> applyAsync(WhitelistHttp.Change change, BooleanSupplier active) {
        onGame();
        if (!active.getAsBoolean() || change.present() || change.adopt() || op
                || checkClaim(change.uuid(), change.name(), change.owner()) != ClaimState.OWNED) {
            throw new AssertionError("Unsafe removal");
        }
        if ("fail".equals(mode)) return CompletableFuture.completedFuture(
                WhitelistHttp.result("error", true, false, false, id, name, false, "Not removed"));
        if ("foreign".equals(mode)) {
            owner = "unrelated-synthetic-owner";
            throw new IllegalStateException("Owner changed");
        }
        entry = null;
        owner = null;
        removed++;
        return CompletableFuture.supplyAsync(() -> WhitelistHttp.result("absent", false, true, false,
                id, null, !"no-kick".equals(mode), "Verified absent"), entity);
    }

    /** A synchronous control request followed by a game-queue barrier. */
    private String control(String input) throws Exception {
        String reply = game.submit(() -> {
            if (input.startsWith("+")) {
                synchronized (telemetry) {
                    now += TimeUnit.SECONDS.toNanos(Integer.parseInt(input.substring(1)));
                    telemetry.tick();
                }
            } else if (input.startsWith("mode ")) mode = input.substring(5);
            else if ("resume".equals(input)) {
                entity.submit(deferred).get(2, TimeUnit.SECONDS);
                deferred = null;
            }
            else if ("entry".equals(input)) entry = new Object();
            else if ("rejoin".equals(input)) player = new Object();
            else if ("offline".equals(input)) player = null;
            else if ("op".equals(input)) op = !op;
            else if ("enabled".equals(input)) enabled = !enabled;
            else if ("command".equals(input)) command = !command;
            else if ("summary".equals(input)) return last + " " + codes + " " + notices + " " + converted
                    + " " + removed + " " + released + " " + (owner == null ? "free" : "owned");
            else {
                Object current = player;
                bridge.requestBinding(id, name, current, input, message -> {
                    if (message.contains(code)) throw new AssertionError("Private code reached ordinary replies");
                    if (current != player) return;
                    if (message.startsWith("[PixelTail] 绑定帮助：")) last = "help";
                    else if (message.startsWith("[PixelTail] 绑定状态：")) last = "status";
                    else throw new AssertionError("Unexpected response");
                });
            }
            return "ok";
        }).get(5, TimeUnit.SECONDS);
        game.submit(() -> {}).get(5, TimeUnit.SECONDS);
        return reply;
    }

    public static void main(String[] args) throws Exception {
        Properties overrides = new Properties();
        overrides.setProperty("allow_commands", "qqbind, pixeltailwhitelist:qqbind");
        overrides.setProperty("allow_dangerous_commands", "qqbind, pixeltailwhitelist:qqbind");
        CommandPolicy policy = CommandPolicy.fromProperties(overrides);
        if (policy.evaluate("qqbind").allowed() || policy.evaluate("/PixelTailWhitelist:qqbind status").allowed()) {
            throw new AssertionError("Remote player command");
        }
        BufferedReader input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        String token = input.readLine();
        BindingProtocolProbe adapter = new BindingProtocolProbe(args[3], args[4], input.readLine());
        adapter.telemetry = new BridgeTelemetry(Paths.get(args[0], "activity"), null, () -> adapter.now, System::currentTimeMillis);
        try (WhitelistHttp endpoint = new WhitelistHttp("127.0.0.1", Integer.parseInt(args[1]), args[2], token,
                false, policy, adapter.game, adapter, adapter.telemetry)) {
            adapter.bridge = endpoint;
            if (!adapter.telemetry.awaitReady()) throw new AssertionError("Telemetry unavailable");
            System.out.println("ready");
            String line;
            while ((line = input.readLine()) != null && !"stop".equals(line)) {
                System.out.println(adapter.control(line));
            }
        } finally {
            adapter.entity.shutdownNow();
            adapter.game.shutdownNow();
            adapter.telemetry.awaitClose();
        }
    }
}
