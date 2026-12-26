package cn.pixeltail.whitelist.multi;

import static cn.pixeltail.whitelist.WhitelistHttp.result;

import cn.pixeltail.whitelist.ManagedStore;
import cn.pixeltail.whitelist.WhitelistHttp;
import cn.pixeltail.whitelist.WhitelistHttp.ClaimState;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.BiPredicate;
import java.util.logging.Logger;

/** Whitelist transactions for vanilla's public list APIs, including NameAndId releases. */
final class NativeRoster {
    private static final Logger LOG = Logger.getLogger("PixelTail");
    private final PublicNames api;
    private final Object server;
    private final Object players;
    private final ManagedStore managed;
    private final Map<UUID, Object> ownedEntries = new HashMap<>();
    private ReloadProof proof;
    private final Path settings;
    private final byte[] original;
    private final String profileClass;
    final Path file;

    NativeRoster(Object server, Object players, PublicNames api, ManagedStore store) throws IOException {
        this.api = api;
        this.server = server;
        this.players = players;
        managed = store;
        profileClass = api.has("class.NameAndId") ? "NameAndId" : "GameProfile";
        Object path = api.call("StoredUserList.getFile", current());
        file = (path instanceof File ? ((File) path).toPath() : (Path) path).toAbsolutePath().normalize();
        settings = Paths.get("server.properties").toAbsolutePath().normalize();
        byte[] initial;
        try { initial = fingerprint(WhitelistHttp.readServerProperties(settings)); }
        catch (IOException missing) { initial = null; }
        original = initial;
    }

    private Object current() {
        return api.call("PlayerList.getWhiteList", players);
    }

    Object key(UUID id, String name) {
        return api.create(profileClass, new Class<?>[]{UUID.class, String.class}, id, name);
    }

    Object entry(UUID id, String name) {
        return api.call("StoredUserList.get", current(), key(id, name));
    }

    boolean enabled() {
        if (api.available("MinecraftServer.isUsingWhitelist")) {
            return Boolean.TRUE.equals(api.call("MinecraftServer.isUsingWhitelist", server));
        }
        return Boolean.TRUE.equals(api.call("PlayerList.isUsingWhitelist", players));
    }

    boolean canClaim() {
        return api.available("StoredUserList.get")
                && (api.available("StoredUserList.getEntries") || api.available("UserWhiteList.getByName"))
                && api.available("UserWhiteList.getUserList");
    }

    boolean canEnable() {
        return original != null && (api.available("PlayerList.setUsingWhiteList")
                || api.available("MinecraftServer.setUsingWhitelist")
                || api.available("DedicatedServer.setUsingWhitelist"));
    }

    private static byte[] fingerprint(Properties properties) throws IOException {
        try {
            MessageDigest hash = MessageDigest.getInstance("SHA-256");
            OutputStream sink = new OutputStream() {
                @Override public void write(int b) {}
                @Override public void write(byte[] b, int off, int len) {}
            };
            try (DataOutputStream data = new DataOutputStream(new DigestOutputStream(sink, hash))) {
                for (String key : new TreeSet<>(properties.stringPropertyNames())) {
                    if (!"white-list".equals(key) && !"player-idle-timeout".equals(key)) {
                        data.writeUTF(key);
                        data.writeUTF(properties.getProperty(key));
                    }
                }
            }
            return hash.digest();
        } catch (NoSuchAlgorithmException failure) {
            throw new IOException("Cannot verify server settings.");
        }
    }

    private String activeValue(String key) {
        Object props = api.call("DedicatedServer.getProperties", server);
        Object value = api.call("DedicatedServerProperties." + key, props);
        if (value instanceof Boolean || value instanceof Number) return value.toString();
        return api.call("SettingsMutableValue.get", value).toString();
    }

    boolean enable() throws IOException {
        Properties expected = WhitelistHttp.readServerProperties(settings);
        if (!canEnable() || !Files.isWritable(settings) || !MessageDigest.isEqual(original, fingerprint(expected))
                || !Boolean.toString(enabled()).equalsIgnoreCase(expected.getProperty("white-list"))) {
            throw new IOException("Settings changed since startup.");
        }
        if (api.available("MinecraftServer.getPlayerIdleTimeout")
                && !api.call("MinecraftServer.getPlayerIdleTimeout", server).toString()
                .equals(expected.getProperty("player-idle-timeout"))) throw new IOException("Idle setting changed.");
        if (api.available("MinecraftServer.isEnforceWhitelist")
                && !api.call("MinecraftServer.isEnforceWhitelist", server).toString()
                .equalsIgnoreCase(expected.getProperty("enforce-whitelist"))) throw new IOException("Enforcement changed.");
        if (api.available("DedicatedServerProperties.whiteList")
                && !Boolean.toString(enabled()).equalsIgnoreCase(activeValue("whiteList"))) {
            throw new IOException("Unverified live settings.");
        }
        if (!enabled()) {
            // The public setter persists the switch. A console command can also kick bystanders.
            if (api.available("DedicatedServer.setUsingWhitelist")) {
                api.call("DedicatedServer.setUsingWhitelist", server, true);
            } else if (api.available("MinecraftServer.setUsingWhitelist")) {
                api.call("MinecraftServer.setUsingWhitelist", server, true);
            } else {
                api.call("PlayerList.setUsingWhiteList", players, true);
            }
        }
        expected.setProperty("white-list", "true");
        return enabled() && expected.equals(WhitelistHttp.readServerProperties(settings))
                && (!api.available("DedicatedServerProperties.whiteList") || "true".equals(activeValue("whiteList")));
    }

