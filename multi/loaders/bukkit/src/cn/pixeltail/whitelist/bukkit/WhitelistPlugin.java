package cn.pixeltail.whitelist.bukkit;

import cn.pixeltail.whitelist.BridgeTelemetry;
import cn.pixeltail.whitelist.CommandPolicy;
import cn.pixeltail.whitelist.ManagedStore;
import cn.pixeltail.whitelist.WhitelistHttp;
import java.io.IOException;
import java.io.Reader;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Properties;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerKickEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.server.RemoteServerCommandEvent;
import org.bukkit.event.server.ServerCommandEvent;
import org.bukkit.plugin.java.JavaPlugin;

/** One API-only entry point for Bukkit, Spigot, Paper, Purpur and Folia. */
public final class WhitelistPlugin extends JavaPlugin implements Listener {
    private volatile BukkitBridge backend;
    private WhitelistHttp bridge;
    private BukkitThreads threads;
    private BridgeTelemetry telemetry;
    private ManagedStore managed;
    private Method isPaused;
    private int ticks;

    @Override public void onEnable() {
        Path dir = getDataFolder().toPath().toAbsolutePath().normalize();
        Path settings = dir.resolve("bridge.properties");
        if (!Files.isRegularFile(settings, LinkOption.NOFOLLOW_LINKS)) {
            getLogger().info("PixelTail bridge disabled: no bridge.properties.");
            return;
        }
        try {
            Properties conf = new Properties();
            try (Reader reader = Files.newBufferedReader(settings, StandardCharsets.UTF_8)) { conf.load(reader); }
            if (!Boolean.parseBoolean(conf.getProperty("enabled", "false").trim())) return;
            threads = new BukkitThreads(this);
            WorldFiles files = null;
            try { files = WorldFiles.active(getServer()); }
            catch (IOException | ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
                getLogger().warning("Cannot verify both native player directories. Offline world reads disabled.");
            }
            telemetry = new BridgeTelemetry(dir, files == null ? null : files.stats);
            if (files != null) telemetry.history(new PlayerHistory(files));
            managed = new ManagedStore(dir.resolve("managed.json"));
            NativeList nativeList = null;
            try {
                NativeList candidate = NativeList.connect(getServer());
                candidate.verified();
                managed.loadAndMigrate(candidate.file);
                nativeList = candidate;
            } catch (IOException | ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
                getLogger().warning("Cannot verify native whitelist. Mutations and invitations disabled ("
                        + unavailable.getClass().getSimpleName() + ").");
            }
            backend = new BukkitBridge(this, threads, telemetry, nativeList, managed);
            getServer().getPluginManager().registerEvents(this, this);
            backend.watchNativeChanges(this);
            try { backend.installBinding(); }
            catch (RuntimeException | LinkageError unavailable) {
                getLogger().warning("Cannot register the local player command. Binding requests disabled.");
            }
            if (!backend.supportsBindingCommand()) {
                getLogger().warning("/qqbind is unavailable or already registered. Existing commands were left intact.");
            }
            try { isPaused = getServer().getClass().getMethod("isPaused"); }
            catch (NoSuchMethodException absent) { isPaused = null; }
            threads.tick(this::pulse);
            bridge = new WhitelistHttp(conf.getProperty("bind_address","127.0.0.1").trim(),
                    Integer.parseInt(conf.getProperty("port","42170").trim()),
                    conf.getProperty("server_identity","").trim(), conf.getProperty("token","").trim(),
                    false, CommandPolicy.fromProperties(conf), threads, backend, telemetry);
            backend.startBinding(bridge);
            getLogger().info("PixelTail bridge v2 is listening on " + bridge.boundAddress() + ". "
                    + backend.loader() + " " + backend.version() + ", whitelist writes=" + backend.supportsWhitelistApply()
                    + ", enable=" + backend.supportsWhitelistEnable() + ", claims=" + backend.supportsWhitelistConvert()
                    + ", UUID kick=" + backend.supportsUuidKick()
                    + ", qqbind=" + backend.supportsBindingCommand() + ".");
        } catch (IOException | ReflectiveOperationException | RuntimeException | LinkageError error) {
            stop(false);
            getLogger().severe("PixelTail startup failed (" + error.getClass().getSimpleName() + "). Check server API and configuration.");
        }
    }

    private void pulse() {
        BukkitBridge current = backend;
        if (current == null) return;
        current.finishReload();
        if (isPaused != null) try {
            if (Boolean.TRUE.equals(isPaused.invoke(getServer()))) { telemetry.paused(true); return; }
        } catch (ReflectiveOperationException | RuntimeException ignored) { isPaused = null; }
        telemetry.tick();
        current.pulse(ticks++ % 20 == 0);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        BukkitBridge current = backend;
        if (current != null) current.join(event.getPlayer(), true);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onKick(PlayerKickEvent event) {
        BukkitBridge current = backend;
        if (current != null) current.kicked(event.getPlayer(), event.isCancelled());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        BukkitBridge current = backend;
        if (current != null) current.leave(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onConsole(ServerCommandEvent event) {
        BukkitBridge current = backend;
        if (current != null && ReloadProof.matches(event.getCommand())) {
            current.observeReload(event.getSender(), () -> !cancelled(event) && ReloadProof.matches(event.getCommand()));
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onRemote(RemoteServerCommandEvent event) { onConsole(event); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerCommand(PlayerCommandPreprocessEvent event) {
        BukkitBridge current = backend;
        if (current != null && ReloadProof.matches(event.getMessage())) {
            current.observeReload(event.getPlayer(), () -> !event.isCancelled() && ReloadProof.matches(event.getMessage()));
        }
    }

    // ServerCommandEvent was not cancellable in the oldest supported API.
    private static boolean cancelled(Object event) {
        return event instanceof org.bukkit.event.Cancellable && ((org.bukkit.event.Cancellable) event).isCancelled();
    }

    @Override public void onDisable() {
        ExitEvidence exit = backend == null ? ExitEvidence.UNKNOWN : ExitEvidence.read(getServer(), backend.version());
        if (exit == ExitEvidence.CRASH && telemetry != null) telemetry.crash();
        if (exit == ExitEvidence.UNKNOWN && bridge != null) {
            getLogger().warning("Cannot confirm a normal shutdown. Keeping the unfinished instance marker.");
        }
        stop(exit == ExitEvidence.CLEAN);
    }

    private void stop(boolean clean) {
        HandlerList.unregisterAll((Listener) this);
        BukkitBridge current = backend;
        backend = null;
        if (current != null) current.close();
        if (threads != null) threads.cancel();
        if (bridge != null) {
            if (clean) bridge.close(); else bridge.closeUnclean();
            bridge = null;
        } else if (telemetry != null) telemetry.close();
        if (managed != null) try { managed.flushRemovals(); }
        catch (IOException error) { getLogger().severe("Pending whitelist ownership update was not saved."); }
        telemetry = null;
        managed = null;
        threads = null;
    }
}
