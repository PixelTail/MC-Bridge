package cn.pixeltail.whitelist.multi;

import cn.pixeltail.whitelist.BridgeTelemetry;
import cn.pixeltail.whitelist.CommandPolicy;
import cn.pixeltail.whitelist.ManagedStore;
import cn.pixeltail.whitelist.WhitelistHttp;
import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Properties;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.logging.Logger;

/** One dedicated-server process, one game-thread dispatcher and one verified bridge. */
public final class BridgeHooks implements Executor {
    private static final Logger LOG = Logger.getLogger("PixelTail");
    private static final Path CONFIG = Paths.get("config", "pixeltail-whitelist.properties");
    private static final Path MANAGED = Paths.get("config", "pixeltail-managed.json");
    private static final Path ACTIVITY = Paths.get("config", "pixeltail-telemetry");
    private static volatile BridgeHooks live;
    private static volatile QqBindCommand suppliedCommand;

    private final ArrayBlockingQueue<Runnable> pending = new ArrayBlockingQueue<>(128);
    private final Object server;
    private final NativeAccess backend;
    private final BridgeTelemetry telemetry;
    private final WhitelistHttp bridge;
    private volatile boolean closed;
    private boolean stopping;
    private boolean crashed;
    private long lastWarning;

    private BridgeHooks(Object server, Properties settings) throws IOException {
        this.server = server;
        PublicNames names = new PublicNames();
        if (!names.type("MinecraftServer").isInstance(server)) {
            throw new IOException("Not a dedicated Minecraft server");
        }
        ManagedStore managed = new ManagedStore(MANAGED);
        backend = new NativeAccess(server, names, managed);
        managed.loadAndMigrate(backend.file());
        backend.startWatching();
        backend.registerBinding(BridgeHooks::binding);
        telemetry = new BridgeTelemetry(ACTIVITY, backend.statsDirectory());
        backend.telemetry = telemetry;
        try {
            bridge = new WhitelistHttp(
                    settings.getProperty("bind_address", "127.0.0.1").trim(),
                    Integer.parseInt(settings.getProperty("port", "42170").trim()),
                    settings.getProperty("server_identity", "").trim(),
                    settings.getProperty("token", "").trim(),
                    Boolean.parseBoolean(settings.getProperty("allow_public_bind", "false").trim()),
                    CommandPolicy.fromProperties(settings), this, backend, telemetry);
        } catch (IOException | RuntimeException failure) {
            telemetry.close();
            throw failure;
        }
        LOG.info("PixelTail bridge v2 is listening for " + backend.loader() + " " + backend.version() + ".");
    }

    private static Properties settings() throws IOException {
        if (!Files.isRegularFile(CONFIG)) return null;
        Properties settings = new Properties();
        try (Reader reader = Files.newBufferedReader(CONFIG, StandardCharsets.UTF_8)) {
            settings.load(reader);
            return Boolean.parseBoolean(settings.getProperty("enabled", "false").trim()) ? settings : null;
        }
    }

    /** 26.4+ builds its immutable command trees inside this loader callback, before started. */
    public static synchronized void registerCommands(Object dispatcher) {
        if (dispatcher == null || (suppliedCommand != null && suppliedCommand.dispatcher == dispatcher)) return;
        suppliedCommand = null;
        try {
            if (live == null && settings() == null) return;
            suppliedCommand = QqBindCommand.register(dispatcher, BridgeHooks::binding);
            if (suppliedCommand == null) LOG.warning("PixelTail /qqbind name already in use.");
        } catch (ReflectiveOperationException | IOException | RuntimeException | LinkageError failure) {
            LOG.warning("PixelTail /qqbind registration unavailable: " + reason(failure));
        }
    }

    static QqBindCommand suppliedCommand() {
        return suppliedCommand;
    }

    static boolean binding(QqBindCommand command, Object source, String action) {
        BridgeHooks current = live;
        if (current == null || current.closed || current.stopping || current.crashed) return false;
        try {
            return current.backend.requestBinding(command, source, action, current.bridge::requestBinding, current);
        } catch (RuntimeException | LinkageError failure) {
            // Never log command text, profile, reply payload or private credentials.
            return false;
        }
    }

    private static synchronized void start(Object server) {
        if (live != null || server == null) return;
        try {
            Properties settings = settings();
            if (settings != null) live = new BridgeHooks(server, settings);
        } catch (IOException | RuntimeException | LinkageError failure) {
            LOG.warning("PixelTail bridge could not start: " + reason(failure));
        }
    }

    static String reason(Throwable failure) {
        return failure instanceof PublicNames.Missing ? failure.getMessage() : failure.getClass().getSimpleName();
    }

    @Override
    public void execute(Runnable task) {
        if (closed || !pending.offer(task)) throw new RejectedExecutionException();
        if (closed && pending.remove(task)) throw new RejectedExecutionException();
    }

    /** Entry point shared by the version-specific lifecycle adapters. No network input reaches this method. */
    public static void handle(String event, Object server, Object context) {
        if ("started".equals(event)) {
            start(server);
            return;
        }
        BridgeHooks h = live;
        if (h == null || (server != null && server != h.server)) return;
        try {
            switch (event) {
                case "tick":
                    h.telemetry.tick();
                    h.backend.tick();
                    for (int i = 0; i < 32; i++) {
                        Runnable task = h.pending.poll();
                        if (task == null) break;
                        task.run();
                    }
                    break;
                case "join":
                case "leave":
                    h.backend.playerChanged(context, "join".equals(event));
                    break;
                case "command":
                case "whitelist_edit":
                    if (context == null || (context instanceof String && ((String) context).contains("whitelist"))) {
                        h.backend.beforeEdit();
                    }
                    break;
                case "whitelist_reload":
                    h.backend.beforeReload();
                    break;
                case "stopping":
                    // Fabric invokes its stop callbacks on both normal and exceptional paths.
                    if (h.backend.loader().equals("fabric") && h.backend.crashEvidence()) {
                        h.crashed = true;
                        h.telemetry.crash();
                    } else if (!h.crashed) {
                        h.stopping = true;
                        h.telemetry.stopping();
                    }
                    h.backend.checkOwnership();
                    break;
                case "shutting_down":
                    if (!h.stopping && !h.crashed && h.backend.crashEvidence()) {
                        h.crashed = true;
                        h.telemetry.crash();
                    }
                    break;
                case "crash":
                    h.crashed = true;
                    h.telemetry.crash();
                    break;
                case "stopped":
                    h.shutdown();
                    break;
                default:
                    break;
            }
        } catch (IOException | RuntimeException | LinkageError failure) {
            long now = System.currentTimeMillis();
            if (now - h.lastWarning > 30000L) {
                LOG.warning("PixelTail bridge " + event + " unavailable: " + reason(failure));
                h.lastWarning = now;
            }
        }
    }

    private void shutdown() {
        if (closed) return;
        closed = true;
        live = null;
        suppliedCommand = null;
        try {
            if (!stopping && !crashed && backend.crashEvidence()) {
                telemetry.crash();
                crashed = true;
            }
            backend.checkOwnership();
        } catch (IOException | RuntimeException failure) {
            LOG.warning("PixelTail final verification unavailable: " + reason(failure));
        } finally {
            if (stopping || crashed) bridge.close();
            else bridge.closeUnclean();
            pending.clear();
        }
    }
}
