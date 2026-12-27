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
import java.nio.file.attribute.FileTime;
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
        PlayerHistory history = new PlayerHistory(WorldFiles.at(root, "1.17.1"));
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

    public static final class ExitHost {
        public volatile boolean abnormalExit;
        boolean stopping, running, stopped;
        public Object getServer() { return this; }
        public boolean isStopping() { return stopping; }
        public boolean isRunning() { return running; }
        public boolean isStopped() { return stopped; }
    }

    private static void exitChecks() {
        ExitHost host = new ExitHost();
        host.running = true;
        check(ExitEvidence.read(host,"26.1.2") == ExitEvidence.CLEAN, "plugin-only unload on a running server");
        host.stopping = true;
        check(ExitEvidence.read(host,"26.1.2") == ExitEvidence.UNKNOWN, "no proof of safe shutdown yet");
        host.stopped = true;
        check(ExitEvidence.read(host,"26.1.2") == ExitEvidence.CRASH, "loop exit without clearing running");
        host.running = false;
        check(ExitEvidence.read(host,"26.1.2") == ExitEvidence.CLEAN, "safeShutdown clears running");
        host.abnormalExit = true;
        check(ExitEvidence.read(host,"26.1.2") == ExitEvidence.CRASH, "watchdog marker overrides other flags");
        check(ExitEvidence.read(new Object(),"26.1.2") == ExitEvidence.UNKNOWN, "missing server access");
        check(ExitEvidence.classify(true, false, null, null) == ExitEvidence.UNKNOWN, "unknown loop flags");
        check(ExitEvidence.classify(null, null, false, true) == ExitEvidence.CLEAN, "legacy explicit stop");
        check("u".equals(ExitEvidence.runningMethod("1.19.2")) && "v".equals(ExitEvidence.runningMethod("1.20.1"))
                && ExitEvidence.runningMethod("1.19.3") == null, "only identified public mappings");
        String[][] cases = {
                {"1.18.2","v1_18_R2","v","ab"}, {"1.19.2","v1_19_R1","u","ab"},
                {"1.19.4","v1_19_R3","v","ab"}, {"1.20.1","v1_20_R1","v","ab"},
                {"1.20.6","v1_20_R4","x","ag"}, {"1.21.1","v1_21_R1","x","ag"},
                {"1.21.11","v1_21_R7","z","ai"},
        };
        for (String[] entry : cases) {
            String craft = "org.bukkit.craftbukkit." + entry[1] + ".CraftServer";
            String[] names = ExitEvidence.spigotMethods(entry[0], craft);
            check(names != null && names[0].equals(entry[2]) && names[1].equals(entry[3]), "exact Spigot mapping");
            check(ExitEvidence.spigotMethods(entry[0], "org.bukkit.craftbukkit.CraftServer") == null &&
                    ExitEvidence.spigotMethods("1.21.9", craft) == null, "no cross-version fallback");
        }
        Boolean[] evidence = {null, false, true};
        for (Boolean latch : evidence) for (Boolean running : evidence) for (Boolean stopped : evidence) {
            boolean normal = Boolean.TRUE.equals(latch) && Boolean.FALSE.equals(running) && Boolean.TRUE.equals(stopped);
            check(ExitEvidence.spigotState(latch, running, stopped) ==
                    (normal ? ExitEvidence.CLEAN : ExitEvidence.UNKNOWN), "only confirmed Spigot shutdown");
        }
        check(ExitEvidence.classify(true,true,false,true) == ExitEvidence.CRASH &&
                ExitEvidence.classify(true,false,true,true) == ExitEvidence.CRASH, "Paper/Folia crash markers take precedence");
    }

    private static void layoutChecks() throws Exception {
        Path root = Files.createDirectories(Paths.get("mixed-layout")).toAbsolutePath();
        WorldFiles old = WorldFiles.at(root, "1.21.11");
        WorldFiles modern = WorldFiles.at(root, "26.1.2");
        check(old.data.equals(root.resolve("playerdata")) && old.stats.equals(root.resolve("stats")), "historical layout");
        check(modern.data.equals(root.resolve("players/data")) && modern.stats.equals(root.resolve("players/stats")),
                "26.x shared player root");
        check(WorldFiles.at(root,"26.4.1").stats.equals(modern.stats), "subsequent 26.x layout");
        check(WorldFiles.paired(modern.stats, modern.data, "26.1.2").stats.equals(modern.stats), "verified native pair");
        rejected(() -> WorldFiles.paired(old.stats,modern.data,"26.1.2"),"mixed layouts rejected");
        rejected(() -> WorldFiles.paired(modern.stats,root.resolve("other/players/data"),"26.1.2"),
                "different worlds rejected");
        rejected(() -> WorldFiles.at(root,"custom"),"unsupported layout cannot guess");
        Files.createDirectories(old.stats);
        Files.createDirectories(old.data);
        Files.write(old.stats.resolve(ID+".json"),"{\"stat.playOneMinute\":123}".getBytes(StandardCharsets.UTF_8));
        writeNbt(old.data.resolve(ID+".dat"), ID);
        JsonObject row = new JsonObject();
        PlayerHistory history = new PlayerHistory(modern);
        history.accept(ID,row);
        check(row.entrySet().isEmpty(), "modern worlds never fall back to old playerdata or old stats");
        Files.createDirectories(modern.data);
        Files.createDirectories(modern.stats);
        Files.write(modern.stats.resolve(ID+".json"),"{\"stat.playOneMinute\":456}".getBytes(StandardCharsets.UTF_8));
        writeNbt(modern.data.resolve(ID+".dat"), ID);
        history.accept(ID,row);
        check(row.get("play_ticks").getAsLong()==456 && row.get("first_join_ms").getAsLong()==1000, "modern data read");
        writeNbt(modern.data.resolve(ID+".dat"), SECOND);
        JsonObject wrong = new JsonObject();
        history.accept(ID,wrong);
        check(!wrong.has("first_join_ms") && !wrong.has("last_leave_ms"), "mismatched player never reads old NBT");
    }

    private static void recreate(StandIn host) {
        host.entries.replaceAll((key,value) -> new Row(new GameProfile(key,value.user.name)));
    }

    private static void reloadChecks() throws Exception {
        Path dir = Files.createDirectories(Paths.get("reload-fixture"));
        Path file = dir.resolve("whitelist.json");
        StandIn host = new StandIn(file.toFile());
        NativeList list = new NativeList(host, StandIn.class.getMethod("currentList"), host, Row.class);
        host.add(new Row(new GameProfile(ID,"ManagedFox")));
        host.add(new Row(new GameProfile(SECOND,"ManualOtter")));
        host.save();
        ManagedStore owners = new ManagedStore(dir.resolve("managed.json"));
        owners.loadAndMigrate(file);
        owners.claim(ID, OWNER);
        Map<UUID,Object> tracked = new LinkedHashMap<>();
        tracked.put(ID, host.entries.get(ID));
        check(ReloadProof.matches("/whitelist reload") && ReloadProof.matches("minecraft:whitelist  reload"),
                "explicit server and player reload");
        check(!ReloadProof.matches("whitelist remove ManagedFox") && !ReloadProof.matches("/proxy:whitelist reload")
                && !ReloadProof.matches("say whitelist reload"), "no inferred command");
        check(ReloadProof.begin(list,owners,tracked,0,() -> false)==null,"no proof on cancellation");
        ReloadProof good = ReloadProof.begin(list,owners,tracked,0,() -> true);
        recreate(host);
        check(good.rebind(list,owners,tracked,0) && tracked.get(ID) == host.entries.get(ID), "intact reload keeps ownership");
        check(!good.rebind(list,owners,tracked,0),"reload evidence is single-use");
        check(OWNER.equals(owners.verifiedOwner(ID)) && !owners.isManaged(SECOND),"manual row still manual");
        ReloadProof changed = ReloadProof.begin(list,owners,tracked,0,() -> true);
        Row original = host.entries.get(ID);
        host.add(new Row(original.user));
        check(!changed.rebind(list,owners,tracked,0) && tracked.get(ID)==original, "partial replacement is not reload");
        rejected(() -> ReloadProof.begin(list,owners,tracked,0,() -> true), "no proof with previously replaced key");
        host.add(original);
        ReloadProof modified = ReloadProof.begin(list,owners,tracked,0,() -> true);
        recreate(host);
        Files.setLastModifiedTime(file, FileTime.fromMillis(Files.getLastModifiedTime(file).toMillis()+6000));
        check(!modified.rebind(list,owners,tracked,0),"same content with changed file timestamp");
        tracked.put(ID, host.entries.get(ID));
        ReloadProof command = ReloadProof.begin(list,owners,tracked,0,() -> true);
        recreate(host);
        check(!command.rebind(list,owners,tracked,1),"other mutation invalidates reload");
        tracked.put(ID, host.entries.get(ID));
        ReloadProof drift = ReloadProof.begin(list,owners,tracked,1,() -> true);
        recreate(host);
        owners.releaseClaim(ID,OWNER);
        owners.claim(ID,OTHER);
        check(!drift.rebind(list,owners,tracked,1),"changed sidecar cannot be rebound");
        tracked.put(ID, host.entries.get(ID));
        ReloadProof rewritten = ReloadProof.begin(list,owners,tracked,1,() -> true);
        FileTime time = Files.getLastModifiedTime(file);
        String contents = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
        String[] lines = contents.substring(1,contents.length()-1).split("(?<=\\}),(?=\\{)");
        Files.write(file,("["+lines[1]+","+lines[0]+"]").getBytes(StandardCharsets.UTF_8));
        Files.setLastModifiedTime(file,time);
        recreate(host);
        check(!rewritten.rebind(list,owners,tracked,1),"identical table and timestamp but different bytes");
        tracked.put(ID, host.entries.get(ID));
        ReloadProof modifiedName = ReloadProof.begin(list,owners,tracked,1,() -> true);
        recreate(host);
        host.add(new Row(new GameProfile(SECOND,"EditedOtter")));
        host.save();
        check(!modifiedName.rebind(list,owners,tracked,1),"manual edit of one line prevents blanket rebind");
    }

    private static void switchChecks() {
        String dedicated = "net.minecraft.server.v1_13_R2.DedicatedServer";
        check(ServerSwitch.isLegacyEnforcement("1.13.2-R0.1-SNAPSHOT", dedicated), "exact legacy API revision");
        check(ServerSwitch.isLegacyEnforcement("1.13.2", dedicated), "exact version without snapshot suffix");
        check(!ServerSwitch.isLegacyEnforcement("1.13.1", dedicated), "do not guess mappings on older patch");
        check(!ServerSwitch.isLegacyEnforcement("1.13.20", dedicated), "version prefix is not a match");
        check(!ServerSwitch.isLegacyEnforcement("1.13.2", "example.DedicatedServer"), "unverified distribution");
        check(!ServerSwitch.isLegacyEnforcement("1.17.1", "net.minecraft.server.dedicated.DedicatedServer"), "modern getter only");
    }

    public static void main(String[] args) throws Exception {
        checks += BindingChecks.run();
        layoutChecks();
        exitChecks();
        reloadChecks();
        switchChecks();
        kickChecks();
        nativeChecks();
        historyChecks();
        System.out.println("Bukkit adapter: " + checks + " synthetic checks passed");
    }
}
