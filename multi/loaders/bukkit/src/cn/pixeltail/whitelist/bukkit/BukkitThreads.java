package cn.pixeltail.whitelist.bukkit;

import java.lang.reflect.Method;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;
import org.bukkit.Server;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

/** Never run a Folia entity operation on the global scheduler or wait on either scheduler. */
final class BukkitThreads implements Executor {
    private final Plugin plugin;
    final boolean folia;
    private final Object global;
    private final Method run, repeat, cancel, scheduler, playerRun, globalThread, playerThread;

    BukkitThreads(Plugin plugin) throws ReflectiveOperationException {
        this.plugin = plugin;
        ClassLoader loader = plugin.getServer().getClass().getClassLoader();
        boolean regional = plugin.getServer().getName().equalsIgnoreCase("Folia");
        try {
            Class.forName("io.papermc.paper.threadedregions.RegionizedServer", false, loader);
            regional = true;
        } catch (ClassNotFoundException notRegional) {
            // Paper also implements the scheduler interfaces; that alone does not identify Folia.
        }
        folia = regional;
        if (folia) {
            Class<?> g = Class.forName("io.papermc.paper.threadedregions.scheduler.GlobalRegionScheduler", false, loader);
            Class<?> e = Class.forName("io.papermc.paper.threadedregions.scheduler.EntityScheduler", false, loader);
            global = Server.class.getMethod("getGlobalRegionScheduler").invoke(plugin.getServer());
            run = g.getMethod("execute", Plugin.class, Runnable.class);
            repeat = g.getMethod("runAtFixedRate", Plugin.class, Consumer.class, long.class, long.class);
            cancel = g.getMethod("cancelTasks", Plugin.class);
            scheduler = Entity.class.getMethod("getScheduler");
            playerRun = e.getMethod("execute", Plugin.class, Runnable.class, Runnable.class, long.class);
            playerThread = Server.class.getMethod("isOwnedByCurrentRegion", Entity.class);
            Class<?> regionalServer = Class.forName("io.papermc.paper.threadedregions.RegionizedServer", false, loader);
            globalThread = Roster.optional(regionalServer, "isGlobalTickThread");
        } else {
            global = null;
            run = repeat = cancel = scheduler = playerRun = globalThread = playerThread = null;
        }
    }

    boolean ownsGlobalState() {
        if (!folia) return plugin.getServer().isPrimaryThread();
        try { return globalThread != null && Boolean.TRUE.equals(globalThread.invoke(null)); }
        catch (ReflectiveOperationException | RuntimeException unavailable) { return false; }
    }

    boolean ownsPlayer(Player player) {
        if (!folia) return plugin.getServer().isPrimaryThread();
        try { return Boolean.TRUE.equals(playerThread.invoke(plugin.getServer(), player)); }
        catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) { return false; }
    }

    @Override public void execute(Runnable job) {
        if (!plugin.isEnabled()) throw new RejectedExecutionException("Plugin is disabled");
        if (!folia) {
            plugin.getServer().getScheduler().runTask(plugin, job);
            return;
        }
        try { run.invoke(global, plugin, job); }
        catch (ReflectiveOperationException failure) { throw new RejectedExecutionException("Global scheduler unavailable", failure); }
    }

    void tick(Runnable job) throws ReflectiveOperationException {
        if (folia) {
            Consumer<Object> task = unused -> job.run();
            repeat.invoke(global, plugin, task, 1L, 1L);
        } else plugin.getServer().getScheduler().runTaskTimer(plugin, job, 1L, 1L);
    }

    void entity(Player player, Runnable job, Runnable retired) {
        if (!plugin.isEnabled()) { retired.run(); return; }
        if (!folia) {
            if (plugin.getServer().isPrimaryThread()) job.run();
            else try { execute(job); }
            catch (RuntimeException | LinkageError unavailable) { retired.run(); }
            return;
        }
        try {
            Object owned = scheduler.invoke(player);
            if (!Boolean.TRUE.equals(playerRun.invoke(owned, plugin, job, retired, 1L))) retired.run();
        } catch (ReflectiveOperationException | RuntimeException unavailable) {
            retired.run();
        }
    }

    void cancel() {
        if (!folia) plugin.getServer().getScheduler().cancelTasks(plugin);
        else try { cancel.invoke(global, plugin); }
        catch (ReflectiveOperationException | RuntimeException ignored) {
            // Plugin disable also retires scheduler work; callbacks recheck stopped.
        }
    }
}
