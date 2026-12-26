package cn.pixeltail.whitelist;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import java.io.IOException;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Durable sidecar ledger of whitelist UUIDs managed by PixelTail.
 * Keeping ownership in a dedicated sidecar eliminates Mixins, private-field reflection,
 * and byte-level conflicts with vanilla '/whitelist' operations.
 */
public final class ManagedStore {
    private static final Gson JSON = new GsonBuilder().setPrettyPrinting().create();
    private static final int MAX_BYTES = 4 * 1024 * 1024;
    private final Path sidecarFile;
    private final Map<String, String> owners = new LinkedHashMap<>();
    private boolean pendingRemoval;

    public ManagedStore(Path sidecarFile) {
        this.sidecarFile = sidecarFile.toAbsolutePath().normalize();
    }

    public synchronized void loadAndMigrate(Path vanillaWhitelistFile) throws IOException {
        owners.clear();
        pendingRemoval = false;
        if (Files.isRegularFile(sidecarFile, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.size(sidecarFile) > MAX_BYTES) {
                throw new IOException("Managed ownership file exceeds size limit.");
            }
            String text = BridgeCompat.readUtf8(sidecarFile, MAX_BYTES);
            if (text.codePoints().anyMatch(c -> !Character.isWhitespace(c))) {
                JsonObject root = BridgeCompat.parse(text).getAsJsonObject();
                JsonObject entries = root.has("owners") && root.get("owners").isJsonObject()
                        ? root.getAsJsonObject("owners")
                        : root;
                for (Map.Entry<String, JsonElement> item : entries.entrySet()) {
                    if (item.getValue() != null && item.getValue().isJsonPrimitive()) {
                        String uuid = normalizeUuid(item.getKey());
                        String token = item.getValue().getAsString();
                        if (uuid != null && WhitelistHttp.OWNER.matcher(token).matches()) {
                            owners.put(uuid, token);
                        }
                    }
                }
            }
        }
        // Seamlessly import legacy inline 'pixeltail_owner' markers from v0.2.0 whitelist.json if present.
        if (vanillaWhitelistFile != null && Files.isRegularFile(vanillaWhitelistFile, LinkOption.NOFOLLOW_LINKS)
                && Files.size(vanillaWhitelistFile) <= MAX_BYTES) {
            boolean imported = false;
            try {
                JsonElement parsed = BridgeCompat.parse(
                        BridgeCompat.readUtf8(vanillaWhitelistFile, MAX_BYTES));
                if (parsed.isJsonArray()) {
                    for (JsonElement el : parsed.getAsJsonArray()) {
                        if (!el.isJsonObject()) {
                            continue;
                        }
                        JsonObject row = el.getAsJsonObject();
                        if (row.has("uuid") && row.has(OwnedEntry.FIELD)
                                && row.get("uuid").isJsonPrimitive()
                                && row.get(OwnedEntry.FIELD).isJsonPrimitive()) {
                            String uuid = normalizeUuid(row.get("uuid").getAsString());
                            String token = row.get(OwnedEntry.FIELD).getAsString();
                            if (uuid != null && WhitelistHttp.OWNER.matcher(token).matches()
                                    && !owners.containsKey(uuid)) {
                                owners.put(uuid, token);
                                imported = true;
                            }
                        }
                    }
                }
            } catch (RuntimeException ignored) {
                // Vanilla whitelist parsing is handled by the server itself.
            }
            if (imported) {
                save();
            }
        }
    }

    public synchronized String ownerOf(UUID uuid) {
        return owners.get(uuid.toString().toLowerCase(Locale.ROOT));
    }

    public synchronized boolean isManaged(UUID uuid) {
        return ownerOf(uuid) != null;
    }

    /**
     * Pure read for claim receipts. Do not repair, normalize away an unrecognized
     * entry or flush pending changes. A later write replaces the entire sidecar,
     * so all owners must still agree with the file loaded by this server.
     */
    public synchronized String verifiedOwner(UUID id) throws IOException {
        if (pendingRemoval || !owners.equals(readOwners())) {
            throw new IOException("Cannot verify whitelist ownership.");
        }
        return ownerOf(id);
    }

