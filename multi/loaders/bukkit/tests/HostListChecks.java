package cn.pixeltail.whitelist.bukkit;

import cn.pixeltail.whitelist.ManagedStore;
import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * Probe a local, patched server's actual native whitelist class. No server is
 * launched, no plugin or game world is installed, and no existing file may be used.
 */
public final class HostListChecks {
    private final Object list;
    private HostListChecks(Object list) { this.list = list; }
    public Object current() { return list; }

    public static void main(String[] args) throws Exception {
        File archive = new File(args[0]);
        String nativeType = null;
        String craftType = null;
        try (JarFile jar = new JarFile(archive)) {
            for (JarEntry entry : Collections.list(jar.entries())) {
                String path = entry.getName();
                if (path.startsWith("org/bukkit/craftbukkit/") && path.endsWith("/CraftServer.class")) {
                    craftType = path.substring(0, path.length()-6).replace('/', '.');
                }
                if (!path.startsWith("net/minecraft/server/") ||
                        !(path.endsWith("/WhiteList.class") || path.endsWith("/UserWhiteList.class"))) continue;
                if (nativeType != null) throw new IllegalStateException("Ambiguous server classes");
                nativeType = path.substring(0, path.length()-6).replace('/', '.');
            }
        }
        if (nativeType == null) throw new IllegalStateException("Use the patched native server jar");
        Path work = Files.createTempDirectory(Paths.get("."), "native-probe-");
        Path file = work.resolve("whitelist.json");
        UUID expected = UUID.fromString("00000000-0000-0000-0000-000000001254");
        ClassLoader loader = HostListChecks.class.getClassLoader();
        if (nativeType.equals("net.minecraft.server.v1_13_R2.WhiteList")) {
            Class<?> host = Class.forName("net.minecraft.server.v1_13_R2.DedicatedServer", false, loader);
            Method getter = host.getMethod("aQ");
            if (!ServerSwitch.isLegacyEnforcement("1.13.2", host.getName()) || getter.getReturnType() != boolean.class ||
                    !getter.getDeclaringClass().getName().equals("net.minecraft.server.v1_13_R2.MinecraftServer")) {
                throw new AssertionError("unsupported 1.13.2 enforcement getter");
            }
        }
        Class<?> type = Class.forName(nativeType, false, loader);
        Class<?> item = Class.forName(nativeType + "Entry", false, loader);
        boolean r7 = "org.bukkit.craftbukkit.v1_21_R7.CraftServer".equals(craftType);
        int[] notifications = new int[2];
        Object list = null;
        for (Constructor<?> constructor : type.getConstructors()) {
            Class<?>[] params = constructor.getParameterTypes();
            if (params.length == 1 && params[0] == File.class) list = constructor.newInstance(file.toFile());
            if (params.length == 2 && params[0] == File.class && params[1].getSimpleName().equals("NotificationService")) {
                // Spigot's native list calls the public observer *after* its
                // own real save. Count only the expected add/remove notices.
                Object observer = r7 ? Proxy.newProxyInstance(loader, new Class<?>[]{params[1]}, (proxy, method, values) -> {
                    if (values == null || values.length != 1 || !values[0].getClass().getName().equals("net.minecraft.server.players.NameAndId")) {
                        throw new AssertionError("Unexpected notification");
                    }
                    if (method.getName().equals("a")) notifications[0]++;
                    else if (method.getName().equals("b")) notifications[1]++;
                    else throw new AssertionError("Unknown notification");
                    return null;
                }) : null;
                list = constructor.newInstance(file.toFile(), observer);
            }
        }
        if (list == null) throw new IllegalStateException("Missing native whitelist constructor");
        HostListChecks owner = new HostListChecks(list);
        NativeList nativeList = new NativeList(owner, HostListChecks.class.getMethod("current"), list, item, craftType);
        if (!nativeList.verified().isEmpty()) throw new AssertionError("new list already populated");
        Files.write(file, ("[{\"name\":\"TemplateFox\",\"uuid\":\"" + expected + "\"}]").getBytes(StandardCharsets.UTF_8));
        Method load;
        try { load = type.getMethod("load"); }
        catch (NoSuchMethodException obfuscated) { load = type.getMethod(r7 ? "g" : "f"); }
        load.invoke(list);
        Map<UUID, NativeList.Entry> rows = nativeList.verified();
        Object profile = nativeList.profile(expected, "TemplateFox");
        Object original = nativeList.current(profile);
        if (rows.size() != 1 || original == null || original != rows.get(expected).nativeEntry ||
                !"TemplateFox".equals(rows.get(expected).name)) throw new AssertionError("identity mismatch");
        ManagedStore ledger = new ManagedStore(work.resolve("managed.json"));
        ledger.loadAndMigrate(file);
        ledger.claim(expected, "test_ownership_reload");
        Map<UUID,Object> tracked = new HashMap<>();
        tracked.put(expected, original);
        // Inject only the observed command signal. The objects, reload, file,
        // and post-reload equality checks use the host's real implementation.
        ReloadProof proof = ReloadProof.begin(nativeList,ledger,tracked,0,() -> true);
        load.invoke(list);
        if (nativeList.current(profile) == original) throw new AssertionError("reload must invalidate old reference");
        if (!proof.rebind(nativeList, ledger, tracked, 0) || tracked.get(expected) != nativeList.current(profile)
                || !"test_ownership_reload".equals(ledger.verifiedOwner(expected))) {
            throw new AssertionError("valid reload cannot discard ownership");
        }
        if (nativeList.create(profile).getClass() != item) throw new AssertionError("profile constructor");
        // A real Paper event dispatcher requires an actual server. Never fake it
        // or bypass an overridden native mutation for this class-only check.
        boolean mutate = true;
        for (Method m : type.getDeclaredMethods()) {
            if (m.getName().equals("add") || m.getName().equals("remove")) mutate = false;
        }
        if (mutate) {
            Object second = nativeList.profile(new UUID(42, 44), "OtherFox");
            Object entry = nativeList.create(second);
            nativeList.replace(second, null, entry);
            if (nativeList.verified().size() != 2) throw new AssertionError("native add");
            nativeList.replace(second, entry, null);
            if (nativeList.verified().size() != 1 || nativeList.current(profile) != tracked.get(expected)) {
                throw new AssertionError("native remove must preserve the other exact entry");
            }
        }
        if (r7 && (notifications[0] != 1 || notifications[1] != 1)) {
            throw new AssertionError("R7 typed native add/remove were not both confirmed");
        }
        System.out.println("NATIVE_API_OK " + nativeType + " name+UUID reload=true ownership=true mutations=" + mutate);
    }
}
