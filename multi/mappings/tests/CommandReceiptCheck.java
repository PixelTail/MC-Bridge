package cn.pixeltail.whitelist.multi;

import com.google.gson.JsonObject;
import com.mojang.brigadier.ResultConsumer;
import java.io.OutputStream;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Properties;
import java.util.UUID;

/**
 * Deterministic command API simulation. The test classpath contains only the
 * bridge classes, this fixture, Gson and Brigadier. No game classes are loaded.
 */
public final class CommandReceiptCheck {
    private static int checks;

    private static void require(boolean ok, String what) {
        checks++;
        if (!ok) throw new AssertionError(what);
    }

    public static final class Text {
        private final String value;
        Text(String value) { this.value = value; }
        public String plain() { return value; }
    }

    public interface Sender {
        void deliver(Text text);
        void deliver(Text text, UUID id);
        boolean successes();
        boolean failures();
        boolean inform();
        boolean allowed(int level);
    }

    public interface Callback {
        void report(boolean success, int value);
        default void good(int value) { report(true, value); }
        default void bad() { report(false, 0); }
    }

    public static final class Server implements Sender {
        final Dispatcher commands;
        boolean correctThread = true;
        Server(boolean useUuid) { commands = new Dispatcher(useUuid); }

        public boolean currentThread() { return correctThread; }
        public Dispatcher dispatcher() { return commands; }
        public Stack original() { return new Stack(this, null, null, null, 2, "console", null, this, null); }
        public boolean allowed(int level) { return level <= 2; }
        public boolean successes() { return true; }
        public boolean failures() { return true; }
        public boolean inform() { return true; }
        public void deliver(Text text) { throw new AssertionError("collector missing"); }
        public void deliver(Text text, UUID id) { throw new AssertionError("collector missing"); }
    }

    public static final class Stack {
        final int permission;
        final Sender sender;
        private Callback modern;
        private ResultConsumer<Object> old;

        public Stack(Sender sender, Object position, Object rotation, Object level,
                     int permission, String name, Text display, Server server, Object entity) {
            this.sender = sender;
            this.permission = permission;
        }
        public Stack substitute(Sender value) {
            return new Stack(value, null, null, null, permission, "console", null, null, null);
        }
        public Stack collect(Callback handler) { modern = handler; return this; }
        public Stack collect(ResultConsumer<Object> handler) { old = handler; return this; }
        public Object position() { return null; }
        public Object rotation() { return null; }
        public Object level() { return null; }
        public Object entity() { return null; }
        public Text display() { return new Text("console"); }
        public String name() { return "console"; }
        public boolean allows(int rank) { return rank <= permission; }

        void finish(boolean success, int result) {
            if (modern != null) modern.report(success, result);
            else old.onCommandComplete(null, success, result);
        }
    }

    public static final class Dispatcher {
        final boolean useUuid;
        int calls;
        Dispatcher(boolean useUuid) { this.useUuid = useUuid; }

        public int count(Sender source, String action) {
            calls++;
            require(source.allowed(2) && !source.allowed(3), "legacy sender authority");
            source.deliver(new Text("legacy feedback"));
            return action.equals("valid") ? 1 : 0;
        }

        void send(Sender source, String text) {
            if (useUuid) source.deliver(new Text(text), new UUID(0L, 0L));
            else source.deliver(new Text(text));
        }

        public int old(Stack stack, String action) {
            run(stack, action);
            // A return value cannot replace a missing completion callback.
            return 9;
        }

        public void run(Stack stack, String action) {
            calls++;
            require(stack.permission == 2, "permission was changed");
            require(stack.sender.successes() && stack.sender.failures() && !stack.sender.inform(),
                    "feedback scope");
            send(stack.sender, "\u00a7aFirst");
            send(stack.sender, "Second");
            switch (action) {
                case "zero": stack.finish(true, 0); break;
                case "negative": stack.finish(true, -4); break;
                case "failure": stack.finish(false, 0); break;
                case "no callback": break;
                case "default success": stack.modern.good(7); break;
                case "default failure": stack.modern.bad(); break;
                case "mixed": stack.finish(false, 0); stack.finish(true, 4); break;
                case "exception":
                    stack.finish(true, 1);
                    throw new IllegalStateException("hidden upstream input");
                case "large":
                    char[] chars = new char[20000];
                    Arrays.fill(chars, 'a');
                    send(stack.sender, new String(chars));
                    stack.finish(true, 1);
                    break;
                default: throw new AssertionError("undeclared sample");
            }
        }
    }

    private static void map(Properties p, String key, Class<?> owner, String name, Class<?>... args)
            throws ReflectiveOperationException {
        Method method = owner.getMethod(name, args);
        p.setProperty("class." + key.substring(0, key.indexOf('.')), owner.getName());
        p.setProperty(key, name);
        p.setProperty(key + ".desc", MethodType.methodType(method.getReturnType(), args)
                .toMethodDescriptorString());
    }

