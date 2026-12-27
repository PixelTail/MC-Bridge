package cn.pixeltail.whitelist.bukkit;

import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Public CraftBukkit/Minecraft methods, bound once without an NMS compile dependency.
 * Bukkit's UUID lookup alone may have no name and looking up a name may resolve a
 * different UUID. A write therefore requires a real UUID/name pair constructor,
 * the exact native entry and a verified disk snapshot.
 */
final class NativeList {
    static final class Entry {
        final UUID id;
        final String name;
        final Object nativeEntry;
        final Object profile;

        Entry(UUID id, String name, Object nativeEntry, Object profile) {
            this.id = id;
            this.name = name;
            this.nativeEntry = nativeEntry;
            this.profile = profile;
        }
    }

    private static final int MAX_FILE = 4 * 1024 * 1024;
    private final Object players;
    private final Object list;
    private final Method getList, getEntries, getUser, id, name, get, add, remove, save;
    private final Constructor<?> profileConstructor, entryConstructor;
    final Path file;

    static NativeList connect(Object craft) throws ReflectiveOperationException, IOException {
        Object players = craft.getClass().getMethod("getHandle").invoke(craft);
        Method getter = null;
        for (Method m : players.getClass().getMethods()) {
            String type = m.getReturnType().getSimpleName();
            if (m.getParameterCount() == 0 && !Modifier.isStatic(m.getModifiers())
                    && ("UserWhiteList".equals(type) || "WhiteList".equals(type))) {
                if (getter != null && !getter.equals(m)) throw new NoSuchMethodException("Ambiguous whitelist");
                getter = m;
            }
        }
        if (getter == null) throw new NoSuchMethodException("Missing public whitelist");
        Object list = getter.invoke(players);
        Class<?> type = getter.getReturnType();
        Class<?> item = Class.forName(type.getName() + "Entry", false, type.getClassLoader());
        return new NativeList(players, getter, list, item, craft.getClass().getName());
    }

    NativeList(Object players, Method getter, Object list, Class<?> item) throws ReflectiveOperationException, IOException {
        this(players, getter, list, item, null);
    }

    NativeList(Object players, Method getter, Object list, Class<?> item, String craftType)
            throws ReflectiveOperationException, IOException {
        this.players = players;
        this.list = list;
        this.getList = getter;
        Class<?> type = list.getClass();
        Class<?> profile = null;
        for (Constructor<?> constructor : item.getConstructors()) {
            if (constructor.getParameterCount() != 1) continue;
            Class<?> candidate = constructor.getParameterTypes()[0];
            String simple = candidate.getSimpleName();
            if ("GameProfile".equals(simple) || "NameAndId".equals(simple)) {
                if (profile != null) throw new NoSuchMethodException("Ambiguous profile");
                profile = candidate;
            }
        }
        if (profile == null) throw new NoSuchMethodException("Missing known profile");
        profileConstructor = profile.getConstructor(UUID.class, String.class);
        entryConstructor = item.getConstructor(profile);
        boolean r7 = "org.bukkit.craftbukkit.v1_21_R7.CraftServer".equals(craftType);
        id = r7 ? exact(profile, "a", UUID.class) : method(profile, new String[]{"getId", "id"});
        name = r7 ? exact(profile, "b", String.class) : method(profile, new String[]{"getName", "name"});
        // JsonList#getEntries on older CraftBukkit versions returns name strings,
        // whereas getValues() yields the native objects required for ownership.
        // Spigot's 1.18+ obfuscated layout is recognized as a single contract.
        boolean legacy = type.getSimpleName().equals("WhiteList") &&
                type.getSuperclass().getSimpleName().equals("JsonList");
        boolean obfuscated = legacy && absent(type, "get", Object.class);
        if (r7) {
            // Spigot 1.21.11 R0.2 uses the NameAndId-era JsonList layout.
            // a(NameAndId) only checks membership. Never resolve a mutation
            // by trial, or use the collection-clearing no-argument a().
            Class<?> base = type.getSuperclass();
            Class<?> entryBase = item.getSuperclass();
            if (!obfuscated || !type.getName().equals("net.minecraft.server.players.WhiteList") ||
                    !base.getName().equals("net.minecraft.server.players.JsonList") ||
                    !item.getName().equals("net.minecraft.server.players.WhiteListEntry") ||
                    !entryBase.getName().equals("net.minecraft.server.players.JsonListEntry") ||
                    !profile.getName().equals("net.minecraft.server.players.NameAndId")) {
                throw new NoSuchMethodException("Unverified Spigot whitelist layout");
            }
            getUser = exact(entryBase, "h", Object.class);
            getEntries = exact(base, "e", Collection.class);
            get = exact(base, "c", entryBase, Object.class);
            add = exact(type, "a", boolean.class, item);
            remove = exact(type, "b", boolean.class, profile);
            save = exact(base, "f", void.class);
            exact(type, "a", boolean.class, profile);
            exact(base, "d", boolean.class);
            exact(base, "g", void.class);
        } else if (obfuscated) {
            getUser = method(item, new String[]{"g"});
            getEntries = method(type, new String[]{"d"});
            get = method(type, new String[]{"b"}, Object.class);
            add = overload(type, new String[]{"add","a"}, item, item.getSuperclass());
            remove = overload(type, new String[]{"remove","c"}, profile, Object.class);
            save = method(type, new String[]{"e"});
            if (type.getMethod("f").getReturnType() != void.class ||
                    type.getMethod("c").getReturnType() != boolean.class) throw new NoSuchMethodException("Unknown JsonList");
        } else {
            getUser = method(item, new String[]{"getUser", "getKey", "getProfile"});
            getEntries = method(type, new String[]{"getValues", "getEntries"});
            get = method(type, new String[]{"get", "getEntry"}, Object.class);
            add = overload(type, new String[]{"add", "addEntry"}, item, item.getSuperclass());
            remove = overload(type, new String[]{"remove", "removeEntry"}, profile, Object.class);
            save = method(type, new String[]{"save", "writeChanges", "saveList"});
        }
        Method getFile = r7 ? exact(type.getSuperclass(), "c", File.class) :
                method(type, legacy ? new String[]{"getFile","b","c"} : new String[]{"getFile"});
        if (!Collection.class.isAssignableFrom(getEntries.getReturnType()) || getFile.getReturnType() != File.class
                || id.getReturnType() != UUID.class || name.getReturnType() != String.class
                || !get.getReturnType().isAssignableFrom(item) || !getUser.getReturnType().isAssignableFrom(profile)
                || !mutation(add) || !mutation(remove) || save.getReturnType() != void.class) {
            throw new NoSuchMethodException("Unsupported public whitelist layout");
        }
        file = ((File) getFile.invoke(list)).toPath().toAbsolutePath().normalize();
        if (!"whitelist.json".equalsIgnoreCase(file.getFileName().toString())) throw new IOException("Unexpected list");
    }

