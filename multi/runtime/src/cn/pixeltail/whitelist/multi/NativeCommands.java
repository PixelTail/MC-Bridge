package cn.pixeltail.whitelist.multi;

import com.google.gson.JsonObject;
import java.lang.invoke.MethodType;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.regex.Pattern;

/**
 * Dispatch the command already authorized by CommandPolicy on the current game thread.
 * The sender and result collector belong to this call alone. Never replace the global
 * Brigadier consumer, submit another game-thread task, invoke RCON or retry a command.
 */
final class NativeCommands {
    private static final int OUTPUT_LIMIT = 16384;
    private static final Pattern FORMATTING = Pattern.compile("(?i)\u00a7[0-9a-fk-orx]");
    private static final String OLD_DISPATCH = "Commands.executeCommand";
    private static final String ATTACH = "CommandSourceStack.withCallback";
    private static final String REPLACE = "CommandSourceStack.withSource";
    private static final String BRIGADIER_RESULT =
            "(Lcom/mojang/brigadier/context/CommandContext;ZI)V";

    private final PublicNames api;
    private final Object server;
    private final String dispatch;
    private final boolean legacy;
    private final boolean ready;

    NativeCommands(PublicNames api, Object server) {
        this.api = api;
        this.server = server;
        legacy = "1.12.2".equals(api.required("bridge.mc"));
        dispatch = legacy ? OLD_DISPATCH : api.has("Commands.performPrefixedCommand")
                ? "Commands.performPrefixedCommand" : "Commands.performCommand";
        ready = resolve();
    }

    boolean supported() {
        return ready;
    }

    private boolean available(String... keys) {
        for (String key : keys) {
            if (!api.available(key)) return false;
        }
        return true;
    }

    private static boolean publicInterface(Class<?> type) {
        return type.isInterface() && Modifier.isPublic(type.getModifiers());
    }

    private boolean resolve() {
        try {
            if (!available("MinecraftServer.isSameThread", "MinecraftServer.getCommands",
                    "Component.getString", "CommandSource.sendSystemMessage",
                    "CommandSource.acceptsSuccess", dispatch)) return false;
            Class<?> sender = api.type("CommandSource");
            if (!publicInterface(sender) || !api.type("MinecraftServer").isInstance(server)) return false;
            if (legacy) {
                return sender.isInstance(server) && api.argument(dispatch, 0) == sender
                        && returns(dispatch) == Integer.TYPE;
            }
            if (!available("MinecraftServer.createCommandSourceStack", ATTACH,
                    "CommandSource.acceptsFailure", "CommandSource.shouldInformAdmins")) return false;
            Class<?> stack = api.type("CommandSourceStack");
            if (api.argument(dispatch, 0) != stack || returns(ATTACH) != stack) return false;
            if (api.has(REPLACE)) {
                if (!api.available(REPLACE) || api.argument(REPLACE, 0) != sender) return false;
            } else {
                if (!available("CommandSourceStack.getPosition", "CommandSourceStack.getRotation",
                        "CommandSourceStack.getLevel", "CommandSourceStack.hasPermission",
                        "CommandSourceStack.getTextName", "CommandSourceStack.getDisplayName",
                        "CommandSourceStack.getEntity")) return false;
                stack.getConstructor(stackParameters());
            }
            Class<?> callback = api.argument(ATTACH, 0);
            if (!publicInterface(callback)) return false;
            if (api.has("class.CommandResultCallback")) {
                return callback == api.type("CommandResultCallback")
                        && available("CommandResultCallback.onResult",
                                     "CommandResultCallback.onSuccess", "CommandResultCallback.onFailure");
            }
            if (!"com.mojang.brigadier.ResultConsumer".equals(callback.getName())) return false;
            for (Method method : callback.getMethods()) {
                if (brigadierResult(method)) return true;
            }
            return false;
        } catch (NoSuchMethodException | RuntimeException | LinkageError missing) {
            return false;
        }
    }

    private Class<?> returns(String key) {
        return MethodType.fromMethodDescriptorString(api.required(key + ".desc"),
                PublicNames.class.getClassLoader()).returnType();
    }

    private Class<?>[] stackParameters() {
        return new Class<?>[] {
            api.type("CommandSource"), returns("CommandSourceStack.getPosition"),
            returns("CommandSourceStack.getRotation"), returns("CommandSourceStack.getLevel"),
            Integer.TYPE, String.class, api.type("Component"), api.type("MinecraftServer"),
            returns("CommandSourceStack.getEntity")
        };
    }

    private Object sourceStack(Object sender) {
        Object original = api.call("MinecraftServer.createCommandSourceStack", server);
        if (api.has(REPLACE)) return api.call(REPLACE, original, sender);

        // 1.13.2 through 1.16.5 expose the constructor, but not withSource.
        // Copy the server's context and never exceed its actual permission level.
        int permission = 4;
        while (permission >= 0 && !Boolean.TRUE.equals(
                api.call("CommandSourceStack.hasPermission", original, permission))) permission--;
        if (permission < 0) throw new IllegalStateException("Missing server permission.");
        return api.create("CommandSourceStack", stackParameters(), sender,
                api.call("CommandSourceStack.getPosition", original),
                api.call("CommandSourceStack.getRotation", original),
                api.call("CommandSourceStack.getLevel", original), permission,
                api.call("CommandSourceStack.getTextName", original),
                api.call("CommandSourceStack.getDisplayName", original), server,
                api.call("CommandSourceStack.getEntity", original));
    }

