package cn.pixeltail.whitelist.multi;

import cn.pixeltail.whitelist.BridgeTelemetry;
import cn.pixeltail.whitelist.ManagedStore;
import cn.pixeltail.whitelist.WhitelistHttp;
import cn.pixeltail.whitelist.WhitelistHttp.ClaimState;
import cn.pixeltail.whitelist.WhitelistHttp.ClaimTarget;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;
import java.util.logging.Logger;

/** Public, descriptor-checked game API. Its state is owned exclusively by the tick thread. */
final class NativeAccess implements WhitelistHttp.Backend {
    private static final Logger LOG = Logger.getLogger("PixelTail");
    private static final UUID SYSTEM = new UUID(0L, 0L);
    private final Object server;
    private final Object list;
    private final PublicNames api;
    private final NativeRoster roster;
    private final NativeCommands commands;
    private final boolean legacyCommand;
    private final boolean suppliedTree;
    private volatile QqBindCommand binding;
    private QqBindCommand.Handler bindingHandler;
    private boolean watchCommands;
    private Object lastDispatcher;
    private final Map<UUID, Object> sessions = new HashMap<>();
    private final Set<String> reported = new HashSet<>();
    private int ticks;
    BridgeTelemetry telemetry;

    NativeAccess(Object server, PublicNames api, ManagedStore managed) throws IOException {
        this.api = api;
        this.server = server;
        list = api.call("MinecraftServer.getPlayerList", server);
        roster = new NativeRoster(server, list, api, managed);
        commands = new NativeCommands(api, server);
        legacyCommand = "1.12.2".equals(api.required("bridge.mc"));
        suppliedTree = !legacyCommand && !api.has("Commands.getDispatcher");
    }

    void startWatching() throws IOException { roster.startWatching(); }
    Path file() { return roster.file; }
    void checkOwnership() throws IOException { roster.checkOwnership(); }
    void beforeEdit() throws IOException { roster.beforeEdit(); }
    void beforeReload() throws IOException { roster.beforeReload(); }
    public String loader() { return api.required("bridge.loader"); }
    public String version() { return api.required("bridge.mc"); }
    public boolean whitelistEnabled() { return roster.enabled(); }
    public boolean supportsWhitelistEnable() { return roster.canEnable(); }
    public boolean supportsWhitelistConvert() { return roster.canClaim() && messaging(); }
    public boolean supportsWhitelistRelease() { return roster.canClaim(); }
    public boolean supportsCommands() { return commands.supported(); }
    public boolean supportsUuidKick() { return supportsCommands() && api.available("ServerPlayer.getGameProfile"); }
    public boolean supportsBindingCommand() {
        QqBindCommand current = binding;
        return current != null && (!suppliedTree || current == BridgeHooks.suppliedCommand());
    }

    void registerBinding(QqBindCommand.Handler handler) {
        try {
            if (!messaging() || !api.available("MinecraftServer.isSameThread")
                    || !api.available("ServerPlayer.getUUID") || !api.available("PlayerList.getPlayer")
                    || !api.available("ServerGamePacketListenerImpl.player")) return;
            if (legacyCommand) {
                for (String key : new String[]{"Commands.commandMap", "LegacyHandler.register",
                        "LegacyCommand.execute", "LegacyCommand.getName", "LegacyCommand.getAliases",
                        "LegacyCommand.getUsage", "LegacyCommand.getTabCompletions",
                        "LegacyCommand.checkPermission", "LegacyCommand.isUsernameIndex"}) {
                    if (!api.available(key)) return;
                }
            } else if (!api.available("CommandSourceStack.getServer")
                    || !api.available("CommandSourceStack.getEntity") || !api.available("Commands.sendCommands")
                    || (!api.available("CommandSourceStack.withSource")
                        && (!api.available("ServerGamePacketListenerImpl.handleChat")
                            || !api.available("CommandSourceStack.withSuppressedOutput")
                            || !api.available("Commands.performCommand")))) {
                return;
            }
            bindingHandler = handler;
            updateBinding();
            watchCommands = binding != null;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            binding = null;
            LOG.warning("PixelTail /qqbind unavailable: " + BridgeHooks.reason(failure));
        }
    }

