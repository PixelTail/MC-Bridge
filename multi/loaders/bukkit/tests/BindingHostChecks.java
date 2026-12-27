package cn.pixeltail.whitelist.bukkit;

import cn.pixeltail.whitelist.BridgeTelemetry;
import cn.pixeltail.whitelist.ManagedStore;
import cn.pixeltail.whitelist.WhitelistHttp.ClaimTarget;
import java.io.InputStreamReader;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.logging.Logger;
import org.bukkit.Server;
import org.bukkit.command.CommandMap;
import org.bukkit.command.PluginCommand;
import org.bukkit.command.PluginCommandYamlParser;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginDescriptionFile;
import org.bukkit.plugin.PluginManager;
import org.bukkit.scheduler.BukkitScheduler;

/** Real packaged plugin.yml and legacy Bukkit API with synthetic players and a scheduler. */
public final class BindingHostChecks {
    private static final UUID ID = UUID.fromString("00000000-0000-0000-0000-000000000013");
    private static final String NAME = "RainBird";
    private final Thread main = Thread.currentThread();
    private final ConcurrentLinkedQueue<Runnable> queue = new ConcurrentLinkedQueue<>();
    private final List<String> received = new ArrayList<>();
    private int checks;
    private boolean op, unknown;
    private Player current;
    private PluginCommand registered;
    private Server server;