    public synchronized void claim(UUID id, String token) throws IOException {
        if (!WhitelistHttp.OWNER.matcher(token).matches() || verifiedOwner(id) != null) {
            throw new IOException("Expected an unmanaged whitelist entry.");
        }
        put(id, token);
        if (!token.equals(verifiedOwner(id))) {
            throw new IOException("Cannot confirm the new owner.");
        }
    }

    public synchronized void releaseClaim(UUID id, String token) throws IOException {
        if (!WhitelistHttp.OWNER.matcher(token).matches() || !token.equals(verifiedOwner(id))) {
            throw new IOException("Expected an exact whitelist owner.");
        }
        remove(id);
        if (verifiedOwner(id) != null) {
            throw new IOException("Cannot confirm manual management.");
        }
    }

    private Map<String, String> readOwners() throws IOException {
        if (Files.notExists(sidecarFile, LinkOption.NOFOLLOW_LINKS)) {
            return Collections.emptyMap();
        }
        if (!Files.isRegularFile(sidecarFile, LinkOption.NOFOLLOW_LINKS)
                || Files.size(sidecarFile) > MAX_BYTES) {
            throw new IOException("Invalid ownership sidecar.");
        }
        String text = BridgeCompat.readUtf8(sidecarFile, MAX_BYTES);
        try (JsonReader reader = new JsonReader(new StringReader(text))) {
            Map<String, String> result = new HashMap<>();
            boolean schema = false;
            boolean nested = false;
            reader.beginObject();
            while (reader.hasNext()) {
                String key = reader.nextName();
                if ("schema".equals(key) && !schema && reader.peek() == JsonToken.NUMBER
                        && "1".equals(reader.nextString())) {
                    schema = true;
                } else if ("owners".equals(key) && !nested && result.isEmpty()) {
                    nested = true;
                    reader.beginObject();
                    while (reader.hasNext()) {
                        readOwner(reader, reader.nextName(), result);
                    }
                    reader.endObject();
                } else if (!schema && !nested) {
                    // The original sidecar consisted of a flat UUID -> token map.
                    readOwner(reader, key, result);
                } else {
                    throw new IOException("Unexpected ownership field.");
                }
            }
            reader.endObject();
            if (reader.peek() != JsonToken.END_DOCUMENT || (schema && !nested)) {
                throw new IOException("Incomplete ownership sidecar.");
            }
            return result;
        } catch (RuntimeException invalid) {
            throw new IOException("Invalid ownership sidecar.");
        }
    }

    private static void readOwner(JsonReader reader, String key, Map<String, String> result) throws IOException {
        String uuid = normalizeUuid(key);
        if (!key.equalsIgnoreCase(uuid) || reader.peek() != JsonToken.STRING) {
            throw new IOException("Invalid ownership entry.");
        }
        String token = reader.nextString();
        if (!WhitelistHttp.OWNER.matcher(token).matches() || result.putIfAbsent(uuid, token) != null) {
            throw new IOException("Invalid or repeated ownership entry.");
        }
    }

    public synchronized void put(UUID uuid, String ownerToken) throws IOException {
        String key = uuid.toString().toLowerCase(Locale.ROOT);
        String previous = owners.put(key, ownerToken);
        if (!ownerToken.equals(previous)) {
            try {
                save();
            } catch (IOException | RuntimeException failure) {
                if (previous == null) {
                    owners.remove(key);
                } else {
                    owners.put(key, previous);
                }
                throw failure;
            }
        }
    }

    public synchronized void remove(UUID uuid) throws IOException {
        String key = uuid.toString().toLowerCase(Locale.ROOT);
        if (owners.containsKey(key)) {
            String previous = owners.remove(key);
            try {
                save();
            } catch (IOException | RuntimeException failure) {
                owners.put(key, previous);
                throw failure;
            }
        }
    }

