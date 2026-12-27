package cn.pixeltail.whitelist.bukkit;

import static cn.pixeltail.whitelist.WhitelistHttp.result;

import cn.pixeltail.whitelist.BridgeTelemetry;
import cn.pixeltail.whitelist.ManagedStore;
import cn.pixeltail.whitelist.WhitelistHttp;
import cn.pixeltail.whitelist.WhitelistHttp.ClaimState;
import cn.pixeltail.whitelist.WhitelistHttp.ClaimTarget;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import org.bukkit.Server;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.plugin.Plugin;

/** All native list calls run on the Bukkit primary thread or Folia global region. */
final class BukkitBridge implements WhitelistHttp.Backend {
    private final Plugin plugin;
    private final Server server;
    private final BukkitThreads threads;
    private final Roster roster;
    private final ManagedStore owners;
    private final NativeList list;
    private final ServerSwitch gate;
    private final Method mspt;
    private static final Method CONNECTED = Roster.optional(Player.class, "isConnected");
    private final String version, brand;
    private final Map<UUID,Object> ownedEntries = new HashMap<>();
    private final ConcurrentMap<UUID,NativeList.Entry> manual = new ConcurrentHashMap<>();
    private final ConcurrentMap<UUID,KickEvidence> kicks = new ConcurrentHashMap<>();
    private final AtomicLong nativeEpoch = new AtomicLong();
    private final ThreadLocal<Edit> editing = new ThreadLocal<>();
    private volatile boolean stopped;
    private volatile boolean enabled;
    private volatile BindingCommand binding;
    private boolean editInProgress;
    private ReloadProof pendingReload;

    BukkitBridge(Plugin plugin, BukkitThreads threads, BridgeTelemetry telemetry, NativeList list, ManagedStore owners)
            throws IOException {
        this.plugin = plugin;
        server = plugin.getServer();
        this.threads = threads;
        this.roster = new Roster(server, threads, telemetry);
        this.owners = owners;
        this.list = list;
        mspt = Roster.optional(Server.class, "getAverageTickTime");
        version = server.getBukkitVersion().split("[-+]|\\.build\\.", 2)[0];
        String platform = (server.getName() + " " + server.getVersion()).toLowerCase(Locale.ROOT);
        brand = threads.folia ? "folia" : platform.contains("purpur") ? "purpur" :
                platform.contains("paper") ? "paper" : platform.contains("spigot") ? "spigot" : "bukkit";
        ServerSwitch resolved = null;
        if (list != null) {
            Map<UUID,NativeList.Entry> known = list.verified();
            owners.verifiedOwner(new UUID(0, 0));
            Set<String> live = new HashSet<>();
            for (NativeList.Entry entry : known.values()) {
                live.add(entry.id.toString());
                if (owners.isManaged(entry.id)) ownedEntries.put(entry.id, entry.nativeEntry);
            }
            owners.pruneMissing(live);
            try { resolved = new ServerSwitch(server); }
            catch (ReflectiveOperationException | RuntimeException | IOException | LinkageError unsupported) {
                String reason = unsupported.getClass().getSimpleName();
                String detail = unsupported.getMessage();
                if ("properties differ".equals(detail) || "admission switch differs".equals(detail)
                        || "enforcement differs".equals(detail) || "No public active properties".equals(detail)
                        || "Ambiguous properties getter".equals(detail)) reason += ": " + detail;
                plugin.getLogger().warning("Native admission switch unavailable (" + reason + ").");
            }
        }
        gate = resolved;
        enabled = server.hasWhitelist();
    }

    @Override public String version() { return version; }
    @Override public String loader() { return brand; }
    @Override public boolean whitelistEnabled() { return server.hasWhitelist(); }
    @Override public boolean supportsWhitelistEnable() { return gate != null; }
    @Override public boolean supportsWhitelistApply() { return list != null; }
    @Override public boolean supportsWhitelistConvert() { return list != null; }
    @Override public boolean supportsWhitelistRelease() { return list != null; }
    @Override public boolean supportsUuidKick() { return !threads.folia; }

