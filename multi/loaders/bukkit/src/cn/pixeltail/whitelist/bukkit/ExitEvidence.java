package cn.pixeltail.whitelist.bukkit;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/** An onDisable callback alone is not evidence of graceful game shutdown. */
enum ExitEvidence {
    CLEAN, CRASH, UNKNOWN;

    static ExitEvidence read(Object craft, String version) {
        try {
            Object nativeServer = craft.getClass().getMethod("getServer").invoke(craft);
            Boolean stopping = flag(craft, "isStopping");
            Boolean abnormal = null;
            try {
                Field marker = nativeServer.getClass().getField("abnormalExit");
                if (marker.getType() != boolean.class || Modifier.isStatic(marker.getModifiers())) return UNKNOWN;
                abnormal = marker.getBoolean(nativeServer);
            } catch (NoSuchFieldException absent) {
                // Older Spigot releases lack an explicit watchdog marker.
            }
            if (Boolean.TRUE.equals(abnormal)) return CRASH;
            Boolean running = flag(nativeServer, "isRunning");
            Boolean stopped = flag(nativeServer, "isStopped");
            // Only the specific Spigot releases below lack all four named
            // signals. Paper/Folia keep their watchdog and loop evidence.
            if (stopping == null && abnormal == null && running == null && stopped == null &&
                    nativeServer.getClass().getName().equals("net.minecraft.server.dedicated.DedicatedServer")) {
                String[] methods = spigotMethods(version, craft.getClass().getName());
                if (methods != null) return spigotExit(nativeServer, methods);
            }
            String mapped = runningMethod(version);
            if (mapped != null && running == null && stopped == null &&
                    nativeServer.getClass().getName().equals("net.minecraft.server.dedicated.DedicatedServer")) {
                // In these specific Paper builds safeShutdown clears the flag
                // returned by u()/v(). ab() reports loop exit separately.
                nativeServer.getClass().getMethod("safeShutdown", boolean.class, boolean.class);
                running = flag(nativeServer, mapped);
                stopped = flag(nativeServer, "ab");
            }
            return classify(stopping, abnormal, running, stopped);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            return UNKNOWN;
        }
    }

    static String[] spigotMethods(String version, String craftType) {
        if (version == null) return null;
        String revision, running, stopped;
        switch (version) {
            case "1.18.2":  revision = "v1_18_R2"; running = "v"; stopped = "ab"; break;
            case "1.19.2":  revision = "v1_19_R1"; running = "u"; stopped = "ab"; break;
            case "1.19.4":  revision = "v1_19_R3"; running = "v"; stopped = "ab"; break;
            case "1.20.1":  revision = "v1_20_R1"; running = "v"; stopped = "ab"; break;
            case "1.20.6":  revision = "v1_20_R4"; running = "x"; stopped = "ag"; break;
            case "1.21.1":  revision = "v1_21_R1"; running = "x"; stopped = "ag"; break;
            case "1.21.11": revision = "v1_21_R7"; running = "z"; stopped = "ai"; break;
            default: return null;
        }
        return ("org.bukkit.craftbukkit." + revision + ".CraftServer").equals(craftType)
                ? new String[]{running, stopped} : null;
    }

    private static Method nativeMethod(Class<?> type, String name, Class<?> result, Class<?>... args)
            throws NoSuchMethodException {
        Method method = type.getMethod(name, args);
        if (!method.getDeclaringClass().getName().equals("net.minecraft.server.MinecraftServer") ||
                method.getReturnType() != result || Modifier.isStatic(method.getModifiers()) ||
                method.isBridge() || method.isSynthetic()) throw new NoSuchMethodException("Unverified Spigot loop method");
        return method;
    }

    private static ExitEvidence spigotExit(Object server, String[] methods) throws ReflectiveOperationException {
        Class<?> type = server.getClass();
        // CommandStop and CraftServer.shutdown call a(boolean), clearing the
        // first flag. Check that API signature only; never invoke a setter.
        nativeMethod(type, "a", void.class, boolean.class);
        Method latch = nativeMethod(type, "hasStopped", boolean.class);
        if (!Modifier.isFinal(latch.getModifiers())) return UNKNOWN;
        return spigotState((Boolean) latch.invoke(server),
                (Boolean) nativeMethod(type, methods[0], boolean.class).invoke(server),
                (Boolean) nativeMethod(type, methods[1], boolean.class).invoke(server));
    }

    static ExitEvidence spigotState(Boolean shutdownEntered, Boolean running, Boolean loopExited) {
        // Both normal and exceptional paths enter stopServer. The latch
        // alone, a running plugin unload, or a partial signal never suffice.
        return Boolean.TRUE.equals(shutdownEntered) && Boolean.FALSE.equals(running)
                && Boolean.TRUE.equals(loopExited) ? CLEAN : UNKNOWN;
    }

    static String runningMethod(String version) {
        if ("1.19.2".equals(version)) return "u";
        if ("1.18.2".equals(version) || "1.19.4".equals(version) || "1.20.1".equals(version)) return "v";
        return null;
    }

    private static Boolean flag(Object source, String methodName) throws ReflectiveOperationException {
        Method method;
        try { method = source.getClass().getMethod(methodName); }
        catch (NoSuchMethodException absent) { return null; }
        if (method.getReturnType() != boolean.class || Modifier.isStatic(method.getModifiers())) return null;
        return (Boolean) method.invoke(source);
    }

    static ExitEvidence classify(Boolean stopping, Boolean abnormal, Boolean running, Boolean stopped) {
        if (Boolean.TRUE.equals(abnormal)) return CRASH;
        if (Boolean.TRUE.equals(stopping) && Boolean.TRUE.equals(stopped) && Boolean.TRUE.equals(running)) {
            return CRASH;
        }
        // Normal shutdown: running was cleared before the server stopped.
        // Plugin-only unload: the game loop is still healthy and not stopping.
        if (Boolean.FALSE.equals(running) && (Boolean.TRUE.equals(stopping) || Boolean.TRUE.equals(stopped))) return CLEAN;
        if (Boolean.TRUE.equals(running) && Boolean.FALSE.equals(stopped) && !Boolean.TRUE.equals(stopping)) return CLEAN;
        return UNKNOWN;
    }
}
