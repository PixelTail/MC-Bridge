package cn.pixeltail.whitelist.bukkit;

import cn.pixeltail.whitelist.WhitelistHttp;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import org.bukkit.Server;

/** Verify the active config and enforcement flag before touching the admission switch. */
final class ServerSwitch {
    private final Server server;
    private final Object dedicated;
    private final Object enforcementReceiver;
    private final Method getProperties, enforce, legacySave;
    private final Field loaded, enforcement;
    private final Path config;

    ServerSwitch(Server server) throws ReflectiveOperationException, IOException {
        this.server = server;
        dedicated = server.getClass().getMethod("getServer").invoke(server);
        Object options = dedicated.getClass().getField("options").get(dedicated);
        Object selected = options.getClass().getMethod("valueOf", String.class).invoke(options, "config");
        if (!(selected instanceof File)) throw new IOException("Cannot verify active server.properties");
        config = ((File) selected).toPath().toAbsolutePath().normalize();
        Method getter = Roster.optional(server.getClass(), "isWhitelistEnforced");
        Object receiver = server;
        if (getter == null && isLegacyEnforcement(server.getBukkitVersion(), dedicated.getClass().getName())) {
            // 1.13.2 DedicatedServer.init passes enforce-whitelist to MinecraftServer.l(boolean).
            // The public getter aQ() reads the very same flag. Never call the setter.
            getter = dedicated.getClass().getMethod("aQ");
            if (getter.getReturnType() != boolean.class || Modifier.isStatic(getter.getModifiers())
                    || !getter.getDeclaringClass().getName().equals("net.minecraft.server.v1_13_R2.MinecraftServer")) {
                throw new NoSuchMethodException("Unrecognized 1.13.2 enforcement getter");
            }
            receiver = dedicated;
        }
        enforce = getter;
        enforcementReceiver = receiver;
        Method properties = null;
        for (Method m : dedicated.getClass().getMethods()) {
            if (m.getParameterCount() == 0 && m.getReturnType().getSimpleName().equals("DedicatedServerProperties")) {
                if (properties != null) throw new NoSuchMethodException("Ambiguous properties getter");
                properties = m;
            }
        }
        if (properties == null) properties = dedicated.getClass().getMethod("getPropertyManager");
        getProperties = properties;
        Class<?> type = properties.getReturnType();
        legacySave = type.getSimpleName().equals("PropertyManager") ? type.getMethod("savePropertiesFile") : null;
        enforcement = enforce == null && legacySave == null ? type.getField("enforceWhitelist") : null;
        Field source = null;
        for (Field field : type.getFields()) {
            if (field.getType() == Properties.class && !Modifier.isStatic(field.getModifiers())) {
                if (source != null) throw new NoSuchFieldException("Ambiguous active properties");
                source = field;
            }
        }
        if (source == null) throw new NoSuchFieldException("No public active properties");
        loaded = source;
        verified();
    }

    static boolean isLegacyEnforcement(String version, String serverType) {
        return ("1.13.2".equals(version) || version != null && version.startsWith("1.13.2-"))
                && "net.minecraft.server.v1_13_R2.DedicatedServer".equals(serverType);
    }

    private Properties verified() throws IOException {
        try {
            Properties disk = WhitelistHttp.readServerProperties(config);
            Object properties = getProperties.invoke(dedicated);
            Object enforcing = enforce != null ? enforce.invoke(enforcementReceiver)
                    : enforcement != null ? enforcement.get(properties) : null;
            if (!disk.equals(loaded.get(properties))) throw new IOException("properties differ");
            if (!String.valueOf(server.hasWhitelist()).equalsIgnoreCase(disk.getProperty("white-list"))) {
                throw new IOException("admission switch differs");
            }
            if (enforcing == null ? disk.containsKey("enforce-whitelist") :
                    !String.valueOf(enforcing).equalsIgnoreCase(disk.getProperty("enforce-whitelist"))) {
                throw new IOException("enforcement differs");
            }
            return disk;
        } catch (ReflectiveOperationException error) {
            throw new IOException("Cannot verify live server settings", error);
        }
    }

    boolean enable() throws IOException {
        Properties before = verified();
        if (!Files.isWritable(config) || server.hasWhitelist()) return false;
        // Bukkit's native setter saves the whitelist switch without invoking
        // the command path (which could kick existing users under enforce-whitelist).
        server.setWhitelist(true);
        if (legacySave != null) try { legacySave.invoke(getProperties.invoke(dedicated)); }
        catch (ReflectiveOperationException error) { throw new IOException("Cannot confirm property save", error); }
        before.setProperty("white-list", "true");
        return server.hasWhitelist() && before.equals(verified());
    }
}
