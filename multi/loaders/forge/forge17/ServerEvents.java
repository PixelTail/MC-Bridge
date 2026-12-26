package cn.pixeltail.whitelist.multi.forge;

import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.IExtensionPoint;
import net.minecraftforge.fml.ModLoadingContext;
import net.minecraftforge.fmllegacy.network.FMLNetworkConstants;
import net.minecraftforge.fmlserverevents.FMLServerStartedEvent;
import net.minecraftforge.fmlserverevents.FMLServerStoppedEvent;
import net.minecraftforge.fmlserverevents.FMLServerStoppingEvent;

public final class ServerEvents {
    private final BridgeEvents bridge;

    ServerEvents(BridgeEvents bridge) {
        this.bridge = bridge;
        ModLoadingContext.get().registerExtensionPoint(IExtensionPoint.DisplayTest.class, () ->
                new IExtensionPoint.DisplayTest(() -> FMLNetworkConstants.IGNORESERVERONLY,
                        (version, server) -> true));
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
