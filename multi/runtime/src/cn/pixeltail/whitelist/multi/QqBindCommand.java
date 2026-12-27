package cn.pixeltail.whitelist.multi;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * One native command registration. No chat listener, player argument or console dispatch.
 * Brigadier is accessed through its public API so the same code can load on 1.12.2.
 */
abstract class QqBindCommand {
    private static final String ROOT = "qqbind";
    private static final String[] CHILDREN = {"status", "help"};
    private static final Pattern LINE = Pattern.compile("/?qqbind(?: +(status|help))? *");

    interface Handler {
        boolean invoke(QqBindCommand registration, Object source, String action);
    }

    final Object dispatcher;
    final Handler handler;

    QqBindCommand(Object dispatcher, Handler handler) {
        this.dispatcher = dispatcher;
        this.handler = handler;
    }

    /** Check identity, not only the literal. Another mod may have replaced one of our callbacks. */
    abstract boolean current();

    static QqBindCommand register(Object dispatcher, Handler handler) throws ReflectiveOperationException {
        Brigadier result = new Brigadier(dispatcher, handler);
        return result.install() ? result : null;
    }

    static QqBindCommand legacy(PublicNames api, Object server, Object manager, Handler handler) {
        Legacy result = new Legacy(api, server, manager, handler);
        return result.install() ? result : null;
    }

    private static Object objectMethod(Object receiver, Method method, Object[] args) {
        switch (method.getName()) {
            case "equals": return receiver == args[0];
            case "hashCode": return System.identityHashCode(receiver);
            case "toString": return ROOT;
            default: throw new UnsupportedOperationException("Unexpected object method");
        }
    }

    private static final class Brigadier extends QqBindCommand {
        final Method getRoot;
        final Method child;
        final Method getCommand;
        final Method source;
        final Method input;
        final Class<?> command;
        final Method factory;
        final Method executes;
        final Method then;
        final Method register;
        Object node;
        final Object[] actions = new Object[3];

        Brigadier(Object dispatcher, Handler handler) throws ReflectiveOperationException {
            super(dispatcher, handler);
            ClassLoader loader = dispatcher.getClass().getClassLoader();
            Class<?> tree = Class.forName("com.mojang.brigadier.CommandDispatcher", false, loader);
            if (!tree.isInstance(dispatcher)) throw new IllegalArgumentException("Expected dispatcher");
            Class<?> nodes = Class.forName("com.mojang.brigadier.tree.CommandNode", false, loader);
            Class<?> builder = Class.forName("com.mojang.brigadier.builder.ArgumentBuilder", false, loader);
            Class<?> literal = Class.forName("com.mojang.brigadier.builder.LiteralArgumentBuilder", false, loader);
            Class<?> context = Class.forName("com.mojang.brigadier.context.CommandContext", false, loader);
            command = Class.forName("com.mojang.brigadier.Command", false, loader);
            getRoot = tree.getMethod("getRoot");
            child = nodes.getMethod("getChild", String.class);
            getCommand = nodes.getMethod("getCommand");
            source = context.getMethod("getSource");
            input = context.getMethod("getInput");
            factory = literal.getMethod("literal", String.class);
            executes = builder.getMethod("executes", command);
            then = builder.getMethod("then", builder);
            register = tree.getMethod("register", literal);
        }

        private Object literal(String name, int index) throws ReflectiveOperationException {
            Object builder = factory.invoke(null, name);
            String action = index == 0 ? "code" : name;
            actions[index] = Proxy.newProxyInstance(command.getClassLoader(), new Class<?>[]{command},
                    (proxy, method, args) -> {
                        if (method.getDeclaringClass() == Object.class) return objectMethod(proxy, method, args);
                        if (!"run".equals(method.getName()) || args == null || args.length != 1) return 0;
                        String line = (String) input.invoke(args[0]);
                        if (line == null || line.length() > 128) return 0;
                        // Redirected commands retain their outer input (e.g. execute as ... run).
                        // Require the entire direct line, including the selected child.
                        java.util.regex.Matcher parsed = LINE.matcher(line);
                        if (!parsed.matches() || !action.equals(parsed.group(1) == null ? "code" : parsed.group(1))) {
                            return 0;
                        }
                        return current() && handler.invoke(this, source.invoke(args[0]), action) ? 1 : 0;
                    });
            executes.invoke(builder, actions[index]);
            return builder;
        }

