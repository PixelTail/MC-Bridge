package cn.pixeltail.whitelist.multi.forge;

import cn.pixeltail.whitelist.multi.BridgeHooks;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.CommandEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.loading.FMLEnvironment;

@Mod("pixeltail_whitelist")
public final class ForgeMod {
    private final BridgeEvents bridge = new BridgeEvents(BridgeHooks::handle);

    public ForgeMod() {
        if (FMLEnvironment.dist != Dist.DEDICATED_SERVER) return;
        MinecraftForge.EVENT_BUS.register(this);
        MinecraftForge.EVENT_BUS.register(new ServerEvents(bridge));
        MinecraftForge.EVENT_BUS.register(new GameEvents(bridge));
    }

    @SubscribeEvent
    public void command(CommandEvent event) {
        bridge.command(event);
    }
}