    void installBinding() {
        binding = BindingCommand.install(plugin, this, threads);
    }

    void startBinding(WhitelistHttp bridge) {
        if (binding != null) binding.start(bridge);
    }

    @Override public boolean supportsBindingCommand() {
        try { return !stopped && binding != null && binding.available(); }
        catch (RuntimeException | LinkageError unavailable) { return false; }
    }

    /** Global scheduler: identity only. Status/help do not require a manual entry. */
    @Override public Object bindingPlayer(UUID id, String name) {
        if (stopped || id == null || name == null) return null;
        Roster.Online online = roster.current(id);
        return online != null && name.equals(online.name) ? online.player : null;
    }

    /** This check runs on the player's own scheduler, including for asynchronous replies. */
    boolean ownsLogin(Player player, UUID id, String name) {
        if (stopped || !threads.ownsPlayer(player)) return false;
        if (!player.isOnline() || !id.equals(player.getUniqueId()) || !name.equals(player.getName())) return false;
        // Only Folia schedules periodic entity samples. Never expire a normal
        // Bukkit session simply because it has not been polled recently.
        if (!threads.folia) return server.getPlayer(id) == player;
        Roster.Online online = roster.cached(id);
        return online != null && online.player == player && name.equals(online.name);
    }

    void bindingReply(Player player, UUID id, String name, String text) {
        if (stopped || text == null) return;
        threads.entity(player, () -> {
            if (supportsBindingCommand() && ownsLogin(player, id, name)) player.sendMessage(text);
        }, () -> {});
    }

    @Override public boolean bindingExempt(ClaimTarget target) {
        try {
            if (stopped || list == null || target == null || target.entry() == null
                    || !(target.player() instanceof Player) || !threads.ownsGlobalState()
                    || !supportsBindingCommand() || !whitelistEnabled()) return true;
            NativeList.Entry entry = list.currentEntry(target.entry());
            if (bindingPlayer(entry.id, entry.name) != target.player()) return true;
            // On Folia the OP predicate belongs to the global player list.
            // Player.isOp() itself can dereference an entity owned by a different region.
            if (threads.folia) return list.operator(entry, version);
            Player player = (Player) target.player();
            return !ownsLogin(player, entry.id, entry.name) || player.isOp();
        } catch (IOException | ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            return true;
        }
    }

    @Override public boolean enableWhitelist() throws IOException {
        if (gate == null || stopped) return false;
        verified(false);
        return gate.enable();
    }

    void join(Player player, boolean event) { roster.join(player, event); }
    void kicked(Player player, boolean cancelled) {
        KickEvidence kick = kicks.get(player.getUniqueId());
        if (kick != null) kick.event(player, cancelled);
    }
    void leave(Player player) {
        if (binding != null) binding.leave(player);
        KickEvidence kick = kicks.get(player.getUniqueId());
        if (kick != null) kick.quit(player);
        roster.leave(player);
    }

    void pulse(boolean sample) {
        if (stopped) return;
        if (sample && binding != null) binding.expire();
        enabled = server.hasWhitelist();
        if (!enabled) manual.clear();
        long now = System.nanoTime();
        kicks.forEach((id, kick) -> {
            if (!enabled) kick.reject();
            else kick.expire(now);
        });
        if (sample) roster.sample();
        if (list == null || editInProgress) return;
        try {
            if (sample && !ownedEntries.isEmpty()) reconcile(list.live(), true);
            // Never scan the file or the whole whitelist once per game tick
            // for an entity receipt. Check only the exact pending UUIDs.
            for (Map.Entry<UUID,KickEvidence> item : kicks.entrySet()) {
                UUID id = item.getKey();
                Roster.Online player = roster.cached(id);
                if (player != null && list.current(list.profile(id,player.name)) != null) item.getValue().reject();
            }
            for (Map.Entry<UUID,NativeList.Entry> item : manual.entrySet()) {
                NativeList.Entry witness = item.getValue();
                if (list.current(witness.profile) != witness.nativeEntry || owners.isManaged(item.getKey())) {
                    manual.remove(item.getKey(), witness);
                }
            }
        } catch (IOException | RuntimeException failure) {
            manual.clear();
            kicks.values().forEach(KickEvidence::reject);
        }
    }

