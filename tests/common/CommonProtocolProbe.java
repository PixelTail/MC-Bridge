package cn.pixeltail.whitelist;

import cn.pixeltail.whitelist.WhitelistHttp.ClaimState;
import cn.pixeltail.whitelist.WhitelistHttp.ClaimTarget;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Game-independent adapter used only by protocol_test.py. A newly created directory
 * represents a single server with one synthetic, initially manual entry.
 */
public final class CommonProtocolProbe implements WhitelistHttp.Backend {
    private final Path enabled;
    private final ManagedStore owners;
    private final UUID id;
    private final String name;
    private final String expectedCode;
    private final Object player = new Object();
    private final Object entry = new Object();
    private int sent;

    private CommonProtocolProbe(Path dir, UUID id, String name, String expectedCode) throws IOException {
        this.enabled = dir.resolve("enabled");
        this.owners = new ManagedStore(dir.resolve("owners.json"));
        this.owners.loadAndMigrate(null);
        this.id = id;
        this.name = name;
        this.expectedCode = expectedCode;
    }

    private static void verifyThread() {
        if (!"fixture-game".equals(Thread.currentThread().getName())) {
            throw new AssertionError("Off-thread native operation");
        }
    }

    @Override public String version() { return "protocol-fixture"; }
    @Override public boolean whitelistEnabled() { return Files.exists(enabled); }
    @Override public boolean supportsWhitelistEnable() { return true; }
    @Override public boolean supportsWhitelistConvert() { return true; }
    @Override public boolean supportsWhitelistRelease() { return true; }
    @Override public boolean supportsWhitelistApply() { return false; }
    @Override public boolean supportsCommands() { return false; }

    @Override
    public JsonObject apply(WhitelistHttp.Change change) {
        throw new AssertionError("Ordinary writes are disabled");
    }

    @Override
    public JsonArray entries() {
        verifyThread();
        JsonObject row = new JsonObject();
        row.addProperty("uuid", id.toString());
        row.addProperty("name", name);
        row.addProperty("managed", owners.isManaged(id));
        JsonArray rows = new JsonArray();
        rows.add(row);
        return rows;
    }

    @Override public JsonArray previewEntries() { return entries(); }

    @Override
    public JsonObject status() {
        JsonObject info = WhitelistHttp.Backend.super.status();
        info.add("players", entries());
        info.addProperty("online_count", 1);
        info.addProperty("fixture_sent", sent);
        return info;
    }

    @Override
    public boolean enableWhitelist() throws IOException {
        verifyThread();
        Files.createFile(enabled);
        return true;
    }

    @Override
    public ClaimTarget claimTarget(UUID requested, String current) throws IOException {
        verifyThread();
        return whitelistEnabled() && id.equals(requested) && name.equals(current)
                && owners.verifiedOwner(id) == null ? new ClaimTarget(player, entry) : null;
    }

    @Override
    public void promptClaim(ClaimTarget target, String message) throws IOException {
        verifyThread();
        if (target.entry() != entry || target.player() != player
                || !message.contains("@机器人 /mc 认领 " + expectedCode + " ")) {
            throw new IOException("Private prompt did not match the current recipient");
        }
        sent++;
    }

    @Override
    public boolean convertClaim(UUID requested, String current, String owner, ClaimTarget target) throws IOException {
        ClaimTarget live = claimTarget(requested, current);
        if (live == null || target.player() != live.player() || target.entry() != live.entry()) {
            return false;
        }
        owners.claim(id, owner);
        return true;
    }

    @Override
    public ClaimState checkClaim(UUID requested, String current, String owner) throws IOException {
        verifyThread();
        if (!id.equals(requested)) return ClaimState.MISSING;
        if (!name.equals(current)) return ClaimState.CHANGED;
        String actual = owners.verifiedOwner(id);
        if (actual == null) return ClaimState.MANUAL;
        return actual.equals(owner) ? ClaimState.OWNED : ClaimState.OTHER;
    }

    @Override
    public boolean releaseClaim(UUID requested, String current, String owner) throws IOException {
        if (checkClaim(requested, current, owner) != ClaimState.OWNED) return false;
        owners.releaseClaim(id, owner);
        return true;
    }

    public static void main(String[] args) throws Exception {
        Path dir = Paths.get(args[0]);
        BufferedReader control = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        String token = control.readLine();
        CommonProtocolProbe backend = new CommonProtocolProbe(
                dir, UUID.fromString(args[3]), args[4], control.readLine());
        BridgeTelemetry telemetry = new BridgeTelemetry(dir.resolve("telemetry"), null);
        ExecutorService game = Executors.newSingleThreadExecutor(job -> new Thread(job, "fixture-game"));
        try (WhitelistHttp bridge = new WhitelistHttp("127.0.0.1", Integer.parseInt(args[1]), args[2],
                token, false, CommandPolicy.defaults(), game, backend, telemetry)) {
            long startup = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
            while (!telemetry.awaitReady()) {
                if (System.nanoTime() - startup >= 0) throw new IOException("Telemetry startup timed out");
            }
            Files.createFile(dir.resolve("ready"));
            control.readLine();
        } finally {
            telemetry.awaitClose();
            game.shutdownNow();
        }
    }
}
