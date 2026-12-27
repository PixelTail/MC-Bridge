package cn.pixeltail.whitelist.multi;

import cn.pixeltail.whitelist.ManagedStore;
import cn.pixeltail.whitelist.WhitelistHttp.ClaimTarget;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import java.io.File;
import java.io.OutputStream;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Consumer;

/** Synthetic sender/roster objects and a real Brigadier dispatcher. No server, sockets or game classes. */
public final class BindingCommandCheck {
    private static final UUID ID = new UUID(0, 42);
    private static final String NAME = "DemoUser";
    private static int checks;

    static void require(boolean ok, String why) {
        checks++;
        if (!ok) throw new AssertionError(why);
    }

    public static final class Profile {
        final UUID id;
        final String name;
        public Profile(UUID id, String name) { this.id = id; this.name = name; }
        public UUID getId() { return id; }
        public String getName() { return name; }
    }

    public static final class Text {
        final String body;
        public Text(String body) { this.body = body; }
    }

    public static final class Player {
        final Profile profile = new Profile(ID, NAME);
        public Handler connection = new Handler(this);
        public final Object sender = new Object();
        public final List<String> messages = new ArrayList<>();
        public Profile profile() { return profile; }
        public UUID uuid() { return ID; }
        public void tell(Text text) { messages.add(text.body); }
        public Object source() { return sender; }
    }

    public static final class Handler {
        public Player player;
        Handler(Player player) { this.player = player; }
        public int receive(Stack source, String line) throws Exception {
            return source.server.manager.perform(source, line);
        }
    }

    public static final class Rows {
        Object entry;
        public File file() { return new File("unused.json"); }
        public Object find(Object key) { return entry; }
    }

    public static final class Online {
        Player player = new Player();
        final Rows whitelist = new Rows();
        final Rows operators = new Rows();
        boolean operator;
        boolean error;
        public Player byId(UUID id) { return ID.equals(id) ? player : null; }
        public List<Player> players() { return Collections.singletonList(player); }
        public Rows whitelist() { return whitelist; }
        public Rows ops() { return operators; }
        public boolean operator(Profile profile) {
            if (error) throw new IllegalStateException("simulated unavailable membership");
            return operator;
        }
    }

    public static final class Stack {
        final Server server;
        final Player entity;
        final Object sender;
        Stack(Server server, Player entity, Object sender) {
            this.server = server;
            this.entity = entity;
            this.sender = sender;
        }
        public Server origin() { return server; }
        public Player entity() { return entity; }
        public Stack replace(Object source) { return source == sender ? this : new Stack(server, entity, source); }
        public Stack suppress() { return new Stack(server, entity, sender); }
    }

    public interface Legacy extends Comparable<Legacy> {
        String label();
        List<String> aliases();
        String usage(Object source);
        boolean allowed(Server server, Object source);
        void run(Server server, Object source, String[] args);
        List<String> hints(Server server, Object source, String[] args, Object pos);
        boolean username(String[] args, int index);
    }

    public static final class Manager {
        final Map<String, Legacy> map = new HashMap<>();
        CommandDispatcher<Stack> tree = new CommandDispatcher<>();
        int sent;
        public Map<String, Legacy> map() { return map; }
        public Legacy register(Legacy value) { map.put(value.label(), value); return value; }
        public CommandDispatcher<Stack> tree() { return tree; }
        public int perform(Stack source, String line) throws CommandSyntaxException { return tree.execute(line, source); }
        public void sync(Player player) { sent++; }
    }

    public static final class Server {
        final Thread owner = Thread.currentThread();
        Online list = new Online();
        Manager manager = new Manager();
        public boolean isMain() { return owner == Thread.currentThread(); }
        public Manager manager() { return manager; }
        public Online list() { return list; }
    }

    private static void map(Properties p, String key, Class<?> owner, String name, Class<?>... args)
            throws ReflectiveOperationException {
        Method method = owner.getMethod(name, args);
        p.setProperty("class." + key.substring(0, key.indexOf('.')), owner.getName());
        p.setProperty(key, name);
        p.setProperty(key + ".desc", MethodType.methodType(method.getReturnType(), args)
                .toMethodDescriptorString());
    }

    private static void field(Properties p, String key, Class<?> owner, String name)
            throws ReflectiveOperationException {
        p.setProperty("class." + key.substring(0, key.indexOf('.')), owner.getName());
        p.setProperty(key, name);
        p.setProperty(key + ".kind", "field");
        p.setProperty(key + ".desc", MethodType.methodType(owner.getField(name).getType())
                .toMethodDescriptorString().substring(2));
    }