    void close() {
        finishReload();
        stopped = true;
        if (binding != null) binding.close();
        kicks.values().forEach(KickEvidence::reject);
        manual.clear();
        roster.close();
        if (list != null && !editInProgress) try { reconcile(list.live(), true); }
        catch (IOException | RuntimeException failed) { plugin.getLogger().warning("Final whitelist check unavailable."); }
    }

    void observeReload(CommandSender sender, BooleanSupplier signal) {
        if (stopped || list == null || editInProgress || !threads.ownsGlobalState()
                || (!sender.isOp() && !sender.hasPermission("minecraft.command.whitelist")
                && !sender.hasPermission("bukkit.command.whitelist.reload"))) return;
        finishReload();
        try {
            pendingReload = ReloadProof.begin(list, owners, ownedEntries, nativeEpoch.get(), signal);
        } catch (IOException | RuntimeException unavailable) {
            plugin.getLogger().warning("Cannot prove whitelist state before reload. Replaced entries require ownership review.");
        }
    }

    void finishReload() {
        ReloadProof proof = pendingReload;
        if (proof == null) return;
        pendingReload = null;
        try {
            if (!proof.rebind(list, owners, ownedEntries, nativeEpoch.get())) reconcile(list.live(), true);
        } catch (IOException | RuntimeException failure) {
            plugin.getLogger().warning("Whitelist reload could not be verified. Check native entries and ownership.");
            try { reconcile(list.live(), true); }
            catch (IOException | RuntimeException unavailable) {
                plugin.getLogger().warning("Whitelist ownership reconciliation pending.");
            }
        }
    }

    private static final class Edit {
        final Object profile, expected;
        Event event;
        Edit(Object profile, Object expected) { this.profile = profile; this.expected = expected; }
    }

    void watchNativeChanges(Listener listener) {
        if (list == null) return;
        try {
            Class<? extends Event> type = Class.forName("io.papermc.paper.event.server.WhitelistStateUpdateEvent", false,
                    server.getClass().getClassLoader()).asSubclass(Event.class);
            server.getPluginManager().registerEvent(type, listener, EventPriority.HIGHEST, (ignored, event) -> {
                nativeEpoch.incrementAndGet();
                manual.clear();
                Edit edit = editing.get();
                if (edit == null || !(event instanceof Cancellable)) return;
                try {
                    if (edit.event != null || list.current(edit.profile) != edit.expected) {
                        ((Cancellable) event).setCancelled(true);
                    } else edit.event = event;
                } catch (IOException unavailable) {
                    ((Cancellable) event).setCancelled(true);
                }
            }, plugin, true);
        } catch (ClassNotFoundException absent) {
            // On Spigot, exact object identity is checked before every mutation and on every sweep.
        }
    }

    private void reconcile(Map<UUID,NativeList.Entry> current, boolean repair) throws IOException {
        Set<String> removed = new HashSet<>();
        for (Map.Entry<UUID,Object> owned : ownedEntries.entrySet()) {
            NativeList.Entry nativeEntry = current.get(owned.getKey());
            if (nativeEntry == null || nativeEntry.nativeEntry != owned.getValue()) removed.add(owned.getKey().toString());
        }
        if (removed.isEmpty()) return;
        if (!repair) throw new IOException("A manually replaced entry needs reconciliation");
        owners.flushRemovals();
        owners.verifiedOwner(new UUID(0,0));
        owners.relinquish(removed);
        for (String id : removed) ownedEntries.remove(UUID.fromString(id));
        plugin.getLogger().warning("Whitelist entries replaced externally. Ownership released; native entries were not changed.");
    }

    private Map<UUID,NativeList.Entry> verified(boolean repair) throws IOException {
        if (stopped || list == null || editInProgress) throw new IOException("Native whitelist unavailable");
        finishReload();
        Map<UUID,NativeList.Entry> entries = list.verified();
        reconcile(entries, repair);
        owners.verifiedOwner(new UUID(0,0));
        return entries;
    }