    /** Bind managed entries to their actual in-memory object, not only a UUID and display name. */
    void startWatching() throws IOException {
        Map<UUID, String> names = verified();
        for (String raw : managed.snapshot().keySet()) {
            UUID id = UUID.fromString(raw);
            if (names.containsKey(id)) ownedEntries.put(id, entry(id, names.get(id)));
        }
        prune(names);
        remember(names);
    }

    private void remember(Map<UUID, String> names) {
        proof = null;
        if (ownedEntries.isEmpty()) return;
        try {
            proof = new ReloadProof(file, names, managed.snapshot(), this::entry);
        } catch (IOException | RuntimeException unrecoverable) {
            LOG.warning("PixelTail cannot verify future native reloads from this list revision.");
        }
    }

    void beforeEdit() throws IOException {
        checkOwnership();
        // An explicit add or remove cannot be a plain reload, even on a filesystem
        // with coarse modification times. An intervening verification re-arms it.
        proof = null;
    }

    void beforeReload() throws IOException {
        checkOwnership();
        remember(verified());
    }

    private boolean preserveReload(Set<String> changed) throws IOException {
        if (proof == null || changed.size() != ownedEntries.size() || !proof.rebuilt(this::entry)) return false;
        Map<UUID, String> rows = verified();
        managed.verifiedOwner(ownedEntries.keySet().iterator().next());
        if (!proof.sameContent(file, rows, managed.snapshot())) return false;
        for (UUID id : ownedEntries.keySet()) ownedEntries.put(id, entry(id, rows.get(id)));
        remember(rows);
        return true;
    }

    private void prune(Map<UUID, String> entries) throws IOException {
        Set<String> ids = new HashSet<>();
        for (UUID id : entries.keySet()) ids.add(id.toString());
        managed.pruneMissing(ids);
    }

    private Set<String> replaced() {
        Set<String> changed = new HashSet<>();
        for (Map.Entry<UUID, Object> watch : ownedEntries.entrySet()) {
            UUID id = watch.getKey();
            if (entry(id, "PixelTail") != watch.getValue()) changed.add(id.toString());
        }
        return changed;
    }

    void checkOwnership() throws IOException {
        Set<String> changed = replaced();
        if (!changed.isEmpty()) {
            if (preserveReload(changed)) return;
            proof = null;
            for (String raw : changed) ownedEntries.remove(UUID.fromString(raw));
            managed.relinquish(changed);
        } else managed.flushRemovals();
    }