    private void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
        checks++;
    }

    interface Answer { Object get(String name, Object[] args, Class<?> type); }

    private static <T> T proxy(Class<T> type, Answer answer) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (instance, method, args) -> {
            if ("equals".equals(method.getName())) return args[0] == instance;
            if ("hashCode".equals(method.getName())) return System.identityHashCode(instance);
            if ("toString".equals(method.getName())) return "synthetic";
            return answer.get(method.getName(), args, method.getReturnType());
        }));
    }

    private Player player() {
        return proxy(Player.class, (method, args, type) -> {
            if (Thread.currentThread() != main) throw new AssertionError("off-thread entity call");
            switch (method) {
                case "getName": return NAME;
                case "getUniqueId": return ID;
                case "isOnline": return true;
                case "getStatistic": case "getPing": return 0;
                case "getFirstPlayed": case "getLastLogin": case "getLastSeen": return 1000L;
                case "isOp":
                    if (unknown) throw new IllegalStateException("missing operator state");
                    return op;
                case "sendMessage": received.add((String) args[0]); return null;
                case "getServer": return server;
                default: throw new AssertionError("unexpected player method " + method);
            }
        });
    }

    private Plugin host() throws Exception {
        PluginDescriptionFile description;
        try (InputStreamReader in = new InputStreamReader(
                WhitelistPlugin.class.getResourceAsStream("/plugin.yml"), StandardCharsets.UTF_8)) {
            description = new PluginDescriptionFile(in);
        }
        BukkitScheduler scheduler = proxy(BukkitScheduler.class, (name, args, type) -> {
            if (!"runTask".equals(name)) throw new AssertionError("unexpected scheduler operation");
            queue.add((Runnable) args[1]);
            return null;
        });
        PluginManager manager = proxy(PluginManager.class, (name, args, type) -> {
            if (!"registerEvents".equals(name)) throw new AssertionError("unexpected plugin manager operation");
            return null;
        });
        server = proxy(Server.class, (name, args, type) -> {
            switch (name) {
                case "getName": return "CraftBukkit";
                case "getVersion": return "git-PaperSpigot";
                case "getBukkitVersion": return "1.7.10-R0.1";
                case "hasWhitelist": return true;
                case "getPluginManager": return manager;
                case "getPluginCommand": return registered;
                case "getScheduler": return scheduler;
                case "isPrimaryThread": return Thread.currentThread() == main;
                case "getPlayer": return current;
                case "getOnlinePlayers":
                    return type.isArray() ? new Player[]{current} : Collections.singletonList(current);
                default: throw new AssertionError("unexpected server method " + name);
            }
        });
        return proxy(Plugin.class, (name, args, type) -> {
            switch (name) {
                case "getDescription": return description;
                case "getServer": return server;
                case "getLogger": return Logger.getLogger("fixture");
                case "isEnabled": return true;
                case "getName": return description.getName();
                default: throw new AssertionError("unexpected plugin method " + name);
            }
        });
    }

    private void run() throws Exception {
        Plugin plugin = host();
        PluginCommand command = (PluginCommand) PluginCommandYamlParser.parse(plugin).get(0);
        check("qqbind".equals(command.getName()), "packaged command");
        check(command.register(proxy(CommandMap.class, (n, a, t) -> null)), "command registration");
        BukkitThreads threads = new BukkitThreads(plugin);
        Path root = Files.createDirectories(Paths.get("binding-test"));
        BukkitChecks.StandIn host = new BukkitChecks.StandIn(root.resolve("whitelist.json").toFile());
        BukkitChecks.Row manual = new BukkitChecks.Row(new BukkitChecks.GameProfile(ID, NAME));
        host.add(manual);
        host.save();
        NativeList list = new NativeList(host, BukkitChecks.StandIn.class.getMethod("currentList"),
                                         host, BukkitChecks.Row.class);
        ManagedStore owners = new ManagedStore(root.resolve("managed.json"));
        owners.loadAndMigrate(list.file);
        BridgeTelemetry telemetry = new BridgeTelemetry(root, null);
        BukkitBridge backend = new BukkitBridge(plugin, threads, telemetry, list, owners);
        try {
            current = player();
            check(backend.ownsLogin(current, ID, NAME), "ordinary player does not need a fresh periodic sample");
            backend.join(current, false);
            backend.installBinding();
            check(!backend.supportsBindingCommand(), "missing command disables capability");
            registered = command;
            backend.installBinding();
            check(backend.supportsBindingCommand(), "command installed");
            check(BindingCommand.install(plugin, backend, threads) == null, "never displace another executor");
            check(backend.executeCommand("qqbind status", "test").get("blocked").getAsBoolean(), "remote denied");
            check(backend.executeCommand("pixeltailwhitelist:qqbind", "test").get("blocked").getAsBoolean(),
                    "remote namespace denied");
            check(backend.bindingPlayer(ID, NAME) == current, "same session");
            check(backend.bindingPlayer(ID, "OtherName") == null, "stale name");
            ClaimTarget target = backend.claimTarget(ID, NAME);
            check(target != null && !backend.bindingExempt(target), "known ordinary player");
            op = true;
            check(backend.bindingExempt(target), "operator protected");
            op = false;
            unknown = true;
            check(backend.bindingExempt(target), "operator state unavailable");
            unknown = false;
            check(backend.bindingExempt(null), "missing target");
            registered = null;
            check(!backend.supportsBindingCommand() && backend.bindingExempt(target), "lost command ownership");
            registered = command;
            Player first = current;
            Thread worker = new Thread(() -> backend.bindingReply(first, ID, NAME, "status"));
            worker.start();
            worker.join();
            check(queue.size() == 1 && received.isEmpty(), "reply deferred to game thread");
            queue.remove().run();
            check(received.equals(Collections.singletonList("status")), "private reply to same login");
            Thread delayed = new Thread(() -> backend.bindingReply(first, ID, NAME, "late"));
            delayed.start();
            delayed.join();
            backend.leave(first);
            current = player();
            backend.join(current, false);
            queue.remove().run();
            check(received.size() == 1, "reply never follows a reconnect");
            check(backend.bindingExempt(target), "same UUID replacement protected");
            ClaimTarget second = backend.claimTarget(ID, NAME);
            host.add(new BukkitChecks.Row(new BukkitChecks.GameProfile(ID, NAME)));
            check(backend.bindingExempt(second), "manual replacement protected");
        } finally {
            backend.close();
            telemetry.close();
        }
        check(!backend.supportsBindingCommand(), "disabled bridge");
        System.out.println("Bukkit binding host: " + checks + " checks passed");
    }

    public static void main(String[] args) throws Exception { new BindingHostChecks().run(); }
}
