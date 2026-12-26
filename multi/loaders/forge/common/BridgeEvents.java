package cn.pixeltail.whitelist.multi.forge;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/** Loader event adapters use only public APIs. No game symbols cross the bridge boundary. */
final class BridgeEvents {
    interface Sink {
        void handle(String event, Object server, Object context);
    }

    private static final Pattern WHITELIST_EDIT = Pattern.compile(
            "^\\s*/?(?:(?:minecraft:)?execute\\s+.+\\s+run\\s+)?"
            + "(?:minecraft:)?whitelist\\s+(?:add|remove)\\s+\\S");
    private static final Set<String> WARNED = ConcurrentHashMap.newKeySet();
    private static final Pattern RELOAD = Pattern.compile("^\\s*/?(?:minecraft:)?whitelist\\s+reload\\s*$");
    private final Sink sink;
    private Object server;
    private boolean stopping;

    BridgeEvents(Sink sink) {
        this.sink = sink;
    }

    // Event return types include obfuscated Minecraft classes on legacy Forge.
    // Resolve public loader accessors, never game internals or private members.
    static Object read(Object event, String method) {
        if (event == null) return null;
        try {
            return event.getClass().getMethod(method).invoke(event);
        } catch (ReflectiveOperationException | SecurityException | LinkageError unavailable) {
            warn(method);
            return null;
        }
    }

    static void warn(String member) {
        // Never relay the raw command or the exception text from another mod.
        if (WARNED.add(member)) {
            Logger.getLogger("PixelTail").warning("Forge bridge accessor unavailable: " + member);
        }
    }

    void started(Object server) {
        if (server == null || server == this.server) return;
        this.server = server;
        stopping = false;
        sink.handle("started", server, null);
    }

    void tick() {
        if (server != null && !stopping) sink.handle("tick", server, null);
    }

    void player(String event, Object value) {
        if (server != null && value != null) sink.handle(event, server, value);
    }

    void command(Object event) {
        if (server == null) return;
        Object parsed = read(event, "getParseResults");
        if (parsed == null) return;
        // 26.4 switched from Brigadier ParseResults to Minecraft ParseBox.Result.
        Object raw = parsed.getClass().getName().equals("net.minecraft.commands.ParseBox$Result")
                ? read(parsed, "commandString") : read(read(parsed, "getReader"), "getString");
        if (raw instanceof String && WHITELIST_EDIT.matcher((String) raw).find()) whitelistEdit();
        else if (raw instanceof String && RELOAD.matcher((String) raw).matches()) whitelistReload();
    }

    void whitelistReload() {
        if (server != null) sink.handle("whitelist_reload", server, null);
    }

    void whitelistEdit() {
        // The event precedes execution. A canceled or failed edit is not evidence of removal.
        if (server != null) sink.handle("whitelist_edit", server, null);
    }

    void stopping() {
        if (server == null || stopping) return;
        stopping = true;
        sink.handle("stopping", server, null);
    }

    void shuttingDown() {
        // The runtime checks the mapped loop flags. Missing callbacks are not proof of a crash.
        if (server != null && !stopping) sink.handle("shutting_down", server, null);
    }

    void stopped() {
        if (server == null) return;
        try {
            sink.handle("stopped", server, null);
        } finally {
            server = null;
        }
    }
}
