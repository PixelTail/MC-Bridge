package cn.pixeltail.whitelist.multi.fabric;

import cn.pixeltail.whitelist.multi.BridgeHooks;
import net.fabricmc.api.DedicatedServerModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;

/** Compiled against the actual event interfaces and runtime mappings of each supported game. */
public final class FabricEntrypoint implements DedicatedServerModInitializer {
    @Override
    public void onInitializeServer() {
        ServerLifecycleEvents.SERVER_STARTED.register(server -> BridgeHooks.handle("started", server, null));
        ServerTickEvents.END_SERVER_TICK.register(server -> BridgeHooks.handle("tick", server, null));
        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) ->
                BridgeHooks.handle("join", server, player(handler)));
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) ->
                BridgeHooks.handle("leave", server, player(handler)));
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> BridgeHooks.handle("stopping", server, null));
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> BridgeHooks.handle("stopped", server, null));
    }

    // Intermediary through 1.21.11 and official names on 26.x. No private access.
    private static Object player(Object handler) {
        for (String field : new String[] {"field_14140", "player"}) {
            try {
                Object value = handler.getClass().getField(field).get(handler);
                if (value != null) return value;
            } catch (ReflectiveOperationException ignored) {
                // Try the next namespace, then let the adapter inspect the public handler API.
            }
        }
        return handler;
    }
}
