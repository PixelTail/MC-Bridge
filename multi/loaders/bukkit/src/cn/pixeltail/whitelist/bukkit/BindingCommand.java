package cn.pixeltail.whitelist.bukkit;

import cn.pixeltail.whitelist.WhitelistHttp;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.plugin.Plugin;

/** Capture only direct player input, then let Bukkit's own executor perform the command. */
public final class BindingCommand implements TabExecutor, Listener {
    private final Plugin plugin;
    private final BukkitBridge backend;
    private final BukkitThreads threads;
    private final PluginCommand command;
    private final ConcurrentMap<UUID,BindingInput> inputs = new ConcurrentHashMap<>();
    private volatile WhitelistHttp bridge;
    private volatile boolean closed;

    private BindingCommand(Plugin plugin, BukkitBridge backend, BukkitThreads threads, PluginCommand command) {
        this.plugin = plugin;
        this.backend = backend;
        this.threads = threads;
        this.command = command;
    }

    static BindingCommand install(Plugin plugin, BukkitBridge backend, BukkitThreads threads) {
        // JavaPlugin.getCommand can silently return a namespaced fallback after a collision.
        PluginCommand command = plugin.getServer().getPluginCommand(BindingInput.ROOT);
        if (command == null || command.getPlugin() != plugin || command.getExecutor() != plugin
                || !BindingInput.ROOT.equalsIgnoreCase(command.getName())
                || !BindingInput.ROOT.equalsIgnoreCase(command.getLabel()) || !command.isRegistered()) return null;
        BindingCommand handler = new BindingCommand(plugin, backend, threads, command);
        command.setExecutor(handler);
        command.setTabCompleter(handler);
        plugin.getServer().getPluginManager().registerEvents(handler, plugin);
        return handler;
    }

    void start(WhitelistHttp service) { bridge = service; }

    boolean available() {
        return !closed && plugin.isEnabled() && command.isRegistered() && command.getExecutor() == this
                && command.getPlugin() == plugin && BindingInput.ROOT.equalsIgnoreCase(command.getLabel())
                && plugin.getServer().getPluginCommand(BindingInput.ROOT) == command;
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void capture(PlayerCommandPreprocessEvent event) {
        if (closed || event.isAsynchronous()) return;
        String line = event.getMessage();
        String action = BindingInput.direct(line);
        if (action == null && inputs.isEmpty()) return;
        Player player = event.getPlayer();
        if (!threads.ownsPlayer(player)) return;
        UUID id = player.getUniqueId();
        inputs.remove(id);
        if (action == null || event.isCancelled() || !backend.supportsBindingCommand()
                || !BindingInput.fromConnection(Thread.currentThread().getStackTrace())) return;
        inputs.put(id, new BindingInput(player, event, action,
                () -> !event.isCancelled() && event.getPlayer() == player && line.equals(event.getMessage()),
                System.nanoTime()));
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void confirm(PlayerCommandPreprocessEvent event) {
        if (closed || event.isAsynchronous() || inputs.isEmpty()) return;
        Player player = event.getPlayer();
        if (!threads.ownsPlayer(player)) return;
        UUID id = player.getUniqueId();
        BindingInput input = inputs.get(id);
        if (input != null && !input.confirm(event, player)) inputs.remove(id, input);
    }

    @Override public boolean onCommand(CommandSender sender, Command dispatched, String label, String[] args) {
        WhitelistHttp service = bridge;
        if (!(sender instanceof Player) || dispatched != command || service == null
                || !backend.supportsBindingCommand()) return true;
        Player player = (Player) sender;
        if (!threads.ownsPlayer(player)) return true;
        UUID id = player.getUniqueId();
        BindingInput input = inputs.remove(id);
        String action = input == null ? null : input.consume(player, label, args, System.nanoTime());
        if (action == null || !BindingInput.directDispatch(Thread.currentThread().getStackTrace())) return true;
        String name = player.getName();
        if (backend.ownsLogin(player, id, name)) {
            service.requestBinding(id, name, player, action, reply -> backend.bindingReply(player, id, name, reply));
        }
        return true;
    }

    @Override public List<String> onTabComplete(CommandSender sender, Command cmd, String label, String[] args) {
        // Never fall through to Bukkit's default online-player name suggestions.
        return Collections.emptyList();
    }

    void expire() {
        long now = System.nanoTime();
        inputs.forEach((id, input) -> { if (input.expired(now)) inputs.remove(id, input); });
    }

    void leave(Player player) {
        UUID id = player.getUniqueId();
        BindingInput input = inputs.get(id);
        if (input != null && input.player == player) inputs.remove(id, input);
    }

    void close() {
        closed = true;
        bridge = null;
        inputs.clear();
        HandlerList.unregisterAll(this);
    }
}