    private JsonArray snapshot(boolean repair) throws IOException {
        JsonArray all = new JsonArray();
        for (NativeList.Entry entry : verified(repair).values()) {
            JsonObject item = new JsonObject();
            item.addProperty("uuid", entry.id.toString());
            item.addProperty("name", entry.name);
            item.addProperty("managed", owners.isManaged(entry.id));
            all.add(item);
        }
        return all;
    }

    @Override public JsonArray entries() {
        try { return snapshot(true); }
        catch (IOException failure) { throw new UncheckedIOException(failure); }
    }
    @Override public JsonArray previewEntries() throws IOException { return snapshot(false); }

    @Override public ClaimTarget claimTarget(UUID id, String name) throws IOException {
        if (!whitelistEnabled() || stopped) return null;
        NativeList.Entry entry = verified(false).get(id);
        Roster.Online current = roster.current(id);
        if (current == null || !name.equals(current.name) || entry == null
                || !name.equals(entry.name) || owners.isManaged(id)) return null;
        return new ClaimTarget(current.player, entry.nativeEntry);
    }

    /** Folia invokes this check from the owning entity thread, never from a different region. */
    @Override public boolean promptTargetCurrent(UUID id, String name, ClaimTarget target) throws IOException {
        if (!threads.folia) return WhitelistHttp.Backend.super.promptTargetCurrent(id, name, target);
        Roster.Online current = roster.cached(id);
        NativeList.Entry witness = manual.get(id);
        return enabled && !stopped && current != null && target.player() == current.player
                && witness != null && witness.nativeEntry == target.entry() && current.player.isOnline()
                && id.equals(current.player.getUniqueId()) && name.equals(current.player.getName());
    }

    @Override public CompletionStage<Boolean> promptClaimAsync(ClaimTarget target, String message, BooleanSupplier active)
            throws IOException {
        Player player = (Player) target.player();
        CompletableFuture<Boolean> delivered = new CompletableFuture<>();
        long epoch = nativeEpoch.get();
        NativeList.Entry entry = null;
        for (NativeList.Entry candidate : verified(false).values()) {
            if (candidate.nativeEntry == target.entry()) { entry = candidate; break; }
        }
        if (entry == null || owners.isManaged(entry.id)) return CompletableFuture.completedFuture(false);
        UUID id = entry.id;
        NativeList.Entry witness = entry;
        manual.put(id, witness);
        delivered.whenComplete((value, error) -> manual.remove(id, witness));
        threads.entity(player, () -> {
            try {
                if (stopped || epoch != nativeEpoch.get() || !active.getAsBoolean()) {
                    delivered.complete(false);
                    return;
                }
                player.sendMessage(message);
                delivered.complete(true);
            } catch (RuntimeException failure) { delivered.complete(false); }
        }, () -> delivered.complete(false));
        return delivered;
    }

    @Override public boolean convertClaim(UUID id, String name, String owner, ClaimTarget saved) throws IOException {
        ClaimTarget current = claimTarget(id, name);
        if (current == null || saved == null || current.player() != saved.player() || current.entry() != saved.entry()) return false;
        manual.remove(id);
        owners.claim(id, owner);
        ownedEntries.put(id, current.entry());
        return checkClaim(id, name, owner) == ClaimState.OWNED;
    }

    @Override public ClaimState checkClaim(UUID id, String name, String owner) throws IOException {
        NativeList.Entry current = verified(false).get(id);
        String stored = owners.verifiedOwner(id);
        if (current == null) {
            if (stored != null) throw new IOException("Detached owner");
            return ClaimState.MISSING;
        }
        if (!name.equals(current.name)) return ClaimState.CHANGED;
        if (stored == null) return ClaimState.MANUAL;
        return stored.equals(owner) ? ClaimState.OWNED : ClaimState.OTHER;
    }

    @Override public boolean releaseClaim(UUID id, String name, String owner) throws IOException {
        if (checkClaim(id, name, owner) != ClaimState.OWNED) return false;
        owners.releaseClaim(id, owner);
        ownedEntries.remove(id);
        return checkClaim(id, name, owner) == ClaimState.MANUAL;
    }

