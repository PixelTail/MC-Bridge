package cn.pixeltail.whitelist.bukkit;

import cn.pixeltail.whitelist.ManagedStore;
import com.google.gson.JsonObject;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.zip.GZIPOutputStream;

/** Synthetic data only. No plugin host is launched and no Bukkit replacement classes are packaged. */
public final class BukkitChecks {
    private static int checks;
    private static final UUID ID = UUID.fromString("00000000-0000-0000-0000-000000000011");
    private static final UUID SECOND = UUID.fromString("00000000-0000-0000-0000-000000000022");
    private static final String OWNER = "synthetic_ownership_1234";
    private static final String OTHER = "different_ownership_1234";

    public static final class GameProfile {
        final UUID id;
        final String name;
        public GameProfile(UUID id, String name) { this.id = id; this.name = name; }
        public UUID getId() { return id; }
        public String getName() { return name; }
    }

    public static final class Row {
        final GameProfile user;
        public Row(GameProfile user) { this.user = user; }
        public GameProfile getUser() { return user; }
    }

    public static final class StandIn {
        final File file;
        final Map<UUID,Row> entries = new LinkedHashMap<>();
        int cancel, fail, lost;
        public StandIn(File file) { this.file = file; }
        public StandIn currentList() { return this; }
        public File getFile() { return file; }
        public Collection<Row> getEntries() { return entries.values(); }
        public Row get(Object key) { return entries.get(((GameProfile) key).id); }
        public boolean add(Row row) {
            if (cancel-- > 0) return false;
            entries.put(row.user.id, row);
            return true;
        }
        public boolean remove(GameProfile profile) {
            if (cancel-- > 0) return false;
            return entries.remove(profile.id) != null;
        }
        public void save() throws IOException {
            if (fail-- > 0) throw new IOException("synthetic disk failure");
            if (lost-- > 0) return;
            StringBuilder text = new StringBuilder("[");
            for (Row row : entries.values()) {
                if (text.length() > 1) text.append(',');
                text.append("{\"uuid\":\"").append(row.user.id).append("\",\"name\":\"").append(row.user.name).append("\"}");
            }
            Files.write(file.toPath(), text.append(']').toString().getBytes(StandardCharsets.UTF_8));
        }
    }