    /** An external edit supersedes our grant even if a locked sidecar cannot yet be updated. */
    public synchronized void relinquish(Set<String> ids) throws IOException {
        pendingRemoval |= owners.keySet().removeAll(ids);
        flushRemovals();
    }

    public synchronized void pruneMissing(Set<String> liveLowercaseUuids) throws IOException {
        pendingRemoval |= owners.keySet().removeIf(uuid -> !liveLowercaseUuids.contains(uuid));
        flushRemovals();
    }

    /** Retry a manual ownership removal at the next check and before a clean shutdown. */
    public synchronized void flushRemovals() throws IOException {
        if (pendingRemoval) {
            save();
        }
    }

    @FunctionalInterface
    public interface NativeWrite<E> {
        /** Replace the given native entry and save. Null represents absence. */
        void replace(E expected, E replacement) throws IOException;
    }

    public static final class RollbackFailed extends IOException {
        private RollbackFailed(Throwable original, Throwable rollback) {
            super("Native whitelist rollback could not be verified.", original);
            addSuppressed(rollback);
        }
    }

    /**
     * Called on the game thread after checking the disk and live roster. Never adopt here.
     * Compare exact object identity so a different entry with the same UUID or name is
     * never removed by compensation. Native writers must use a checked save.
     */
    public synchronized <E> void change(UUID id, String token, E before, E after,
            Supplier<E> current, NativeWrite<E> writer) throws IOException {
        String owner = ownerOf(id);
        if (before == after || current.get() != before
                || (before == null ? owner != null : !token.equals(owner))) {
            throw new IOException("The verified entry or its ownership changed.");
        }
        try {
            writer.replace(before, after);
            if (current.get() != after) {
                throw new IOException("Native whitelist change was not applied.");
            }
            if (after == null) {
                remove(id);
            } else {
                put(id, token);
            }
        } catch (IOException | RuntimeException failure) {
            try {
                if (current.get() == after) {
                    writer.replace(after, before);
                }
                if (current.get() != before) {
                    throw new IOException("Another entry replaced the native whitelist change.");
                }
            } catch (IOException | RuntimeException rollback) {
                RollbackFailed unverified = new RollbackFailed(failure, rollback);
                try {
                    // A conflicted replacement cannot inherit an old ownership token.
                    if (current.get() != before) {
                        relinquish(Collections.singleton(id.toString()));
                    }
                } catch (IOException | RuntimeException cleanup) {
                    unverified.addSuppressed(cleanup);
                }
                throw unverified;
            }
            if (failure instanceof IOException) {
                throw (IOException) failure;
            }
            throw new IOException("Native whitelist change failed.", failure);
        }
    }

    public synchronized Map<String, String> snapshot() {
        return new HashMap<>(owners);
    }

    private void save() throws IOException {
        Path parent = sidecarFile.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        JsonObject root = new JsonObject();
        root.addProperty("schema", 1);
        JsonObject map = new JsonObject();
        for (Map.Entry<String, String> entry : owners.entrySet()) {
            map.addProperty(entry.getKey(), entry.getValue());
        }
        root.add("owners", map);
        byte[] content = (JSON.toJson(root) + "\n").getBytes(StandardCharsets.UTF_8);
        if (content.length > MAX_BYTES) {
            throw new IOException("Managed ownership file exceeds size limit.");
        }

        Path temp = Files.createTempFile(parent, ".pixeltail-managed-", ".tmp");
        boolean moved = false;
        try {
            try (FileChannel channel = FileChannel.open(temp, StandardOpenOption.WRITE)) {
                ByteBuffer buffer = ByteBuffer.wrap(content);
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
                channel.force(true);
            }
            try {
                Files.move(temp, sidecarFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temp, sidecarFile, StandardCopyOption.REPLACE_EXISTING);
            }
            moved = true;
            pendingRemoval = false;
        } finally {
            if (!moved) {
                Files.deleteIfExists(temp);
            }
        }
    }

    private static String normalizeUuid(String text) {
        try {
            return UUID.fromString(text).toString().toLowerCase(Locale.ROOT);
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }
}