    private static Properties fixture(boolean legacy, boolean oldConstructor, boolean useUuid, boolean modern)
            throws ReflectiveOperationException {
        Properties p = new Properties();
        p.setProperty("bridge.mc", legacy ? "1.12.2" : oldConstructor ? "1.16.5" : modern ? "1.21.1" : "1.19.4");
        p.setProperty("bridge.loader", "simulation");
        map(p, "MinecraftServer.isSameThread", Server.class, "currentThread");
        map(p, "MinecraftServer.getCommands", Server.class, "dispatcher");
        map(p, "Component.getString", Text.class, "plain");
        map(p, "CommandSource.sendSystemMessage", Sender.class, "deliver",
                useUuid ? new Class<?>[]{Text.class, UUID.class} : new Class<?>[]{Text.class});
        map(p, "CommandSource.acceptsSuccess", Sender.class, "successes");
        if (legacy) {
            map(p, "Commands.executeCommand", Dispatcher.class, "count", Sender.class, String.class);
            return p;
        }
        map(p, "MinecraftServer.createCommandSourceStack", Server.class, "original");
        map(p, "CommandSource.acceptsFailure", Sender.class, "failures");
        map(p, "CommandSource.shouldInformAdmins", Sender.class, "inform");
        map(p, "CommandSourceStack.withCallback", Stack.class, "collect",
                modern ? Callback.class : ResultConsumer.class);
        if (oldConstructor) {
            map(p, "CommandSourceStack.getPosition", Stack.class, "position");
            map(p, "CommandSourceStack.getRotation", Stack.class, "rotation");
            map(p, "CommandSourceStack.getLevel", Stack.class, "level");
            map(p, "CommandSourceStack.getTextName", Stack.class, "name");
            map(p, "CommandSourceStack.getDisplayName", Stack.class, "display");
            map(p, "CommandSourceStack.getEntity", Stack.class, "entity");
            map(p, "CommandSourceStack.hasPermission", Stack.class, "allows", Integer.TYPE);
        } else {
            map(p, "CommandSourceStack.withSource", Stack.class, "substitute", Sender.class);
        }
        if (modern) {
            map(p, "CommandResultCallback.onResult", Callback.class, "report", Boolean.TYPE, Integer.TYPE);
            map(p, "CommandResultCallback.onSuccess", Callback.class, "good", Integer.TYPE);
            map(p, "CommandResultCallback.onFailure", Callback.class, "bad");
        }
        map(p, oldConstructor || useUuid ? "Commands.performCommand" : "Commands.performPrefixedCommand",
                Dispatcher.class, modern ? "run" : "old", Stack.class, String.class);
        return p;
    }

    private static NativeCommands open(Path file, Properties p, Server server) throws Exception {
        try (OutputStream out = Files.newOutputStream(file)) {
            p.store(out, "synthetic public command API");
        }
        return new NativeCommands(new PublicNames(), server);
    }

    private static JsonObject check(NativeCommands commands, Server server, String sample,
                                    boolean ok, int code, boolean blocked) {
        int before = server.commands.calls;
        JsonObject result = commands.execute(sample, "private actor");
        require(result.get("ok").getAsBoolean() == ok, "wrong success flag for " + sample);
        require(result.get("blocked").getAsBoolean() == blocked, "wrong block state");
        require(result.get("result_code").getAsInt() == code, "wrong result code");
        require(server.commands.calls == before + (blocked ? 0 : 1), "unexpected dispatch count");
        require(!result.toString().contains("hidden upstream input")
                && !result.toString().contains("private actor"), "private error escaped");
        return result;
    }

    private static void branch(Path file, boolean legacy, boolean oldConstructor,
                               boolean useUuid, boolean modern) throws Exception {
        Server server = new Server(useUuid);
        Properties properties = fixture(legacy, oldConstructor, useUuid, modern);
        NativeCommands commands = open(file, properties, server);
        require(commands.supported(), "public API not recognized");
        server.correctThread = false;
        check(commands, server, "wrong thread", false, 0, true);
        server.correctThread = true;
        if (legacy) {
            check(commands, server, "valid", true, 1, false);
            check(commands, server, "invalid", false, 0, false);
            properties.remove("Commands.executeCommand");
        } else {
            JsonObject zero = check(commands, server, "zero", true, 0, false);
            require("First\nSecond".equals(zero.get("output").getAsString()), "feedback loss");
            check(commands, server, "negative", true, -4, false);
            check(commands, server, "failure", false, 0, false);
            JsonObject unknown = check(commands, server, "no callback", false, 0, false);
            require(!unknown.get("output").getAsString().isEmpty(), "lost syntax feedback");
            check(commands, server, "mixed", false, 0, false);
            check(commands, server, "exception", false, 0, false);
            require(check(commands, server, "large", true, 1, false)
                    .get("output").getAsString().length() == 16384, "output limit");
            if (modern) {
                check(commands, server, "default success", true, 7, false);
                check(commands, server, "default failure", false, 0, false);
            }
            properties.remove("CommandSourceStack.withCallback");
        }
        NativeCommands incomplete = open(file, properties, server);
        require(!incomplete.supported(), "unverified API must not be advertised");
        check(incomplete, server, "no callback support", false, 0, true);
    }

    public static void main(String[] args) throws Exception {
        Path file = Paths.get(args[0]).resolve("pixeltail-bridge.properties");
        Files.createFile(file);
        try {
            branch(file, true, false, false, false);
            branch(file, false, true, false, false);
            branch(file, false, true, true, false);
            branch(file, false, false, true, false);
            branch(file, false, false, false, false);
            branch(file, false, false, false, true);
            System.out.println("Verified 6 synthetic command paths, " + checks + " assertions.");
        } finally {
            Files.delete(file);
        }
    }
}