    private static Method exact(Class<?> owner, String name, Class<?> result, Class<?>... parameters)
            throws NoSuchMethodException {
        Method method = owner.getMethod(name, parameters);
        if (method.getDeclaringClass() != owner || method.getReturnType() != result ||
                Modifier.isStatic(method.getModifiers()) || method.isSynthetic() || method.isBridge()) {
            throw new NoSuchMethodException("Unexpected native method signature");
        }
        return method;
    }

    private static boolean absent(Class<?> type, String name, Class<?> argument) {
        try { type.getMethod(name, argument); return false; }
        catch (NoSuchMethodException absent) { return true; }
    }

    private static boolean mutation(Method method) {
        return method.getReturnType() == void.class || method.getReturnType() == boolean.class;
    }

    private static Method overload(Class<?> type, String[] aliases, Class<?> actual, Class<?> inherited)
            throws NoSuchMethodException {
        try { return method(type, aliases, actual); }
        catch (NoSuchMethodException missing) { return method(type, aliases, inherited); }
    }

    private static Method method(Class<?> owner, String[] aliases, Class<?>... signature) throws NoSuchMethodException {
        for (String alias : aliases) {
            try {
                Method m = owner.getMethod(alias, signature);
                if (!Modifier.isStatic(m.getModifiers())) return m;
            } catch (NoSuchMethodException ignored) {
                // Try the next known public mapping, never select a mutation by parameter count.
            }
        }
        throw new NoSuchMethodException(owner.getSimpleName() + "." + aliases[0]);
    }

    private Object call(Method method, Object source, Object... args) throws IOException {
        try {
            return method.invoke(source, args);
        } catch (ReflectiveOperationException | RuntimeException error) {
            throw new IOException("Native operation failed", error);
        }
    }

    Object profile(UUID uuid, String value) throws IOException {
        try { return profileConstructor.newInstance(uuid, value); }
        catch (ReflectiveOperationException failure) { throw new IOException("Cannot construct identity", failure); }
    }

    Object create(Object profile) throws IOException {
        try { return entryConstructor.newInstance(profile); }
        catch (ReflectiveOperationException failure) { throw new IOException("Cannot construct entry", failure); }
    }

    Object current(Object profile) throws IOException {
        if (call(getList, players) != list) throw new IOException("Replaced whitelist");
        return call(get, list, profile);
    }

    Entry currentEntry(Object raw) throws IOException {
        Object user = call(getUser, raw);
        UUID uuid = (UUID) call(id, user);
        String value = (String) call(name, user);
        if (uuid == null || value == null || current(user) != raw) {
            throw new IOException("Replaced or invalid whitelist entry");
        }
        return new Entry(uuid, value, raw, user);
    }

