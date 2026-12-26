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
