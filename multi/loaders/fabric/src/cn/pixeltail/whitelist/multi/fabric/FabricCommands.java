package cn.pixeltail.whitelist.multi.fabric;

import cn.pixeltail.whitelist.multi.BridgeHooks;
import net.fabricmc.api.DedicatedServerModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;

/** 26.4.1 exposes the dispatcher during command construction, including reloads. */
public final class FabricCommands implements DedicatedServerModInitializer {
    @Override
    public void onInitializeServer() {
        CommandRegistrationCallback.EVENT.register((dispatcher, context, selection) ->
                BridgeHooks.registerCommands(dispatcher));
    }
}