    private void updateBinding() throws ReflectiveOperationException {
        Object manager = api.call("MinecraftServer.getCommands", server);
        QqBindCommand supplied = suppliedTree ? BridgeHooks.suppliedCommand() : null;
        Object dispatcher = suppliedTree ? (supplied == null ? null : supplied.dispatcher)
                : legacyCommand ? manager : api.call("Commands.getDispatcher", manager);
        if (dispatcher == lastDispatcher) {
            if (binding != null && !binding.current()) binding = null;
            return;
        }
        lastDispatcher = dispatcher;
        binding = null;
        if (dispatcher == null) return;
        QqBindCommand installed = suppliedTree ? supplied
                : legacyCommand ? QqBindCommand.legacy(api, server, dispatcher, bindingHandler)
                : QqBindCommand.register(dispatcher, bindingHandler);
        if (installed == null || !installed.current()) {
            if (reported.add("qqbind")) LOG.warning("PixelTail /qqbind name already in use.");
            return;
        }
        binding = installed;
        // Login sends the native tree automatically. A post-reload insertion
        // must also reach players who were already online before this tick.
        if (!legacyCommand && !suppliedTree) {
            for (Object player : players()) {
                try {
                    if (live(player) != null) api.call("Commands.sendCommands", manager, player);
                } catch (RuntimeException | LinkageError unavailable) {
                    if (reported.add("commandSync")) LOG.warning("PixelTail command tree refresh unavailable.");
                }
            }
        }
    }

    private void warnOnce(String label, RuntimeException failure) {
        if (reported.add(label)) LOG.warning("PixelTail " + label + " unavailable: " + BridgeHooks.reason(failure));
    }

    boolean crashEvidence() {
        return api.available("MinecraftServer.isStopped") && api.available("MinecraftServer.isRunning")
                && Boolean.TRUE.equals(api.call("MinecraftServer.isStopped", server))
                && Boolean.TRUE.equals(api.call("MinecraftServer.isRunning", server));
    }

    Path statsDirectory() {
        if (api.available("MinecraftServer.getWorldPath") && api.available("LevelResource.PLAYER_STATS_DIR")) {
            Object path = api.call("MinecraftServer.getWorldPath", server, api.call("LevelResource.PLAYER_STATS_DIR", null));
            if (path instanceof Path) return (Path) path;
            if (path instanceof File) return ((File) path).toPath();
        }
        // A custom world can have an arbitrary name. Never read another world's stats by guessing.
        try {
            String level = WhitelistHttp.readServerProperties(Paths.get("server.properties"))
                    .getProperty("level-name", "world");
            Path root = Paths.get("").toAbsolutePath().normalize();
            Path child = root.resolve(level).normalize();
            if (child.startsWith(root) && !root.equals(child)) {
                return version().startsWith("26.") ? child.resolve("players/stats") : child.resolve("stats");
            }
        } catch (IOException | RuntimeException unavailable) {
            LOG.fine("No legacy stats directory.");
        }
        return Paths.get("config", "pixeltail-telemetry", "unavailable");
    }

    private Object profile(Object player) {
        return api.call("ServerPlayer.getGameProfile", player);
    }

    private static Object publicProfileProperty(Object value, String modern, String legacy) {
        try {
            Method method;
            try {
                method = value.getClass().getMethod(modern);
            } catch (NoSuchMethodException oldApi) {
                method = value.getClass().getMethod(legacy);
            }
            return method.invoke(value);
        } catch (ReflectiveOperationException failure) {
            throw new PublicNames.Missing("profile." + modern, failure);
        }
    }

    private UUID uuid(Object profile) { return (UUID) publicProfileProperty(profile, "id", "getId"); }
    private String name(Object profile) { return (String) publicProfileProperty(profile, "name", "getName"); }

    private Object live(Object player) {
        if (player == null || !api.type("ServerPlayer").isInstance(player)) return null;
        if (api.available("ServerPlayer.hasDisconnected")
                && Boolean.TRUE.equals(api.call("ServerPlayer.hasDisconnected", player))) return null;
        Object connection = api.call("ServerPlayer.connection", player);
        if (connection == null || (api.available("ServerGamePacketListenerImpl.isAcceptingMessages")
                && !Boolean.TRUE.equals(api.call("ServerGamePacketListenerImpl.isAcceptingMessages", connection)))) {
            return null;
        }
        if (api.available("ServerGamePacketListenerImpl.player")
                && api.call("ServerGamePacketListenerImpl.player", connection) != player) return null;
        if (api.available("ServerGamePacketListenerImpl.connection") && api.available("Connection.isConnected")) {
            Object channel = api.call("ServerGamePacketListenerImpl.connection", connection);
            if (channel == null || !Boolean.TRUE.equals(api.call("Connection.isConnected", channel))) return null;
        }
        return connection;
    }

