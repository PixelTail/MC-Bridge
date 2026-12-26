package cn.pixeltail.whitelist.multi.forge;

import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.event.server.ServerStartedEvent;
import net.minecraftforge.event.server.ServerStoppedEvent;
import net.minecraftforge.event.server.ServerStoppingEvent;

public final class ServerEvents {
    private final BridgeEvents bridge;

    ServerEvents(BridgeEvents bridge) {
        this.bridge = bridge;
    }

    @SubscribeEvent
    public void started(ServerStartedEvent event) {
        bridge.started(BridgeEvents.read(event, "getServer"));
    }

    @SubscribeEvent
    public void stopping(ServerStoppingEvent event) {
        bridge.stopping();
    }

    @SubscribeEvent
    public void stopped(ServerStoppedEvent event) {
        bridge.stopped();
    }
}