        boolean install() throws ReflectiveOperationException {
            Object root = getRoot.invoke(dispatcher);
            if (child.invoke(root, ROOT) != null) return false;
            Object builder = literal(ROOT, 0);
            for (int i = 0; i < CHILDREN.length; i++) then.invoke(builder, literal(CHILDREN[i], i + 1));
            // register() merges existing nodes; do not call it on a name collision.
            if (child.invoke(root, ROOT) != null) return false;
            node = register.invoke(dispatcher, builder);
            return current();
        }

        @Override
        boolean current() {
            try {
                if (node == null || child.invoke(getRoot.invoke(dispatcher), ROOT) != node
                        || getCommand.invoke(node) != actions[0]) return false;
                for (int i = 0; i < CHILDREN.length; i++) {
                    Object branch = child.invoke(node, CHILDREN[i]);
                    if (branch == null || getCommand.invoke(branch) != actions[i + 1]) return false;
                }
                return true;
            } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
                return false;
            }
        }
    }

    /** 1.12.2 sends completion requests to ICommand rather than receiving a Brigadier tree. */
    private static final class Legacy extends QqBindCommand implements InvocationHandler {
        private final PublicNames api;
        private final Object server;
        private final Object command;

        Legacy(PublicNames api, Object server, Object manager, Handler handler) {
            super(manager, handler);
            this.api = api;
            this.server = server;
            Class<?> contract = api.type("LegacyCommand");
            command = Proxy.newProxyInstance(contract.getClassLoader(), new Class<?>[]{contract}, this);
        }

        private Map<?, ?> commands() {
            return (Map<?, ?>) api.call("Commands.commandMap", dispatcher);
        }

        boolean install() {
            if (commands().containsKey(ROOT)) return false;
            api.call("LegacyHandler.register", dispatcher, command);
            return current();
        }

        @Override
        boolean current() {
            return commands().get(ROOT) == command;
        }

        private boolean player(Object[] args) {
            return args[0] == server && api.type("ServerPlayer").isInstance(args[1]);
        }

        private boolean is(Method method, String key) {
            return method.getName().equals(api.required("LegacyCommand." + key));
        }

        @Override
        public Object invoke(Object receiver, Method method, Object[] args) {
            if (method.getDeclaringClass() == Object.class) return objectMethod(receiver, method, args);
            if ("compareTo".equals(method.getName())) {
                return ROOT.compareTo((String) api.call("LegacyCommand.getName", args[0]));
            }
            if (is(method, "getName")) return ROOT;
            if (is(method, "getUsage")) return "/qqbind [status|help]";
            if (is(method, "getAliases")) return Collections.emptyList();
            if (is(method, "isUsernameIndex")) return false;
            if (is(method, "checkPermission")) return player(args);
            if (is(method, "getTabCompletions")) {
                String[] words = (String[]) args[2];
                List<String> suggestions = new ArrayList<>();
                if (player(args) && words.length == 1) {
                    for (String child : CHILDREN) if (child.startsWith(words[0])) suggestions.add(child);
                }
                return suggestions;
            }
            if (is(method, "execute")) {
                if (current() && player(args)) {
                    String[] words = (String[]) args[2];
                    if (words.length == 0) handler.invoke(this, args[1], "code");
                    else if (words.length == 1 && ("status".equals(words[0]) || "help".equals(words[0]))) {
                        handler.invoke(this, args[1], words[0]);
                    }
                }
                return null;
            }
            throw new UnsupportedOperationException("Unexpected legacy command method");
        }
    }
}