    private static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
        ++checks;
    }
    interface Step { void run() throws Exception; }
    private static void rejected(Step body, String label) throws Exception {
        try { body.run(); }
        catch (IOException expected) { ++checks; return; }
        throw new AssertionError(label);
    }

    private static void nativeChecks() throws Exception {
        StandIn host = new StandIn(new File("whitelist.json"));
        NativeList list = new NativeList(host, StandIn.class.getMethod("currentList"), host, Row.class);
        check(list.verified().isEmpty(), "empty native list");
        GameProfile profile = (GameProfile) list.profile(ID, "CedarFox");
        Row manual = (Row) list.create(profile);
        host.add(manual);
        host.save();
        Map<UUID, NativeList.Entry> active = list.verified();
        check(active.get(ID).nativeEntry == manual && active.get(ID).name.equals("CedarFox"), "actual identity");
        String first = "{\"uuid\":\"" + ID + "\",\"name\":\"CedarFox\"}";
        for (String malformed : new String[]{"[]", "[" + first + "," + first + "]", "[" + first + "] {}",
                "[" + first.replace("CedarFox", "Other") + "]", "[" + first.replace(ID.toString(), SECOND.toString()) + "]",
                "[" + first.replace("}", ",\"name\":\"CedarFox\"}") + "]", "[{}]", "[null]", "[{\"uuid\":12}]"}) {
            rejected(() -> NativeList.verifyFile(malformed, active), "unverified disk evidence");
        }
        ManagedStore owners = new ManagedStore(Paths.get("managed.json"));
        owners.loadAndMigrate(list.file);
        check(!owners.isManaged(ID), "manual entry remains manual");
        owners.claim(ID, OWNER);
        rejected(() -> owners.claim(ID, OTHER), "cannot adopt an owned entry");
        rejected(() -> owners.releaseClaim(ID, OTHER), "cannot release another owner's entry");
        owners.releaseClaim(ID,OWNER);
        check(!owners.isManaged(ID) && list.current(profile) == manual, "release leaves native row unchanged");
        Row replacement = new Row(new GameProfile(ID, "CedarFox"));
        host.add(replacement);
        host.save();
        rejected(() -> list.replace(profile, manual, null), "same name and UUID cannot impersonate old object");
        check(list.current(profile) == replacement, "replacement intact");
        GameProfile secondProfile = (GameProfile) list.profile(SECOND, "MintOtter");
        Row row = (Row) list.create(secondProfile);
        ManagedStore.NativeWrite<Row> writer = (before, after) -> list.replace(secondProfile, before, after);
        for (int mode = 0; mode < 3; mode++) {
            if (mode == 0) host.cancel = 1;
            if (mode == 1) host.fail = 1;
            if (mode == 2) host.lost = 1;
            rejected(() -> owners.change(SECOND, OWNER, null, row, () -> host.get(secondProfile), writer),
                    "unconfirmed save cannot grant");
            check(!owners.isManaged(SECOND) && list.verified().size() == 1 && list.current(profile) == replacement,
                    "manual row preserved after compensation");
        }
        owners.change(SECOND,OWNER,null,row,() -> host.get(secondProfile),writer);
        check(OWNER.equals(owners.verifiedOwner(SECOND)) && list.verified().size() == 2, "native and managed add");
        rejected(() -> owners.change(SECOND, OTHER, row, null, () -> host.get(secondProfile), writer), "foreign remove");
        owners.change(SECOND,OWNER,row,null,() -> host.get(secondProfile),writer);
        check(owners.verifiedOwner(SECOND) == null && list.verified().size() == 1, "managed removal verified");
        Files.write(Paths.get("managed.json"), "{invalid".getBytes(StandardCharsets.UTF_8));
        rejected(() -> owners.claim(ID,OWNER),"corrupt ownership must not be overwritten");
    }

    private static void writeNbt(Path path, UUID stored) throws IOException {
        try (DataOutputStream out = new DataOutputStream(new GZIPOutputStream(Files.newOutputStream(path)))) {
            out.writeByte(10); out.writeUTF("");
            out.writeByte(11); out.writeUTF("UUID"); out.writeInt(4);
            out.writeLong(stored.getMostSignificantBits()); out.writeLong(stored.getLeastSignificantBits());
            out.writeByte(10); out.writeUTF("bukkit");
            out.writeByte(4); out.writeUTF("firstPlayed"); out.writeLong(1000L); out.writeByte(0);
            out.writeByte(10); out.writeUTF("Paper");
            out.writeByte(4); out.writeUTF("LastLogin"); out.writeLong(3000L);
            out.writeByte(4); out.writeUTF("LastSeen"); out.writeLong(5000L);
            out.writeByte(0); out.writeByte(0);
        }
    }

    private static void historyChecks() throws Exception {
        Path root = Files.createDirectories(Paths.get("synthetic"));
        Path file = Files.createDirectories(root.resolve("playerdata")).resolve(ID+".dat");
        Path stat = Files.createDirectories(root.resolve("stats")).resolve(ID+".json");
        PlayerHistory history = new PlayerHistory(root);
        JsonObject row = new JsonObject();
        history.accept(ID, row);
        check(row.entrySet().isEmpty(), "missing stats and data");
        writeNbt(file, SECOND);
        history.accept(ID, row);
        check(!row.has("first_join_ms"), "foreign player data");
        writeNbt(file, ID);
        Files.write(stat,"{\"stat.playOneMinute\":321}".getBytes(StandardCharsets.UTF_8));
        history.accept(ID, row);
        check(row.get("play_ticks").getAsLong() == 321, "historical Java Edition ticks");
        check(row.get("first_join_ms").getAsLong() == 1000 && row.get("last_join_ms").getAsLong() == 3000 &&
                row.get("last_seen_ms").getAsLong() == 5000 && !row.has("last_leave_ms"), "native timestamps only");
        PlayerHistory.merge(row, 1200, 2999, Long.MAX_VALUE);
        check(row.get("first_join_ms").getAsLong() == 1000 && row.get("last_seen_ms").getAsLong() == 5000,
                "first means first, no future clock");
        Files.write(stat,"{\"stats\":{\"minecraft:custom\":{\"minecraft:play_one_minute\":777}}}".getBytes(StandardCharsets.UTF_8));
        history.accept(ID, row);
        check(row.get("play_ticks").getAsLong() == 321, "fresh player stats remain authoritative");
        JsonObject fresh = new JsonObject();
        Files.write(file,new byte[]{1,2,3});
        history.accept(ID, fresh);
        check(fresh.get("play_ticks").getAsLong() == 777 && !fresh.has("last_join_ms"), "legacy stats survive malformed NBT");
    }

    private static void kickChecks() {
        Object first = new Object(), replacement = new Object();
        JsonObject initial = new JsonObject();
        initial.addProperty("verified",true);
        KickEvidence kick = new KickEvidence(first, initial, 0);
        kick.event(first,false);
        kick.quit(first);
        check(!kick.receipt.isDone(), "queueing and unrelated quits provide no kick evidence");
        check(kick.begin(1) && !kick.begin(2), "one attempt only");
        kick.returned(false);
        kick.quit(first);
        check(!kick.receipt.isDone(), "an ordinary quit is not necessarily a kick");
        kick.event(first,false);
        kick.quit(replacement);
        check(!kick.receipt.isDone(), "new session cannot complete a different kick");
        kick.quit(first);
        check(kick.receipt.join().get("kicked_online").getAsBoolean(), "kick followed by same-session quit");
        KickEvidence cancelled = new KickEvidence(first, new JsonObject(), 0);
        cancelled.begin(1);
        cancelled.event(first,true);
        cancelled.returned(true);
        check(!cancelled.receipt.join().get("kicked_online").getAsBoolean(), "cancelled kick stays unconfirmed");
        KickEvidence timeout = new KickEvidence(first, new JsonObject(), 0);
        timeout.expire(3000000000L);
        check(!timeout.begin(3000000001L) && !timeout.receipt.join().get("kicked_online").getAsBoolean(), "deadline");
        KickEvidence disconnected = new KickEvidence(first, new JsonObject(), 0);
        disconnected.begin(0);
        disconnected.returned(true);
        check(disconnected.receipt.join().get("kicked_online").getAsBoolean(), "synchronous disconnect");
    }

    public static void main(String[] args) throws Exception {
        kickChecks();
        nativeChecks();
        historyChecks();
        System.out.println("Bukkit adapter: " + checks + " synthetic checks passed");
    }
}
