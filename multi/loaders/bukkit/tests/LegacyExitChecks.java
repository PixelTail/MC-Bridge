package cn.pixeltail.whitelist.bukkit;

import cn.pixeltail.whitelist.bukkit.LegacyExitEvidence.Intent;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.bukkit.event.EventHandler;
import org.bukkit.event.server.ServerCommandEvent;

/** Pure synthetic signal checks. Loading the staged entry point does not start a server. */
public final class LegacyExitChecks {
    private static final String CRAFT = "org.bukkit.craftbukkit.v1_7_R4.CraftServer";
    private static final String SERVER = "net.minecraft.server.v1_7_R4.MinecraftServer";
    private static final String ENGINE = "net.minecraft.server.v1_7_R4.DedicatedServer";
    private static final String MANAGER = "org.bukkit.plugin.SimplePluginManager";
    private static final Object craft = new Object(), console = new Object(), engine = new Object();
    private static int checks;

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
        checks++;
    }

    private static StackTraceElement frame(String owner, String name) {
        return new StackTraceElement(owner, name, null, -1);
    }

    private static final StackTraceElement[] COMMAND = {
        frame(MANAGER, "callEvent"), frame(ENGINE, "aB")
    };
    private static final StackTraceElement[] SHUTDOWN = {
        frame(CRAFT, "disablePlugins"), frame(SERVER, "stop"), frame(SERVER, "run")
    };

    private static Intent observe(BooleanSupplier valid) {
        return Intent.capture(craft, engine, console, true, true, false, 100, COMMAND, valid);
    }

    private static ExitEvidence finish(Intent intent, boolean running, boolean stopped, StackTraceElement[] stack) {
        return intent.verify(craft, engine, console, true, running, stopped, 101, stack);
    }

    public static void main(String[] args) throws Exception {
        Class<?> entry = Class.forName("cn.pixeltail.whitelist.bukkit.WhitelistPlugin", false,
                LegacyExitChecks.class.getClassLoader());
        check(entry.getSuperclass() == LegacyExitEvidence.class, "listener must be bound only to the staged legacy artifact");
        check(entry.getMethod("observeLegacyStop", ServerCommandEvent.class).isAnnotationPresent(EventHandler.class),
                "server command listener is publicly inherited");
        check(Intent.platform("1.7.10", CRAFT, ENGINE), "exact implementation");
        check(!Intent.platform("1.8.8", CRAFT, ENGINE) && !Intent.platform("1.7.10", CRAFT, "other"),
                "no adjacent or guessed host");
        check(Intent.authorized(console, console, "stop", true, false), "local operator event");
        check(!Intent.authorized(console, new Object(), "stop", true, false), "proxy is not the actual local console");
        check(!Intent.authorized(console, console, "stop", false, false), "missing permission");
        check(!Intent.authorized(console, console, "stop", true, true), "cancelled stop");
        check(!Intent.authorized(console, console, "stop now", true, false), "not a bare stop command");
        check(!Intent.authorized(console, console, "", true, false), "rewritten legacy command");
        check(Intent.capture(craft,engine,console,false,true,false,100,COMMAND,()->true)==null,"wrong thread at event");
        check(Intent.capture(craft,engine,console,true,false,false,100,COMMAND,()->true)==null,"already stopping");
        check(Intent.capture(craft,engine,console,true,true,true,100,COMMAND,()->true)==null,"already stopped");
        StackTraceElement[] nested = {frame(MANAGER,"callEvent"), frame("other","fire"),
                frame(MANAGER,"callEvent"), frame(ENGINE,"aB")};
        check(Intent.capture(craft,engine,console,true,true,false,100,nested,()->true)==null, "synthetic nested callback");
        check(Intent.capture(craft,engine,console,true,true,false,100,new StackTraceElement[0],()->true)==null,
                "missing dispatch evidence");
        Intent intent = observe(()->true);
        check(intent != null && finish(intent,false,false,SHUTDOWN)==ExitEvidence.CLEAN,"v1_7_R4 shutdown ordering");
        check(finish(intent,true,false,SHUTDOWN)==ExitEvidence.UNKNOWN,"exception branch still running");
        check(finish(intent,false,true,SHUTDOWN)==ExitEvidence.UNKNOWN,"inconsistent lifecycle");
        check(finish(intent,false,false,new StackTraceElement[0])==ExitEvidence.UNKNOWN,"missing native stop");
        check(finish(intent,false,false,new StackTraceElement[]{frame(CRAFT,"disablePlugins"),
                frame(SERVER,"stop"),frame("external","run")})==ExitEvidence.UNKNOWN,"wrong callback");
        check(intent.verify(new Object(),engine,console,true,false,false,101,SHUTDOWN)==ExitEvidence.UNKNOWN,
                "wrong Bukkit server");
        check(intent.verify(craft,new Object(),console,true,false,false,101,SHUTDOWN)==ExitEvidence.UNKNOWN,
                "wrong native server");
        check(intent.verify(craft,engine,new Object(),true,false,false,101,SHUTDOWN)==ExitEvidence.UNKNOWN,
                "console was replaced");
        check(intent.verify(craft,engine,console,true,false,false,100+TimeUnit.SECONDS.toNanos(5),SHUTDOWN)
                ==ExitEvidence.UNKNOWN,"stale command");
        check(intent.verify(craft,engine,console,false,false,false,101,SHUTDOWN)==ExitEvidence.UNKNOWN,
                "secondary thread cannot close cleanly");
        boolean[] unchanged = {true};
        Intent replaced = observe(()->unchanged[0]);
        unchanged[0] = false;
        check(finish(replaced,false,false,SHUTDOWN)==ExitEvidence.UNKNOWN,"late cancellation or rewrite");
        check(LegacyExitEvidence.read(craft,"1.7.10")==ExitEvidence.UNKNOWN,"no event");
        check(ExitEvidence.classify(null,null,false,false)==ExitEvidence.UNKNOWN,"generic semantics unchanged");
        System.out.println("Legacy exit: " + checks + " synthetic checks passed");
    }
}
