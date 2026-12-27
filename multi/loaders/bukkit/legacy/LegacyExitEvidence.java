package cn.pixeltail.whitelist.bukkit;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.bukkit.Server;
import org.bukkit.command.CommandSender;
import org.bukkit.event.Cancellable;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.server.ServerCommandEvent;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Only the 1.7.10 supplement uses this superclass. PaperSpigot v1_7_R4 sets
 * isStopped AFTER stop() returns and its normal and exceptional paths both
 * disable plugins inside stop(). Neither callback nor loop flags suffice alone.
 */
public abstract class LegacyExitEvidence extends JavaPlugin implements Listener {
    private static final String CRAFT = "org.bukkit.craftbukkit.v1_7_R4.CraftServer";
    private static final String SERVER = "net.minecraft.server.v1_7_R4.MinecraftServer";
    private static final String DEDICATED = "net.minecraft.server.v1_7_R4.DedicatedServer";
    private static final String MANAGER = "org.bukkit.plugin.SimplePluginManager";
    private static final AtomicReference<Intent> INTENT = new AtomicReference<>();

    static final class Intent {
        private final Object craft, engine, console;
        private final Thread thread;
        private final long at;
        private final BooleanSupplier valid;

        private Intent(Object craft, Object engine, Object console, long at, BooleanSupplier valid) {
            this.craft = craft;
            this.engine = engine;
            this.console = console;
            this.thread = Thread.currentThread();
            this.at = at;
            this.valid = valid;
        }

        static boolean platform(String version, String craft, String engine) {
            return "1.7.10".equals(version) && CRAFT.equals(craft) && DEDICATED.equals(engine);
        }

        static boolean authorized(Object console, Object sender, String command, boolean permitted, boolean cancelled) {
            return console != null && console == sender && permitted && !cancelled
                    && command != null && "stop".equalsIgnoreCase(command.trim());
        }

        private static boolean frame(StackTraceElement frame, String owner, String name) {
            return owner.equals(frame.getClassName()) && name.equals(frame.getMethodName());
        }

        static Intent capture(Object craft, Object engine, Object console, boolean primary, boolean running,
                boolean stopped, long now, StackTraceElement[] stack, BooleanSupplier valid) {
            if (!primary || !running || stopped || craft == null || engine == null || console == null ||
                    !valid.getAsBoolean()) return null;
            // Only the immediate caller of the nearest event dispatcher is evidence.
            // A plugin firing a nested event cannot borrow an outer console frame.
            for (int i = 0; i + 1 < stack.length; i++) {
                if (frame(stack[i], MANAGER, "callEvent")) {
                    return frame(stack[i + 1], DEDICATED, "aB")
                            ? new Intent(craft, engine, console, now, valid) : null;
                }
            }
            return null;
        }

        ExitEvidence verify(Object currentCraft, Object currentEngine, Object currentConsole,
                boolean primary, boolean running, boolean stopped, long now, StackTraceElement[] stack) {
            long elapsed = now - at;
            if (elapsed < 0 || elapsed >= TimeUnit.SECONDS.toNanos(5) || !primary || thread != Thread.currentThread()
                    || craft != currentCraft || engine != currentEngine || console != currentConsole
                    || running || stopped || !valid.getAsBoolean()) return ExitEvidence.UNKNOWN;
            // The known v1_7_R4 order is run -> stop -> disablePlugins.
            // No line numbers, thread names or partial class names are used.
            for (int i = 0; i + 2 < stack.length; i++) {
                if (frame(stack[i], CRAFT, "disablePlugins")) {
                    if (frame(stack[i + 1], SERVER, "stop") && frame(stack[i + 2], SERVER, "run")) {
                        return ExitEvidence.CLEAN;
                    }
                    break;
                }
            }
            return ExitEvidence.UNKNOWN;
        }
    }

    private static boolean flag(Object engine, String name) throws ReflectiveOperationException {
        Method method = engine.getClass().getMethod(name);
        if (!SERVER.equals(method.getDeclaringClass().getName()) || method.getReturnType() != boolean.class
                || Modifier.isStatic(method.getModifiers())) throw new NoSuchMethodException("Unverified loop state");
        return (Boolean) method.invoke(engine);
    }

    private static boolean cancelled(Object event) {
        // v1_7_R4's event can be rewritten but does not itself implement Cancellable.
        return event instanceof Cancellable && ((Cancellable) event).isCancelled();
    }

    private static boolean valid(Server server, ServerCommandEvent event) {
        CommandSender sender = event.getSender();
        return event.getClass() == ServerCommandEvent.class && sender == server.getConsoleSender()
                && Intent.authorized(server.getConsoleSender(), sender, event.getCommand(),
                sender != null && sender.isOp() && (sender.hasPermission("bukkit.command.stop") ||
                sender.hasPermission("minecraft.command.stop")), cancelled(event));
    }

    /** The v1_7_R4 loader registers public inherited listener methods. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public final void observeLegacyStop(ServerCommandEvent event) {
        if (event.getCommand() == null || !"stop".equalsIgnoreCase(event.getCommand().trim())) return;
        INTENT.set(null);
        try {
            Server server = getServer();
            if (!server.isPrimaryThread() || !valid(server, event)) return;
            Object engine = server.getClass().getMethod("getServer").invoke(server);
            if (!Intent.platform(server.getBukkitVersion().split("-", 2)[0],
                    server.getClass().getName(), engine.getClass().getName())) return;
            Intent intent = Intent.capture(server, engine, server.getConsoleSender(), true,
                    flag(engine, "isRunning"), flag(engine, "isStopped"), System.nanoTime(),
                    Thread.currentThread().getStackTrace(), () -> valid(server, event));
            if (intent != null) {
                INTENT.set(intent);
                // A command that did not stop this tick cannot authorize a later unload.
                server.getScheduler().runTask(this, () -> INTENT.compareAndSet(intent, null));
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            INTENT.set(null);
        }
    }

    static ExitEvidence read(Object craft, String version) {
        Intent intent = INTENT.getAndSet(null);
        ExitEvidence ordinary = ExitEvidence.read(craft, version);
        if (ordinary == ExitEvidence.CRASH) return ordinary;
        // Never reuse the ordinary "running but not stopped" plugin-unload
        // shortcut on 1.7.10. Its exception path can expose the same pair.
        if (intent == null || ordinary != ExitEvidence.UNKNOWN || !(craft instanceof Server)) return ExitEvidence.UNKNOWN;
        try {
            Server server = (Server) craft;
            Object engine = craft.getClass().getMethod("getServer").invoke(craft);
            if (!Intent.platform(version, craft.getClass().getName(), engine.getClass().getName())) return ExitEvidence.UNKNOWN;
            return intent.verify(craft, engine, server.getConsoleSender(), server.isPrimaryThread(),
                    flag(engine, "isRunning"), flag(engine, "isStopped"), System.nanoTime(),
                    Thread.currentThread().getStackTrace());
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            return ExitEvidence.UNKNOWN;
        }
    }
}