    private Object current(Object profile) {
        try { return list.current(profile); }
        catch (IOException failure) { throw new UncheckedIOException(failure); }
    }

    private void replace(Object profile, Object expected, Object replacement) throws IOException {
        editing.set(new Edit(profile, expected));
        try { list.replace(profile, expected, replacement); }
        finally { editing.remove(); }
    }

    @Override public JsonObject apply(WhitelistHttp.Change change) {
        return applyNative(change, null);
    }

    @Override public CompletionStage<JsonObject> applyAsync(WhitelistHttp.Change change, BooleanSupplier active) {
        UUID id = change.uuid();
        Roster.Online prior = change.present() ? null : roster.current(id);
        Removal removal = new Removal();
        JsonObject result = applyNative(change, removal);
        if (!removal.saved) return CompletableFuture.completedFuture(result);
        Roster.Online session = roster.current(id);
        if (prior == null || session == null || prior.player != session.player
                || !prior.name.equals(session.name) || !active.getAsBoolean() || !whitelistEnabled()) {
            return CompletableFuture.completedFuture(result);
        }
        long epoch = nativeEpoch.get();
        Player player = session.player;
        KickEvidence kick = new KickEvidence(player, result, System.nanoTime());
        if (kicks.putIfAbsent(id, kick) != null) return CompletableFuture.completedFuture(result);
        kick.receipt.whenComplete((value, error) -> kicks.remove(id, kick));
        threads.entity(player, () -> {
            try {
                Roster.Online live = roster.cached(id);
                if (stopped || (!threads.folia && (!whitelistEnabled() || player.isWhitelisted())) ||
                        (threads.folia && !enabled) || live == null || live.player != player ||
                        !player.isOnline() || !id.equals(player.getUniqueId()) ||
                        !session.name.equals(player.getName()) || player.isOp() ||
                        nativeEpoch.get() != epoch || !active.getAsBoolean() || !kick.begin(System.nanoTime())) {
                    kick.reject();
                    return;
                }
                player.kickPlayer("你不在本服白名单中。");
                kick.returned(disconnected(player));
            } catch (RuntimeException failure) { kick.reject(); }
        }, kick::reject);
        return kick.receipt;
    }

    private static final class Removal { boolean saved; }

    /** A newer login with the same UUID must not mask the state of this connection. */
    private static boolean disconnected(Player player) {
        if (CONNECTED != null) try { return Boolean.FALSE.equals(CONNECTED.invoke(player)); }
        catch (ReflectiveOperationException | RuntimeException unavailable) { /* ordinary Bukkit */ }
        return !player.isOnline();
    }

    private JsonObject applyNative(WhitelistHttp.Change change, Removal removal) {
        UUID id = change.uuid();
        String name = change.name();
        if (list == null || stopped || !whitelistEnabled()) {
            return result("error",false,false,false,id,null,"Whitelist inactive or unsupported.");
        }
        try {
            Map<UUID,NativeList.Entry> all = verified(true);
            NativeList.Entry previous = all.get(id);
            String old = previous == null ? null : previous.name;
            String owner = owners.ownerOf(id);
            boolean owned = change.owner().equals(owner);
            if (change.adopt() && (previous == null || !name.equals(old))) {
                return result("error",owned,false,false,id,old,"Exact UUID and name required for adoption.");
            }
            if (previous != null && !owned && (!change.adopt() || owner != null)) {
                return result("external",false,true,false,id,old,"Entry belongs to another source.");
            }
            if (previous == null && !change.present()) return result("absent",false,true,false,id,null,"Already absent.");
            if (change.present() && owned && name.equals(old)) return result("present",true,true,false,id,old,"Already managed.");
            for (NativeList.Entry other : all.values()) {
                if (change.present() && !other.id.equals(id) && name.equalsIgnoreCase(other.name)) {
                    return result("error",false,false,false,id,old,"Name is already listed under another UUID.");
                }
            }
            manual.remove(id);
            KickEvidence pending = kicks.get(id);
            if (pending != null) pending.reject();
            if (change.adopt()) {
                owners.claim(id, change.owner());
                ownedEntries.put(id, previous.nativeEntry);
                return result("present",true,true,false,id,name,"Adopted existing entry.");
            }
            Object profile = change.present() ? list.profile(id, name) : previous.profile;
            Object after = change.present() ? list.create(profile) : null;
            editInProgress = true;
            try {
                owners.change(id, change.owner(), previous == null ? null : previous.nativeEntry, after,
                        () -> current(profile), (before, next) -> replace(profile, before, next));
            } finally { editInProgress = false; }
            if (after != null) {
                ownedEntries.put(id, after);
                return result("present",true,true,false,id,name,"Saved and verified.");
            }
            ownedEntries.remove(id);
            if (removal != null) removal.saved = true;
            boolean kicked = removal == null && !threads.folia && disconnectIfRequired(id);
            return result("absent",false,true,false,id,null,kicked,"Removed and verified.");
        } catch (ManagedStore.RollbackFailed failure) {
            plugin.getLogger().severe("Whitelist rollback unconfirmed. Check ownership and native entries.");
            return result("error",false,false,false,id,null,"Unconfirmed rollback. Review required.");
        } catch (IOException | RuntimeException failure) {
            return result("error",false,false,true,id,null,"Could not verify whitelist or ownership storage.");
        }
    }

