package cn.pixeltail.whitelist.multi.forge;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Isolated callback-contract check. No server, game classes or loader initialization. */
public final class BridgeEventsTest {
    public static final class Input {
        private final String text;

        Input(String text) {
            this.text = text;
        }

        public Input getParseResults() { return this; }
        public Input getReader() { return this; }
        public String getString() { return text; }
    }

    public static void main(String[] args) {
        List<String> events = new ArrayList<>();
        Object server = new Object();
        Object player = new Object();
        BridgeEvents bridge = new BridgeEvents((type, source, context) -> {
            if (source != server) throw new AssertionError("Wrong server");
            boolean session = type.equals("join") || type.equals("leave");
            if (context != (session ? player : null)) throw new AssertionError("Unexpected context");
            events.add(type);
        });
        bridge.tick();
        bridge.player("join", player);
        bridge.started(server);
        bridge.started(server);
        bridge.tick();
        bridge.player("join", player);
        bridge.command(new Input("list"));
        bridge.command(new Input("say run whitelist remove Sample"));
        bridge.command(new Input("whitelist list"));
        bridge.command(new Input("whitelist reload"));
        bridge.command(new Input("whitelist remove"));
        bridge.command(new Input("/minecraft:whitelist add Sample"));
        bridge.command(new Input("execute as @a run whitelist remove Sample"));
        bridge.player("leave", player);
        bridge.stopping();
        bridge.stopping();
        bridge.shuttingDown();
        bridge.tick();
        bridge.stopped();
        bridge.stopped();
        bridge.tick();
        bridge.player("leave", player);
        bridge.started(server);
        bridge.shuttingDown();
        bridge.stopped();
        List<String> expected = Arrays.asList("started", "tick", "join", "whitelist_reload", "whitelist_edit",
                "whitelist_edit", "leave", "stopping", "stopped", "started", "shutting_down", "stopped");
        if (!expected.equals(events)) throw new AssertionError(events);
    }
}
