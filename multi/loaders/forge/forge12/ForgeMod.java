package cn.pixeltail.whitelist.multi.forge;

import cn.pixeltail.whitelist.multi.BridgeHooks;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.CommandEvent;
import net.minecraftforge.fml.common.FMLCommonHandler;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.event.FMLInitializationEvent;
import net.minecraftforge.fml.common.event.FMLServerStartedEvent;
import net.minecraftforge.fml.common.event.FMLServerStoppedEvent;
import net.minecraftforge.fml.common.event.FMLServerStoppingEvent;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.PlayerEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;

@Mod(modid = "pixeltail_whitelist", useMetadata = true, serverSideOnly = true,
        acceptableRemoteVersions = "*", acceptedMinecraftVersions = "[1.12.2]")
public final class ForgeMod {
    private final BridgeEvents bridge = new BridgeEvents(BridgeHooks::handle);

    @Mod.EventHandler
    public void install(FMLInitializationEvent event) {
        MinecraftForge.EVENT_BUS.register(this);
    }

    @Mod.EventHandler
    public void started(FMLServerStartedEvent event) {
        bridge.started(BridgeEvents.read(FMLCommonHandler.instance(), "getMinecraftServerInstance"));
    }

    @SubscribeEvent
    public void tick(TickEvent.ServerTickEvent event) {
        if (event.phase == TickEvent.Phase.END) bridge.tick();
    }

    @SubscribeEvent
    public void join(PlayerEvent.PlayerLoggedInEvent event) {
        bridge.player("join", player(event));
    }

    @SubscribeEvent
    public void leave(PlayerEvent.PlayerLoggedOutEvent event) {
        bridge.player("leave", player(event));
    }

    private static Object player(PlayerEvent event) {
        try {
            // The universal jar's field descriptor is obfuscated. The field is public.
            return PlayerEvent.class.getField("player").get(event);
        } catch (ReflectiveOperationException | SecurityException | LinkageError unavailable) {
            BridgeEvents.warn("player");
            return null;
        }
    }

    @SubscribeEvent
    public void command(CommandEvent event) {
        String[] args = event.getParameters();
        if (args == null || args.length == 0) return;
        Object target = BridgeEvents.read(event, "getCommand");
        if (target != null && target.getClass().getName().equals("net.minecraft.command.server.CommandWhitelist")) {
            if (args.length == 1 && "reload".equals(args[0])) bridge.whitelistReload();
            if (args.length >= 2 && ("add".equals(args[0]) || "remove".equals(args[0]))) bridge.whitelistEdit();
        }
    }

    @Mod.EventHandler
    public void stopping(FMLServerStoppingEvent event) {
        bridge.stopping();
    }

    @Mod.EventHandler
    public void stopped(FMLServerStoppedEvent event) {
        bridge.stopped();
    }
}
