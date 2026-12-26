package cn.pixeltail.whitelist.bukkit;

import cn.pixeltail.whitelist.ManagedStore;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

/** Single-use evidence for an observed, unmodified native /whitelist reload. */
final class ReloadProof {
    private static final Pattern COMMAND = Pattern.compile("(?i)/?(?:minecraft:)?whitelist +reload");
    private final NativeList.Capture before;
    private final Map<String,String> owners;
    private final long epoch;
    private final long deadline;
    private final BooleanSupplier stillReload;
    private boolean consumed;

    static boolean matches(String command) {
        return command != null && command.length() <= 80 && COMMAND.matcher(command.trim()).matches();
    }

    private ReloadProof(NativeList.Capture before, Map<String,String> owners, long epoch, BooleanSupplier signal) {
        this.before = before;
        this.owners = owners;
        this.epoch = epoch;
        this.stillReload = signal;
        deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    }

    static ReloadProof begin(NativeList list, ManagedStore store, Map<UUID,Object> tracked,
            long epoch, BooleanSupplier signal) throws IOException {
        if (tracked.isEmpty() || !signal.getAsBoolean()) return null;
        NativeList.Capture before = list.capture();
        // verifiedOwner checks the entire file, not only the requested key.
        store.verifiedOwner(tracked.keySet().iterator().next());
        Map<String,String> owners = store.snapshot();
        if (owners.size() != tracked.size()) throw new IOException("Unverified prior ownership");
        for (Map.Entry<UUID,Object> item : tracked.entrySet()) {
            NativeList.Entry nativeEntry = before.entries.get(item.getKey());
            if (nativeEntry == null || nativeEntry.nativeEntry != item.getValue()
                    || !owners.containsKey(item.getKey().toString())) throw new IOException("Detached prior entry");
        }
        return new ReloadProof(before, owners, epoch, signal);
    }

    /**
     * An edited source file does not prove continuity even if only one name
     * changed. Reject the whole reload exception in that case. The normal
     * identity check will relinquish only entries whose native object changed.
     */
    boolean rebind(NativeList list, ManagedStore store, Map<UUID,Object> tracked, long currentEpoch)
            throws IOException {
        if (consumed) return false;
        consumed = true;
        if (epoch != currentEpoch || System.nanoTime() - deadline >= 0 || !stillReload.getAsBoolean()) return false;
        NativeList.Capture after = list.capture();
        if (!before.sameFile(after) || !before.entries.keySet().equals(after.entries.keySet())) return false;
        if (tracked.size() != owners.size() || tracked.isEmpty()) return false;
        store.verifiedOwner(tracked.keySet().iterator().next());
        if (!owners.equals(store.snapshot())) return false;
        Map<UUID,Object> replacements = new HashMap<>();
        for (NativeList.Entry old : before.entries.values()) {
            NativeList.Entry latest = after.entries.get(old.id);
            if (!old.name.equals(latest.name) || old.nativeEntry == latest.nativeEntry) return false;
            if (owners.containsKey(old.id.toString())) {
                if (tracked.get(old.id) != old.nativeEntry) return false;
                replacements.put(old.id, latest.nativeEntry);
            }
        }
        if (replacements.size() != tracked.size()) return false;
        tracked.putAll(replacements);
        return true;
    }
}