    /** Use the same native OP check as CraftPlayer without crossing a Folia region. */
    boolean operator(Entry entry, String version) throws ReflectiveOperationException {
        Class<?> type = players.getClass();
        if (!"net.minecraft.server.dedicated.DedicatedPlayerList".equals(type.getName())) return true;
        Class<?> profile = entry.profile.getClass();
        boolean mapped = "1.19.4".equals(version) || "1.20.1".equals(version);
        if (mapped && !"com.mojang.authlib.GameProfile".equals(profile.getName())) return true;
        Method check = method(type, new String[]{mapped ? "f" : "isOp"}, profile);
        return check.getReturnType() != boolean.class || !Boolean.FALSE.equals(check.invoke(players, entry.profile));
    }

    Map<UUID, Entry> live() throws IOException {
        if (call(getList, players) != list) throw new IOException("Replaced whitelist");
        Map<UUID, Entry> entries = new LinkedHashMap<>();
        for (Object raw : (Collection<?>) call(getEntries, list)) {
            Entry entry = currentEntry(raw);
            if (entries.put(entry.id, entry) != null) {
                throw new IOException("Incomplete native whitelist");
            }
        }
        return entries;
    }

    /** File evidence is kept only across one explicit native reload command. */
    static final class Capture {
        final Map<UUID,Entry> entries;
        private final BasicFileAttributes stamp;
        private final byte[] bytes;
        Capture(Map<UUID,Entry> entries, BasicFileAttributes stamp, byte[] bytes) {
            this.entries = entries;
            this.stamp = stamp;
            this.bytes = bytes;
        }

        boolean sameFile(Capture other) {
            return stamp != null && other.stamp != null && sameStamp(stamp, other.stamp)
                    && Arrays.equals(bytes, other.bytes);
        }
    }

    private static boolean sameStamp(BasicFileAttributes a, BasicFileAttributes b) {
        // fileKey is optional (notably null on Windows); never discard the
        // provider's timestamp precision by converting FileTime to millis.
        return a.isRegularFile() && b.isRegularFile() && a.size() == b.size()
                && Objects.equals(a.fileKey(), b.fileKey()) && a.creationTime().equals(b.creationTime())
                && a.lastModifiedTime().equals(b.lastModifiedTime());
    }

    Map<UUID,Entry> verified() throws IOException { return capture().entries; }

    Capture capture() throws IOException {
        Map<UUID, Entry> entries = live();
        if (entries.isEmpty() && Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) {
            return new Capture(entries, null, null);
        }
        BasicFileAttributes before = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        long length = before.size();
        if (!before.isRegularFile() || length < 0 || length > MAX_FILE) throw new IOException("Invalid whitelist file");
        byte[] bytes = new byte[(int) length + 1];
        try (InputStream input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            int n = 0, count;
            while (n < bytes.length && (count = input.read(bytes, n, bytes.length - n)) > 0) n += count;
            if (n != bytes.length - 1) throw new IOException("Whitelist changed while reading");
        }
        BasicFileAttributes after = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!sameStamp(before,after)) throw new IOException("Whitelist changed while reading");
        String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes, 0, (int) length)).toString();
        verifyFile(text, entries);
        return new Capture(entries, after, bytes);
    }

    static void verifyFile(String text, Map<UUID, Entry> live) throws IOException {
        Set<UUID> seen = new HashSet<>();
        try (JsonReader reader = new JsonReader(new StringReader(text))) {
            reader.beginArray();
            while (reader.hasNext()) {
                reader.beginObject();
                String uuid = null, name = null;
                while (reader.hasNext()) {
                    String key = reader.nextName();
                    if ("uuid".equals(key) || "name".equals(key)) {
                        if (reader.peek() != JsonToken.STRING) throw new IOException("Invalid native identity");
                        if ("uuid".equals(key) && uuid == null) uuid = reader.nextString();
                        else if ("name".equals(key) && name == null) name = reader.nextString();
                        else throw new IOException("Repeated identity field");
                    } else reader.skipValue();
                }
                reader.endObject();
                if (uuid == null || name == null) throw new IOException("Incomplete native identity");
                UUID id = UUID.fromString(uuid);
                Entry entry = live.get(id);
                if (!id.toString().equalsIgnoreCase(uuid) || !seen.add(id) || entry == null || !entry.name.equals(name)) {
                    throw new IOException("Saved whitelist differs from live whitelist");
                }
            }
            reader.endArray();
            if (reader.peek() != JsonToken.END_DOCUMENT || seen.size() != live.size()) {
                throw new IOException("Incomplete saved whitelist");
            }
        } catch (RuntimeException failure) {
            throw new IOException("Invalid whitelist JSON", failure);
        }
    }

    void replace(Object profile, Object expected, Object replacement) throws IOException {
        if (current(profile) != expected) throw new IOException("Concurrent native edit");
        Object result = replacement == null ? call(remove, list, profile) : call(add, list, replacement);
        if (Boolean.FALSE.equals(result) || current(profile) != replacement) throw new IOException("Edit not applied");
        call(save, list);
        verified();
    }
}