    private static Properties fixture(String version) throws Exception {
        Properties p = new Properties();
        p.setProperty("bridge.mc", version);
        p.setProperty("bridge.loader", "test");
        p.setProperty("class.GameProfile", Profile.class.getName());
        p.setProperty("class.TextComponent", Text.class.getName());
        map(p, "MinecraftServer.getPlayerList", Server.class, "list");
        map(p, "MinecraftServer.getCommands", Server.class, "manager");
        map(p, "MinecraftServer.isSameThread", Server.class, "isMain");
        map(p, "PlayerList.getWhiteList", Online.class, "whitelist");
        map(p, "PlayerList.getOps", Online.class, "ops");
        map(p, "PlayerList.isOp", Online.class, "operator", Profile.class);
        map(p, "PlayerList.getPlayer", Online.class, "byId", UUID.class);
        map(p, "PlayerList.getPlayers", Online.class, "players");
        map(p, "StoredUserList.getFile", Rows.class, "file");
        map(p, "StoredUserList.get", Rows.class, "find", Object.class);
        map(p, "ServerPlayer.getGameProfile", Player.class, "profile");
        map(p, "ServerPlayer.getUUID", Player.class, "uuid");
        map(p, "ServerPlayer.sendSystemMessage", Player.class, "tell", Text.class);
        field(p, "ServerPlayer.connection", Player.class, "connection");
        field(p, "ServerGamePacketListenerImpl.player", Handler.class, "player");
        if (version.equals("1.12.2")) {
            map(p, "Commands.commandMap", Manager.class, "map");
            map(p, "LegacyHandler.register", Manager.class, "register", Legacy.class);
            map(p, "LegacyCommand.getName", Legacy.class, "label");
            map(p, "LegacyCommand.getUsage", Legacy.class, "usage", Object.class);
            map(p, "LegacyCommand.getAliases", Legacy.class, "aliases");
            map(p, "LegacyCommand.execute", Legacy.class, "run", Server.class, Object.class, String[].class);
            map(p, "LegacyCommand.checkPermission", Legacy.class, "allowed", Server.class, Object.class);
            map(p, "LegacyCommand.getTabCompletions", Legacy.class, "hints", Server.class, Object.class,
                    String[].class, Object.class);
            map(p, "LegacyCommand.isUsernameIndex", Legacy.class, "username", String[].class, Integer.TYPE);
        } else {
            map(p, "Commands.getDispatcher", Manager.class, "tree");
            map(p, "Commands.sendCommands", Manager.class, "sync", Player.class);
            map(p, "Commands.performCommand", Manager.class, "perform", Stack.class, String.class);
            map(p, "CommandSourceStack.getEntity", Stack.class, "entity");
            map(p, "CommandSourceStack.getServer", Stack.class, "origin");
            if (version.equals("1.13.2")) {
                map(p, "CommandSourceStack.withSuppressedOutput", Stack.class, "suppress");
                map(p, "ServerGamePacketListenerImpl.handleChat", Handler.class, "receive", Stack.class, String.class);
            } else {
                map(p, "CommandSourceStack.withSource", Stack.class, "replace", Object.class);
                if (version.equals("26.1.2")) map(p, "ServerPlayer.commandSource", Player.class, "source");
            }
        }
        return p;
    }

    private static final class Context {
        final Server server = new Server();
        final Player player = server.list.player;
        final NativeAccess backend;
        final List<String> actions = new ArrayList<>();
        final ConcurrentLinkedQueue<Runnable> queue = new ConcurrentLinkedQueue<>();
        Consumer<String> reply;

        Context(Path settings, String version) throws Exception {
            try (OutputStream out = Files.newOutputStream(settings)) {
                fixture(version).store(out, "isolated command check");
            }
            backend = new NativeAccess(server, new PublicNames(), new ManagedStore(Paths.get("unused-managed.json")));
            backend.registerBinding((registration, source, action) -> backend.requestBinding(
                    registration, source, action, (id, name, who, op, feedback) -> {
                        require(ID.equals(id) && NAME.equals(name) && who == player, "incorrect login");
                        actions.add(op);
                        reply = feedback;
                    }, queue::add));
            require(backend.supportsBindingCommand(), "command registration not active");
        }

        void privateRepliesAndExemptions() throws Exception {
            require(backend.bindingPlayer(ID, NAME) == player, "missing current player");
            require(backend.bindingPlayer(ID, "OtherUser") == null, "wrong name");
            require(backend.bindingPlayer(new UUID(4, 5), NAME) == null, "wrong UUID");
            Thread callback = new Thread(() -> reply.accept("private message"));
            callback.start();
            callback.join();
            require(player.messages.isEmpty(), "reply ran on network thread");
            queue.remove().run();
            require(player.messages.equals(Collections.singletonList("private message")), "wrong reply");
            Object entry = new Object();
            server.list.whitelist.entry = entry;
            ClaimTarget target = new ClaimTarget(player, entry);
            require(!backend.bindingExempt(target), "ordinary player was exempted");
            server.list.operator = true;
            require(backend.bindingExempt(target), "operator was not exempted");
            server.list.operator = false;
            server.list.operators.entry = new Object();
            require(backend.bindingExempt(target), "listed operator was not exempted");
            server.list.operators.entry = null;
            server.list.error = true;
            require(backend.bindingExempt(target), "unknown OP status was treated as negative");
            server.list.error = false;
            server.list.whitelist.entry = new Object();
            require(backend.bindingExempt(target), "changed whitelist identity accepted");
            server.list.whitelist.entry = entry;
            reply.accept("late");
            player.connection = new Handler(player);
            queue.remove().run();
            require(player.messages.size() == 1, "reply leaked to replacement connection");
            reply.accept("another late");
            server.list.player = new Player();
            queue.remove().run();
            require(server.list.player.messages.isEmpty() && player.messages.size() == 1, "reply leaked after rejoin");
            require(backend.bindingExempt(target), "replacement player was not exempted");
        }
    }