    private static String descriptor(Method method) {
        return MethodType.methodType(method.getReturnType(), method.getParameterTypes())
                .toMethodDescriptorString();
    }

    private boolean matches(Method method, String key) {
        return api.has(key) && api.required(key).equals(method.getName())
                && api.required(key + ".desc").equals(descriptor(method));
    }

    private static boolean brigadierResult(Method method) {
        return "onCommandComplete".equals(method.getName()) && BRIGADIER_RESULT.equals(descriptor(method));
    }

    private final class Capture implements InvocationHandler {
        private final StringBuilder text = new StringBuilder();
        private final Thread owner = Thread.currentThread();
        private final Object sender = proxy(api.type("CommandSource"));
        private boolean completed;
        private boolean failed;
        private int code;
        private boolean closed;

        private Object proxy(Class<?> contract) {
            return Proxy.newProxyInstance(contract.getClassLoader(), new Class<?>[]{contract}, this);
        }

        private void append(Object message) {
            if (text.length() >= OUTPUT_LIMIT) return;
            String raw = (String) api.call("Component.getString", message);
            if (raw == null) return;
            String cleaned = FORMATTING.matcher(raw).replaceAll("").trim();
            if (cleaned.isEmpty()) return;
            if (text.length() > 0) text.append('\n');
            int length = Math.min(OUTPUT_LIMIT - text.length(), cleaned.length());
            if (length > 0 && Character.isHighSurrogate(cleaned.charAt(length - 1))) length--;
            text.append(cleaned, 0, length);
        }

        private void result(boolean success, int value) {
            completed = true;
            if (!success) failed = true;
            if (success && !failed) code = value;
        }

        @Override
        public Object invoke(Object receiver, Method method, Object[] args) throws Throwable {
            if (method.getDeclaringClass() == Object.class) {
                switch (method.getName()) {
                    case "toString": return "PixelTail command collector";
                    case "hashCode": return System.identityHashCode(receiver);
                    case "equals": return receiver == args[0];
                    default: throw new UnsupportedOperationException();
                }
            }
            if (Thread.currentThread() != owner || closed) {
                // Late callbacks cannot turn an unknown outcome into success.
                if (method.getReturnType() == Void.TYPE) return null;
                if (method.getReturnType() == Boolean.TYPE) return false;
                throw new IllegalStateException("Command scope expired.");
            }
            if (receiver == sender) {
                if (matches(method, "CommandSource.sendSystemMessage")) {
                    append(args[0]);
                    return null;
                }
                if (matches(method, "CommandSource.acceptsSuccess")
                        || matches(method, "CommandSource.acceptsFailure")) return true;
                if (matches(method, "CommandSource.shouldInformAdmins")
                        || matches(method, "CommandSource.alwaysAccepts")) return false;
                // 1.12.2 ICommandSender also supplies the world, sender identity,
                // permission checks and position. Keep those of the console.
                if (legacy && method.getDeclaringClass().isInstance(server)) {
                    return method.invoke(server, args);
                }
            } else if (brigadierResult(method)) {
                result((Boolean) args[1], (Integer) args[2]);
                return null;
            } else if (matches(method, "CommandResultCallback.onResult")) {
                result((Boolean) args[0], (Integer) args[1]);
                return null;
            } else if (matches(method, "CommandResultCallback.onSuccess")) {
                // Java proxies also intercept interface default methods.
                result(true, (Integer) args[0]);
                return null;
            } else if (matches(method, "CommandResultCallback.onFailure")) {
                result(false, 0);
                return null;
            }
            throw new UnsupportedOperationException("Unsupported public command callback.");
        }

        private void run(String command) {
            Object commands = api.call("MinecraftServer.getCommands", server);
            if (legacy) {
                int successes = (Integer) api.call(dispatch, commands, sender, command);
                result(successes > 0, successes);
                return;
            }
            Object stack = sourceStack(sender);
            Object callback = proxy(api.argument(ATTACH, 0));
            Object scoped = api.call(ATTACH, stack, callback);
            api.call(dispatch, commands, scoped, command);
        }
    }

    private static JsonObject response(boolean ok, boolean blocked, int code, String output, String detail) {
        JsonObject result = new JsonObject();
        result.addProperty("ok", ok);
        result.addProperty("blocked", blocked);
        result.addProperty("result_code", code);
        result.addProperty("output", output);
        result.addProperty("detail", detail);
        return result;
    }

    JsonObject execute(String command, String actor) {
        Capture capture = null;
        try {
            if (!ready || !Boolean.TRUE.equals(api.call("MinecraftServer.isSameThread", server))) {
                return response(false, true, 0, "", "No verified command path on this game thread.");
            }
            capture = new Capture();
            capture.run(command);
            // In Brigadier, 0 is a valid successful result. Only the explicit
            // completion flag can distinguish it from a parse error or cancellation.
            boolean ok = capture.completed && !capture.failed;
            return response(ok, false, ok ? capture.code : 0, capture.text.toString(),
                    ok ? "Command executed." : capture.completed
                    ? "Command reported an execution error." : "Command completion was not confirmed.");
        } catch (RuntimeException | LinkageError failure) {
            // A native error can contain private identifiers or the original command.
            // It may also occur after a side effect, so never try a second dispatcher.
            return response(false, false, 0, "", "Command completion was not confirmed.");
        } finally {
            if (capture != null) capture.closed = true;
        }
    }
}