    private boolean disconnectIfRequired(UUID id) {
        Roster.Online sample = roster.current(id);
        if (sample == null) return false;
        Player player = sample.player;
        if (player.isOp() || player.isWhitelisted() || !whitelistEnabled()) return false;
        player.kickPlayer("你不在本服白名单中。");
        return disconnected(player);
    }

    @Override public JsonObject status() {
        JsonObject state = new JsonObject();
        state.addProperty("loader", brand);
        state.addProperty("version", version);
        state.addProperty("whitelist_enabled", whitelistEnabled());
        Runtime vm = Runtime.getRuntime();
        state.addProperty("memory_used_mb", (vm.totalMemory() - vm.freeMemory()) / 1048576);
        state.addProperty("memory_max_mb", vm.maxMemory() / 1048576);
        if (mspt != null && !threads.folia) try {
            double value = ((Number) mspt.invoke(server)).doubleValue();
            if (Double.isFinite(value) && value > 0) state.addProperty("mspt", value);
        } catch (ReflectiveOperationException | RuntimeException ignored) { /* no estimate */ }
        roster.append(state);
        return state;
    }

    @Override public JsonObject executeCommand(String command, String actor) {
        boolean ok = false, blocked = stopped || BindingInput.reserved(command);
        String output = "";
        String lower = command.toLowerCase(Locale.ROOT);
        if (!blocked && lower.startsWith("kick ")) {
            blocked = threads.folia;
            if (!blocked) {
                String name = command.substring(5);
                Player target = server.getPlayerExact(name);
                if (target != null && name.equals(target.getName()) && target.isOnline()) {
                    target.kickPlayer("已由服务器管理员断开连接。");
                    ok = disconnected(target);
                }
            }
        } else if (!blocked && lower.equals("list")) {
            JsonObject status = status();
            StringBuilder names = new StringBuilder();
            for (com.google.gson.JsonElement row : status.getAsJsonArray("players")) {
                if (names.length() > 0) names.append(", ");
                names.append(row.getAsJsonObject().get("name").getAsString());
            }
            output = status.get("online_count").getAsString() + "/" + server.getMaxPlayers() + ": " + names;
            ok = status.get("roster_complete").getAsBoolean();
        } else if (!blocked && lower.equals("version")) {
            output = brand + " " + version;
            ok = true;
        } else if (!blocked) {
            try { ok = server.dispatchCommand(server.getConsoleSender(), command); }
            catch (RuntimeException unsupported) { ok = false; }
        }
        JsonObject response = new JsonObject();
        response.addProperty("ok", ok);
        response.addProperty("blocked", blocked);
        response.addProperty("output", output.substring(0, Math.min(output.length(), 16384)));
        response.addProperty("detail", ok ? "Server accepted the command." : "No confirmed command result.");
        return response;
    }
}
