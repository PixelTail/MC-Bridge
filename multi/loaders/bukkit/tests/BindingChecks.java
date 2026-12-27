package cn.pixeltail.whitelist.bukkit;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Exercise the short-lived, same-thread evidence used by Bukkit's own command executor. */
final class BindingChecks {
    private int count;

    private void check(boolean condition, String purpose) {
        if (!condition) throw new AssertionError(purpose);
        count++;
    }

    private static StackTraceElement frame(String type, String method) {
        return new StackTraceElement(type, method, "Fixture.java", 1);
    }

    static int run() throws Exception {
        BindingChecks suite = new BindingChecks();
        suite.test();
        return suite.count;
    }

    private void test() throws Exception {
        check("code".equals(BindingInput.direct("/qqbind")), "no arguments requests code");
        check("status".equals(BindingInput.direct("/qqbind status")), "status only");
        check("help".equals(BindingInput.direct("/QQBIND  HELP")), "help only");
        for (String line : new String[]{null, "", "qqbind", "/qqbind code", "/qqbind PlayerName",
                "/qqbind status PlayerName", "/qqbind help status", "/qqbind\nstatus",
                "/execute as PlayerName run qqbind", "/sudo PlayerName qqbind",
                "/pixeltailwhitelist:qqbind", "/alias", "//qqbind", "/qqbinds"}) {
            check(BindingInput.direct(line) == null, "no target, alias, proxy or command chain");
        }
        for (String root : new String[]{"qqbind", "QQBIND status", "/qqbind help",
                "pixeltailwhitelist:qqbind", "minecraft:qqbind", "another:qqbind\tstatus"}) {
            check(BindingInput.reserved(root), "private player command blocked remotely");
        }
        check(!BindingInput.reserved("say qqbind"), "an unrelated command mentioning the label stays unchanged");
        StackTraceElement old = frame("net.minecraft.server.v1_7_R4.PlayerConnection", "handleCommand");
        StackTraceElement modern = frame("net.minecraft.server.network.ServerGamePacketListenerImpl", "performUnsignedChatCommand");
        StackTraceElement plugin = frame("org.bukkit.command.PluginCommand", "execute");
        StackTraceElement chat = frame("org.bukkit.craftbukkit.entity.CraftPlayer", "chat");
        StackTraceElement delegated = frame("org.bukkit.craftbukkit.v1_16_R3.entity.CraftPlayer", "performCommand");
        StackTraceElement remote = frame(BukkitBridge.class.getName(), "executeCommand");
        check(BindingInput.fromConnection(new StackTraceElement[]{old}), "legacy native input");
        check(BindingInput.fromConnection(new StackTraceElement[]{modern}), "current native input");
        check(!BindingInput.fromConnection(new StackTraceElement[0]), "no native event evidence");
        for (StackTraceElement caller : new StackTraceElement[]{plugin, chat, delegated, remote}) {
            check(!BindingInput.fromConnection(new StackTraceElement[]{modern, caller}), "delegation rejected");
            check(!BindingInput.directDispatch(new StackTraceElement[]{plugin, modern, caller}), "nested dispatch denied");
        }
        check(BindingInput.directDispatch(new StackTraceElement[]{plugin, modern}), "single executor");
        check(!BindingInput.directDispatch(new StackTraceElement[]{
                plugin, frame("org.bukkit.plugin.SimplePluginManager", "callEvent"), old
        }), "no premature dispatch inside a listener");

        Object player = new Object(), event = new Object(), nextLogin = new Object();
        AtomicBoolean valid = new AtomicBoolean(true);
        BindingInput input = new BindingInput(player, event, "code", valid::get, 0);
        String[] empty = new String[0];
        check(input.consume(player, "qqbind", empty, 2) == null, "missing monitor observation");
        check(!input.confirm(new Object(), player), "another event cannot confirm");
        check(!input.confirm(event, nextLogin), "another login cannot confirm");
        check(input.confirm(event, player), "matching event and player");
        check(input.consume(nextLogin, "qqbind", empty, 2) == null, "sender replacement");
        check(input.consume(player, "alias", empty, 2) == null, "executor alias");
        check(input.consume(player, "qqbind", empty, 2_000_000_000L) == null, "expired proof");
        valid.set(false);
        check(input.consume(player, "qqbind", empty, 2) == null, "cancelled or rewritten after monitor");
        valid.set(true);
        AtomicReference<String> answer = new AtomicReference<>();
        Thread other = new Thread(() -> answer.set(input.consume(player, "qqbind", empty, 2)));
        other.start();
        other.join();
        check(answer.get() == null, "cross-thread dispatch");
        check("code".equals(input.consume(player, "qqbind", empty, 2)), "one direct use");
        check(input.consume(player, "qqbind", empty, 2) == null, "no replay");
        for (String action : new String[]{"status", "help"}) {
            BindingInput single = new BindingInput(player, event, action, valid::get, 0);
            single.confirm(event, player);
            check(action.equals(single.consume(player, "QQBIND", new String[]{action}, 3)), "matching action");
            BindingInput changed = new BindingInput(player, event, action, valid::get, 0);
            changed.confirm(event, player);
            check(changed.consume(player, "qqbind", empty, 3) == null, "cannot turn help or status into a code");
        }
    }
}
