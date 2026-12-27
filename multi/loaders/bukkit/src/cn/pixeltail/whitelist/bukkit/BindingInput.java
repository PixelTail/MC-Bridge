package cn.pixeltail.whitelist.bukkit;

import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** One direct, unchanged player command. A Player sender alone does not establish its origin. */
final class BindingInput {
    static final String ROOT = "qqbind";
    private static final long MAX_AGE = TimeUnit.SECONDS.toNanos(2);
    final Object player;
    final Object event;
    private final String action;
    private final Thread thread;
    private final BooleanSupplier unchanged;
    private final long created;
    private boolean confirmed;
    private boolean consumed;

    BindingInput(Object player, Object event, String action, BooleanSupplier unchanged, long created) {
        this.player = player;
        this.event = event;
        this.action = action;
        this.thread = Thread.currentThread();
        this.unchanged = unchanged;
        this.created = created;
    }

    static String direct(String line) {
        if (line == null || line.length() < 7 || line.length() > 32
                || !line.regionMatches(true, 0, "/qqbind", 0, 7)) return null;
        String[] words = line.substring(1).toLowerCase(Locale.ROOT).split(" +");
        if (words.length == 1 && ROOT.equals(words[0])) return "code";
        if (words.length != 2 || !ROOT.equals(words[0])) return null;
        return "status".equals(words[1]) || "help".equals(words[1]) ? words[1] : null;
    }

    static boolean reserved(String line) {
        if (line == null) return false;
        String root = line.trim().split("\\s+", 2)[0];
        if (root.startsWith("/")) root = root.substring(1);
        return ROOT.equalsIgnoreCase(root.substring(root.lastIndexOf(':') + 1));
    }

    /** All supported loaders fire the preprocess event from one of these network handlers. */
    static boolean fromConnection(StackTraceElement[] frames) {
        return allowedPath(frames, false);
    }

    /** A nested dispatch inside a listener must not consume genuine pending player input. */
    static boolean directDispatch(StackTraceElement[] frames) {
        return allowedPath(frames, true);
    }

    private static boolean allowedPath(StackTraceElement[] frames, boolean dispatch) {
        boolean nativeHandler = false;
        int commands = 0;
        for (StackTraceElement frame : frames) {
            String type = frame.getClassName();
            String method = frame.getMethodName();
            if ((type.endsWith(".CraftPlayer") && ("chat".equals(method) || "performCommand".equals(method)))
                    || BukkitBridge.class.getName().equals(type)) return false;
            if ("org.bukkit.command.PluginCommand".equals(type) && "execute".equals(method)) commands++;
            if (dispatch && ("fireEvent".equals(method) || "callEvent".equals(method))) return false;
            if (type.startsWith("net.minecraft.server.") &&
                    (type.endsWith(".PlayerConnection") || type.endsWith(".ServerGamePacketListenerImpl"))) {
                nativeHandler = true;
            }
        }
        return dispatch ? commands == 1 : nativeHandler && commands == 0;
    }

    boolean confirm(Object observed, Object sender) {
        confirmed = event == observed && player == sender && Thread.currentThread() == thread && unchanged.getAsBoolean();
        return confirmed;
    }

    boolean expired(long now) { return now - created < 0 || now - created >= MAX_AGE; }

    String consume(Object sender, String label, String[] args, long now) {
        if (consumed || !confirmed || player != sender || Thread.currentThread() != thread
                || expired(now) || !ROOT.equalsIgnoreCase(label) || !unchanged.getAsBoolean()) return null;
        consumed = true;
        if (args.length == 0) return "code".equals(action) ? action : null;
        return args.length == 1 && !"code".equals(action) && action.equalsIgnoreCase(args[0]) ? action : null;
    }
}