    private static void legacy(Path settings) throws Exception {
        Context c = new Context(settings, "1.12.2");
        Legacy command = c.server.manager.map.get("qqbind");
        require(command.allowed(c.server, c.player) && !command.allowed(c.server, c.server), "legacy permissions");
        require(command.aliases().isEmpty() && !command.username(new String[]{"x"}, 0), "legacy aliases");
        require(command.hints(c.server, c.player, new String[]{"s"}, null)
                .equals(Collections.singletonList("status")), "legacy suggestions");
        command.run(c.server, c.server, new String[0]);
        command.run(c.server, c.player, new String[]{"somebody"});
        command.run(c.server, c.player, new String[]{"status", "somebody"});
        command.run(c.server, new Player(), new String[0]);
        command.run(new Server(), c.player, new String[0]);
        require(c.actions.isEmpty(), "legacy unauthorized command");
        command.run(c.server, c.player, new String[0]);
        command.run(c.server, c.player, new String[]{"status"});
        command.run(c.server, c.player, new String[]{"help"});
        require(c.actions.equals(Arrays.asList("code", "status", "help")), "legacy calls");
        c.privateRepliesAndExemptions();
    }

    private static void brigadier(Path settings, String version) throws Exception {
        Context c = new Context(settings, version);
        Manager manager = c.server.manager;
        Object actual = version.startsWith("26.") ? c.player.sender : c.player;
        Stack source = new Stack(c.server, c.player, actual);
        require(manager.sent == 1, "client did not receive newly registered tree");
        require(manager.tree.getRoot().getChild("qqbind").getChildren().size() == 2, "unexpected branches");
        require(c.player.connection.receive(source, "qqbind") == 1, "player request refused");
        require(c.player.connection.receive(source, "qqbind status") == 1, "status refused");
        require(c.player.connection.receive(source, "qqbind help") == 1, "help refused");
        require(c.actions.equals(Arrays.asList("code", "status", "help")), "wrong actions");
        require(manager.perform(new Stack(c.server, null, c.server), "qqbind") == 0, "console accepted");
        require(manager.perform(new Stack(c.server, c.player, c.server), "qqbind") == 0, "forged sender accepted");
        require(manager.perform(new Stack(new Server(), c.player, actual), "qqbind") == 0, "wrong server");
        require(manager.perform(new Stack(c.server, new Player(), actual), "qqbind") == 0, "stale player");
        for (String invalid : new String[]{"qqbind someone", "qqbind status someone", "qqbind code"}) {
            try {
                manager.perform(source, invalid);
                throw new AssertionError("unexpected argument accepted");
            } catch (CommandSyntaxException expected) { }
        }
        manager.tree.register(LiteralArgumentBuilder.<Stack>literal("redirect").redirect(manager.tree.getRoot()));
        require(c.player.connection.receive(source, "redirect qqbind") == 0, "redirected command");
        require(c.actions.size() == 3, "unexpected invocation");
        CommandDispatcher<Stack> old = manager.tree;
        manager.tree = new CommandDispatcher<>();
        require(old.execute("qqbind", source) == 0, "retired command tree accepted before next tick");
        c.backend.tick();
        require(manager.sent == 2 && manager.tree.getRoot().getChild("qqbind") != null, "reload not synchronized");
        require(old.execute("qqbind", source) == 0, "stale command tree");
        require(c.player.connection.receive(source, "qqbind help") == 1, "new tree not live");
        manager.tree.register(LiteralArgumentBuilder.<Stack>literal("qqbind").executes(ctx -> 77));
        require(QqBindCommand.register(manager.tree, (cmd, sender, action) -> true) == null, "conflict accepted");
        require(manager.perform(source, "qqbind") == 77, "third-party handler replaced");
        for (int i = 0; i < 20; i++) c.backend.tick();
        require(!c.backend.supportsBindingCommand(), "stale capability advertised");
        c.privateRepliesAndExemptions();
    }

    public static void main(String[] args) throws Exception {
        Path settings = Paths.get(args[0]).resolve("pixeltail-bridge.properties");
        Files.createFile(settings);
        try {
            legacy(settings);
            brigadier(settings, "1.13.2");
            brigadier(settings, "1.17.1");
            brigadier(settings, "26.1.2");
            System.out.println("Verified player-only registration and replies, " + checks + " assertions.");
        } finally {
            Files.delete(settings);
        }
    }
}