    /** Validate file-to-object correspondence without repairing anything during a preview. */
    private Map<UUID, String> verified() throws IOException {
        Object roster = current();
        Map<UUID, String> result = new LinkedHashMap<>();
        String[] names = (String[]) api.call("UserWhiteList.getUserList", roster);
        Map<Object, String> nativeNames = new IdentityHashMap<>();
        if (api.available("StoredUserList.getEntries")) {
            Collection<?> entries = (Collection<?>) api.call("StoredUserList.getEntries", roster);
            if (entries.size() != names.length) throw new IOException("Incomplete native whitelist.");
            int index = 0;
            for (Object item : entries) nativeNames.put(item, names[index++]);
        } else {
            // 1.12.2 exposes names and exact profile lookup, but no public entries collection.
            for (String name : names) {
                Object profile = api.call("UserWhiteList.getByName", roster, name);
                if (profile == null) throw new IOException("No exact profile for whitelist name.");
                Object item = api.call("StoredUserList.get", roster, profile);
                if (item == null || nativeNames.put(item, name) != null) throw new IOException("Ambiguous profile.");
            }
        }
        if (nativeNames.size() != names.length) throw new IOException("Duplicate native entries.");
        if (names.length == 0 && Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) return result;
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > 4194304L) {
            throw new IOException("Invalid whitelist file.");
        }
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            JsonArray saved = new JsonParser().parse(reader).getAsJsonArray();
            if (saved.size() != nativeNames.size()) throw new IOException("Whitelist size mismatch.");
            for (JsonElement element : saved) {
                JsonObject record = element.getAsJsonObject();
                String raw = string(record, "uuid");
                String name = string(record, "name");
                UUID id = UUID.fromString(raw);
                Object live = api.call("StoredUserList.get", roster, key(id, name));
                if (!id.toString().equalsIgnoreCase(raw) || !name.equals(nativeNames.remove(live))
                        || result.put(id, name) != null) throw new IOException("Whitelist mismatch.");
            }
        } catch (RuntimeException failure) {
            if (failure instanceof PublicNames.Missing) throw failure;
            throw new IOException("Cannot verify native whitelist.");
        }
        return result;
    }

    private static String string(JsonObject obj, String key) throws IOException {
        JsonElement value = obj.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
            throw new IOException("Missing whitelist field.");
        }
        return value.getAsString();
    }

    JsonArray entries(boolean reconcile) throws IOException {
        if (reconcile) checkOwnership();
        else if (!replaced().isEmpty()) throw new IOException("Pending ownership change.");
        Map<UUID, String> names = verified();
        if (reconcile) prune(names);
        if (!names.isEmpty()) managed.verifiedOwner(names.keySet().iterator().next());
        if (reconcile && !names.isEmpty()) remember(names);
        JsonArray result = new JsonArray();
        for (Map.Entry<UUID, String> item : names.entrySet()) {
            JsonObject row = new JsonObject();
            row.addProperty("uuid", item.getKey().toString());
            row.addProperty("name", item.getValue());
            row.addProperty("managed", managed.isManaged(item.getKey()));
            result.add(row);
        }
        return result;
    }

    ClaimState checkClaim(UUID id, String name, String owner) throws IOException {
        if (!replaced().isEmpty()) throw new IOException("Pending ownership change.");
        String current = verified().get(id);
        String stored = managed.verifiedOwner(id);
        if (current == null) {
            if (stored != null) throw new IOException("Stale ownership.");
            return ClaimState.MISSING;
        }
        if (!name.equals(current)) return ClaimState.CHANGED;
        if (stored == null) return ClaimState.MANUAL;
        return stored.equals(owner) ? ClaimState.OWNED : ClaimState.OTHER;
    }

    boolean convert(UUID id, String name, String owner) throws IOException {
        if (checkClaim(id, name, null) != ClaimState.MANUAL) return false;
        Object original = entry(id, name);
        managed.claim(id, owner);
        ownedEntries.put(id, original);
        remember(verified());
        return checkClaim(id, name, owner) == ClaimState.OWNED;
    }

    boolean release(UUID id, String name, String owner) throws IOException {
        if (checkClaim(id, name, owner) != ClaimState.OWNED) return false;
        managed.releaseClaim(id, owner);
        ownedEntries.remove(id);
        remember(verified());
        return checkClaim(id, name, owner) == ClaimState.MANUAL;
    }

    private void replace(Object roster, Object profile, Object replacement) throws IOException {
        if (replacement == null) api.call("StoredUserList.remove", roster, profile);
        else api.call("StoredUserList.add", roster, replacement);
        api.call("StoredUserList.save", roster);
        verified();
    }

    JsonObject apply(WhitelistHttp.Change change, BiPredicate<UUID, String> disconnect) {
        UUID id = change.uuid();
        if (!enabled()) return result("error", false, false, false, id, null, "Whitelist disabled.");
        try {
            checkOwnership();
            Map<UUID, String> names = verified();
            prune(names);
            String previous = names.get(id);
            String token = managed.verifiedOwner(id);
            boolean owned = change.owner().equals(token);
            if (change.adopt() && !change.name().equals(previous)) {
                return result("error", owned, false, false, id, previous, "Adoption requires an exact existing entry.");
            }
            if (previous != null && !owned && (!change.adopt() || token != null)) {
                return result("external", false, true, false, id, previous, "The entry is managed externally.");
            }
            if (!change.present() && previous == null) {
                return result("absent", false, true, false, id, null, "Already absent.");
            }
            if (change.present() && owned && change.name().equals(previous)) {
                return result("present", true, true, false, id, previous, "Already managed.");
            }
            if (change.adopt()) {
                managed.put(id, change.owner());
                ownedEntries.put(id, entry(id, previous));
                remember(names);
                return result("present", true, true, false, id, previous, "Existing entry adopted.");
            }
            Object roster = current();
            Object profile = key(id, change.present() ? change.name() : previous);
            Object before = api.call("StoredUserList.get", roster, profile);
            Object after = change.present() ? api.create("UserWhiteListEntry",
                    new Class<?>[]{api.type(profileClass)}, profile) : null;
            managed.change(id, change.owner(), before, after,
                    () -> api.call("StoredUserList.get", roster, profile),
                    (prior, replacement) -> replace(roster, profile, replacement));
            if (after != null) {
                ownedEntries.put(id, after);
                names.put(id, change.name());
                remember(names);
                return result("present", true, true, false, id, change.name(), "Entry verified.");
            }
            ownedEntries.remove(id);
            names.remove(id);
            remember(names);
            boolean kicked = disconnect.test(id, previous);
            return result("absent", false, true, false, id, null, kicked, "Managed entry removed.");
        } catch (ManagedStore.RollbackFailed failure) {
            LOG.warning("PixelTail whitelist rollback unconfirmed. Check server ownership.");
            return result("error", false, false, false, id, null, "Verify whitelist and ownership before retrying.");
        } catch (IOException | RuntimeException failure) {
            LOG.warning("PixelTail roster operation unverified: " + BridgeHooks.reason(failure));
            return result("error", false, false, true, id, null, "Whitelist change unverified.");
        }
    }
}
