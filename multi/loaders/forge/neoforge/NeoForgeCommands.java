package cn.pixeltail.whitelist.multi.forge;

import cn.pixeltail.whitelist.multi.BridgeHooks;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.RegisterCommandsEvent;

/** 26.4.1 rebuilds its dispatcher before server start and on data pack reload. */
@EventBusSubscriber(modid = "pixeltail_whitelist", value = Dist.DEDICATED_SERVER)
public final class NeoForgeCommands {
    private NeoForgeCommands() {}

    @SubscribeEvent
    public static void register(RegisterCommandsEvent event) {
        BridgeHooks.registerCommands(event.getDispatcher());
    }
}
