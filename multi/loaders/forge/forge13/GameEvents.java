package cn.pixeltail.whitelist.multi.forge;

import net.minecraftforge.fml.common.gameevent.TickEvent;
import net.minecraftforge.fml.common.gameevent.PlayerEvent.PlayerLoggedInEvent;
import net.minecraftforge.fml.common.gameevent.PlayerEvent.PlayerLoggedOutEvent;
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
        bridge.player("join", BridgeEvents.read(event, "getPlayer"));
    }

    @SubscribeEvent
    public void leave(PlayerLoggedOutEvent event) {
        bridge.player("leave", BridgeEvents.read(event, "getPlayer"));
    }
}
