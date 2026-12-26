package cn.pixeltail.whitelist.bukkit;

import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collections;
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
        try (JarFile jar = new JarFile(archive)) {
            for (JarEntry entry : Collections.list(jar.entries())) {
                String path = entry.getName();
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
        Class<?> type = Class.forName(nativeType, false, loader);
        Class<?> item = Class.forName(nativeType + "Entry", false, loader);
        Object list = null;
        for (Constructor<?> constructor : type.getConstructors()) {
            Class<?>[] params = constructor.getParameterTypes();
            if (params.length == 1 && params[0] == File.class) list = constructor.newInstance(file.toFile());
            if (params.length == 2 && params[0] == File.class && params[1].getSimpleName().equals("NotificationService")) {
                list = constructor.newInstance(file.toFile(), null);
            }
        }
        if (list == null) throw new IllegalStateException("Missing native whitelist constructor");
        HostListChecks owner = new HostListChecks(list);
        NativeList nativeList = new NativeList(owner, HostListChecks.class.getMethod("current"), list, item);
        if (!nativeList.verified().isEmpty()) throw new AssertionError("new list already populated");
        Files.write(file, ("[{\"name\":\"TemplateFox\",\"uuid\":\"" + expected + "\"}]").getBytes(StandardCharsets.UTF_8));
        Method load;
        try { load = type.getMethod("load"); }
        catch (NoSuchMethodException obfuscated) { load = type.getMethod("f"); }
        load.invoke(list);
        Map<UUID, NativeList.Entry> rows = nativeList.verified();
        Object profile = nativeList.profile(expected, "TemplateFox");
        Object original = nativeList.current(profile);
        if (rows.size() != 1 || original == null || original != rows.get(expected).nativeEntry ||
                !"TemplateFox".equals(rows.get(expected).name)) throw new AssertionError("identity mismatch");
        load.invoke(list);
        if (nativeList.current(profile) == original) throw new AssertionError("reload must invalidate old reference");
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
            if (nativeList.verified().size() != 1) throw new AssertionError("native remove");
        }
        System.out.println("NATIVE_API_OK " + nativeType + " name+UUID reload=true mutations=" + mutate);
    }
}
