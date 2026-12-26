package cn.pixeltail.whitelist.multi.forge;

import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.ExtensionPoint;
import net.minecraftforge.fml.ModLoadingContext;
import net.minecraftforge.fml.network.FMLNetworkConstants;
import org.apache.commons.lang3.tuple.Pair;
import net.minecraftforge.fml.event.server.FMLServerStartedEvent;
import net.minecraftforge.fml.event.server.FMLServerStoppedEvent;
import net.minecraftforge.fml.event.server.FMLServerStoppingEvent;

public final class ServerEvents {
    private final BridgeEvents bridge;

    ServerEvents(BridgeEvents bridge) {
        this.bridge = bridge;
        ModLoadingContext.get().registerExtensionPoint(ExtensionPoint.DISPLAYTEST, () ->
                Pair.of(() -> FMLNetworkConstants.IGNORESERVERONLY, (version, server) -> true));
    }

    @SubscribeEvent
    public void started(FMLServerStartedEvent event) {
        bridge.started(BridgeEvents.read(event, "getServer"));
    }

    @SubscribeEvent
    public void stopping(FMLServerStoppingEvent event) {
        bridge.stopping();
    }

    @SubscribeEvent
    public void stopped(FMLServerStoppedEvent event) {
        bridge.stopped();
    }
}