    private long playTicks(Object player) {
        try {
            Object counters = api.call("ServerPlayer.getStats", player);
            Object key = api.call("Stats.PLAY_TIME", null);
            Object value;
            if (api.available("Stats.CUSTOM")) {
                Object custom = api.call("Stats.CUSTOM", null);
                if (api.available("ServerStatsCounter.getValue")) {
                    value = api.call("ServerStatsCounter.getValue", counters, custom, key);
                } else {
                    value = api.call("ServerStatsCounter.getValueByStat", counters, api.call("StatType.get", custom, key));
                }
            } else {
                value = api.call("ServerStatsCounter.getValueByStat", counters, key);
            }
            return Math.max(-1L, ((Number) value).longValue());
        } catch (RuntimeException unavailable) {
            warnOnce("live game ticks", unavailable);
            return -1L;
        }
    }

    private Collection<?> players() { return (Collection<?>) api.call("PlayerList.getPlayers", list); }

    void playerChanged(Object agent, boolean joined) {
        if (agent == null) return;
        Object player = api.type("ServerPlayer").isInstance(agent) ? agent :
                api.call("ServerGamePacketListenerImpl.player", agent);
        if (player == null) return;
        Object profile = profile(player);
        Object connection = api.call("ServerPlayer.connection", player);
        UUID id = uuid(profile);
        if (joined) {
            if (connection != null && sessions.put(id, connection) != connection) {
                telemetry.join(id, name(profile), playTicks(player));
            }
        } else if (sessions.remove(id, connection)) {
            telemetry.leave(id, name(profile), playTicks(player));
        }
    }

