package cn.pixeltail.whitelist.multi.forge;

import net.minecraftforge.event.GameShuttingDownEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.entity.player.PlayerEvent.PlayerLoggedInEvent;
import net.minecraftforge.event.entity.player.PlayerEvent.PlayerLoggedOutEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;

public final class GameEvents {
    private final BridgeEvents bridge;

    GameEvents(BridgeEvents bridge) {
        this.bridge = bridge;
    }

    @SubscribeEvent
    public void tick(TickEvent.ServerTickEvent event) {
        if (event.phase == TickEvent.Phase.END) bridge.tick();
    }

    @SubscribeEvent
    public void join(PlayerLoggedInEvent event) {
        bridge.player("join", BridgeEvents.read(event, "getEntity"));
    }

    @SubscribeEvent
    public void leave(PlayerLoggedOutEvent event) {
        bridge.player("leave", BridgeEvents.read(event, "getEntity"));
    }

    @SubscribeEvent
    public void shuttingDown(GameShuttingDownEvent event) {
        bridge.shuttingDown();
    }
}
