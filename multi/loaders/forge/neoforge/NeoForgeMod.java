package cn.pixeltail.whitelist.multi.forge;

import cn.pixeltail.whitelist.multi.BridgeHooks;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.CommandEvent;
import net.neoforged.neoforge.event.GameShuttingDownEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent.PlayerLoggedInEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent.PlayerLoggedOutEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

@Mod(value = "pixeltail_whitelist", dist = Dist.DEDICATED_SERVER)
public final class NeoForgeMod {
    private final BridgeEvents bridge = new BridgeEvents(BridgeHooks::handle);

    public NeoForgeMod() {
        NeoForge.EVENT_BUS.register(this);
    }

    @SubscribeEvent
    public void started(ServerStartedEvent event) {
        bridge.started(BridgeEvents.read(event, "getServer"));
    }

    @SubscribeEvent
    public void tick(ServerTickEvent.Post event) {
        bridge.tick();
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
    public void command(CommandEvent event) {
        bridge.command(event);
    }

    @SubscribeEvent
    public void stopping(ServerStoppingEvent event) {
        bridge.stopping();
    }

    @SubscribeEvent
    public void shuttingDown(GameShuttingDownEvent event) {
        bridge.shuttingDown();
    }

    @SubscribeEvent
    public void stopped(ServerStoppedEvent event) {
        bridge.stopped();
    }
}