    void tick() {
        if (watchCommands && (ticks % 20 == 0 || (suppliedTree && binding != BridgeHooks.suppliedCommand()))) {
            try {
                updateBinding();
            } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
                binding = null;
                if (reported.add("qqbind")) LOG.warning("PixelTail command tree unavailable: " + BridgeHooks.reason(failure));
            }
        }
        if (++ticks % 20 == 0) {
            try {
                roster.checkOwnership();
            } catch (IOException | RuntimeException failure) {
                if (reported.add("ownership")) LOG.warning("PixelTail ownership check pending: " + BridgeHooks.reason(failure));
            }
        }
    }

    @Override
    public JsonObject status() {
        JsonObject result = WhitelistHttp.Backend.super.status();
        JsonArray players = new JsonArray();
        for (Object player : players()) {
            Object profile = profile(player);
            UUID id = uuid(profile);
            JsonObject row = new JsonObject();
            row.addProperty("uuid", id.toString());
            row.addProperty("name", name(profile));
            Object connection = api.call("ServerPlayer.connection", player);
            if (connection != null && api.available("ServerGamePacketListenerImpl.latency")) {
                row.addProperty("ping_ms", (Number) api.call("ServerGamePacketListenerImpl.latency", connection));
            } else if (api.available("ServerPlayer.latency")) {
                row.addProperty("ping_ms", (Number) api.call("ServerPlayer.latency", player));
            }
            telemetry.onlineRow(row, id, playTicks(player));
            players.add(row);
        }
        result.add("players", players);
        result.addProperty("online_count", players.size());
        if (api.available("PlayerList.getMaxPlayers")) {
            result.addProperty("max_players", (Number) api.call("PlayerList.getMaxPlayers", list));
        }
        String key = api.available("MinecraftServer.getAverageTickTimeNanos")
                ? "MinecraftServer.getAverageTickTimeNanos" : "MinecraftServer.getAverageTickTime";
        if (api.available(key)) {
            double mspt = ((Number) api.call(key, server)).doubleValue();
            if (key.endsWith("Nanos")) mspt /= 1000000.0;
            if (Double.isFinite(mspt) && mspt > 0) result.addProperty("mspt", Math.round(mspt * 100.0) / 100.0);
        }
        Runtime runtime = Runtime.getRuntime();
        result.addProperty("memory_used_mb", (runtime.totalMemory() - runtime.freeMemory()) / 1048576L);
        result.addProperty("memory_max_mb", runtime.maxMemory() / 1048576L);
        return result;
    }

    public boolean enableWhitelist() throws IOException {
        try {
            boolean success = roster.enable();
            if (!success) LOG.warning("PixelTail whitelist switch not confirmed in memory and on disk.");
            return success;
        } catch (PublicNames.Missing missing) {
            warnOnce("whitelist switch", missing);
            throw new IOException("Unavailable native switch.");
        }
    }
    public JsonArray previewEntries() throws IOException { return roster.entries(false); }

    public JsonArray entries() {
        try { return roster.entries(true); }
        catch (IOException failure) { throw new IllegalStateException("Unverified whitelist."); }
    }

    public ClaimState checkClaim(UUID id, String name, String owner) throws IOException {
        return roster.checkClaim(id, name, owner);
    }

    @Override
    public Object bindingPlayer(UUID id, String name) {
        if (id == null || name == null || !Boolean.TRUE.equals(api.call("MinecraftServer.isSameThread", server))) {
            return null;
        }
        Object player = api.call("PlayerList.getPlayer", list, id);
        if (live(player) == null || !id.equals(api.call("ServerPlayer.getUUID", player))) return null;
        Object profile = profile(player);
        return id.equals(uuid(profile)) && name.equals(name(profile)) ? player : null;
    }

    @Override
    public boolean bindingExempt(ClaimTarget target) {
        // An uncertain or replaced session/entry must never be penalized. Check
        // the native operator decision AND the current operator list by UUID.
        try {
            if (target == null || target.player() == null || target.entry() == null
                    || !Boolean.TRUE.equals(api.call("MinecraftServer.isSameThread", server))) return true;
            Object profile = profile(target.player());
            UUID id = uuid(profile);
            String name = name(profile);
            if (bindingPlayer(id, name) != target.player() || roster.entry(id, name) != target.entry()) return true;
            Object key = roster.key(id, name);
            if (!Boolean.FALSE.equals(api.call("PlayerList.isOp", list, key))) return true;
            Object operators = api.call("PlayerList.getOps", list);
            return operators == null || api.call("StoredUserList.get", operators, key) != null;
        } catch (RuntimeException | LinkageError unknown) {
            return true;
        }
    }

    private boolean directLegacyRequest(Object source) {
        // Before withSource existed, require the native player's public packet
        // entry on this synchronous command call. No packet or chat interception.
        if (api.available("CommandSourceStack.withSuppressedOutput")
                && api.call("CommandSourceStack.withSuppressedOutput", source) == source) return false;
        String owner = api.required("class.ServerGamePacketListenerImpl");
        String entry = api.required("ServerGamePacketListenerImpl.handleChat");
        String commandsClass = api.required("class.Commands");
        String perform = api.required("Commands.performCommand");
        int dispatches = 0;
        for (StackTraceElement frame : Thread.currentThread().getStackTrace()) {
            if (commandsClass.equals(frame.getClassName()) && perform.equals(frame.getMethodName())) dispatches++;
            if (owner.equals(frame.getClassName()) && entry.equals(frame.getMethodName())) return dispatches == 1;
        }
        return false;
    }

    private Object directPlayer(Object source) {
        if (legacyCommand) return api.type("ServerPlayer").isInstance(source) ? source : null;
        if (!api.type("CommandSourceStack").isInstance(source)
                || api.call("CommandSourceStack.getServer", source) != server) return null;
        Object player = api.call("CommandSourceStack.getEntity", source);
        if (!api.type("ServerPlayer").isInstance(player)) return null;
        if (api.available("CommandSourceStack.withSource")) {
            Object actual = api.available("ServerPlayer.commandSource")
                    ? api.call("ServerPlayer.commandSource", player) : player;
            // withSource returns this only if the command sender already is
            // this player. A redirected entity alone is never sufficient.
            if (actual == null || api.call("CommandSourceStack.withSource", source, actual) != source) return null;
        } else if (!directLegacyRequest(source)) {
            return null;
        }
        return player;
    }

    interface BindingRequest {
        void request(UUID id, String name, Object player, String action, Consumer<String> reply);
    }

    boolean requestBinding(QqBindCommand registration, Object source, String action,
                           BindingRequest request, Executor gameThread) {
        if (registration == null || registration != binding || !supportsBindingCommand()
                || !Boolean.TRUE.equals(api.call("MinecraftServer.isSameThread", server))) return false;
        if (!suppliedTree) {
            Object manager = api.call("MinecraftServer.getCommands", server);
            Object tree = legacyCommand ? manager : api.call("Commands.getDispatcher", manager);
            if (tree != registration.dispatcher) return false;
        }
        Object player = directPlayer(source);
        if (player == null) return false;
        Object profile = profile(player);
        UUID id = uuid(profile);
        String name = name(profile);
        Object connection = live(player);
        if (connection == null || bindingPlayer(id, name) != player) return false;
        request.request(id, name, player, action, message -> {
            if (message == null || message.isEmpty() || message.length() > 2048) return;
            try {
                gameThread.execute(() -> {
                    try {
                        if (bindingPlayer(id, name) == player && live(player) == connection) {
                            tell(player, message);
                        }
                    } catch (IOException | RuntimeException | LinkageError unavailable) {
                        // No broadcast, log echo or delivery to another login.
                    }
                });
            } catch (RejectedExecutionException stopping) {
                // The bridge is stopping or its bounded queue is full.
            }
        });
        return true;
    }

    public ClaimTarget claimTarget(UUID id, String name) throws IOException {
        if (!whitelistEnabled()) return null;
        Object player = api.call("PlayerList.getPlayer", list, id);
        if (live(player) == null) return null;
        Object profile = profile(player);
        if (!id.equals(uuid(profile)) || !name.equals(name(profile))) return null;
        if (api.available("ServerPlayer.getUUID") && !id.equals(api.call("ServerPlayer.getUUID", player))) return null;
        if (roster.checkClaim(id, name, null) != ClaimState.MANUAL) return null;
        Object entry = roster.entry(id, name);
        return entry == null ? null : new ClaimTarget(player, entry);
    }

    private static boolean same(ClaimTarget a, ClaimTarget b) {
        return a != null && b != null && a.player() == b.player() && a.entry() == b.entry();
    }

    private String privateMessage() {
        return api.available("ServerPlayer.sendSystemMessage") ? "ServerPlayer.sendSystemMessage" : "ServerPlayer.sendMessage";
    }

    private boolean messaging() {
        return api.available(privateMessage()) && api.available("ServerPlayer.connection")
                && (api.available("Component.literal") || api.has("class.TextComponent"));
    }

    private Object text(String value) {
        if (api.available("Component.literal")) return api.call("Component.literal", null, value);
        return api.create("TextComponent", new Class<?>[] {String.class}, value);
    }

    public void promptClaim(ClaimTarget target, String message) throws IOException {
        Object player = target.player();
        Object profile = profile(player);
        if (!same(target, claimTarget(uuid(profile), name(profile)))) throw new IOException("Session changed.");
        tell(player, message);
    }

    private void tell(Object player, String message) throws IOException {
        if (api.available("ServerPlayer.getChatVisibility") && api.available("ChatVisibility.HIDDEN")
                && api.call("ServerPlayer.getChatVisibility", player) == api.call("ChatVisibility.HIDDEN", null)) {
            throw new IOException("System messages disabled.");
        }
        String method = privateMessage();
        if (api.arity(method) == 1) {
            api.call(method, player, text(message));
        } else if (api.arity(method) == 2 && api.argument(method, 1) == UUID.class) {
            api.call(method, player, text(message), SYSTEM);
        } else if (api.arity(method) == 2 && api.argument(method, 1) == Boolean.TYPE) {
            api.call(method, player, text(message), false);
        } else {
            throw new IOException("No private system message path.");
        }
    }

    public boolean convertClaim(UUID id, String name, String owner, ClaimTarget target) throws IOException {
        if (!same(target, claimTarget(id, name))) return false;
        return roster.convert(id, name, owner);
    }

    public boolean releaseClaim(UUID id, String name, String owner) throws IOException {
        return roster.release(id, name, owner);
    }

    private boolean disconnect(UUID id, String name) {
        Object player = api.call("PlayerList.getPlayer", list, id);
        Object connection = live(player);
        if (connection == null || !id.equals(uuid(profile(player)))) return false;
        if (!api.available("PlayerList.isWhiteListed")
                || Boolean.TRUE.equals(api.call("PlayerList.isWhiteListed", list, roster.key(id, name)))) return false;
        api.call("ServerGamePacketListenerImpl.disconnect", connection, text("You are not whitelisted on this server!"));
        return true;
    }

    public JsonObject apply(WhitelistHttp.Change change) {
        return roster.apply(change, this::disconnect);
    }

    @Override
    public JsonObject executeCommand(String command, String actor) {
        return commands.execute(command, actor);
    }
}
