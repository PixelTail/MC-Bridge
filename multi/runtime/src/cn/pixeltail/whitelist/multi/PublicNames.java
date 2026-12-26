package cn.pixeltail.whitelist.multi;

import java.io.IOException;
import java.io.InputStream;
import java.lang.invoke.MethodType;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Member;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;

/**
 * Resolve just the public members recorded for this exact game and loader.
 * Never guess by parameter count, scan private members or use setAccessible.
 * Native exception messages can contain commands, file names or player data.
 */
final class PublicNames {
    private final ClassLoader loader = PublicNames.class.getClassLoader();
    private final Properties names = new Properties();
    private final Map<String, Class<?>> types = new HashMap<>();
    private final Map<String, Member> members = new HashMap<>();

    static final class Missing extends IllegalStateException {
        private static final long serialVersionUID = 1L;

        Missing(String key, Throwable cause) {
            super(key + (cause == null ? "" : " " + cause.getClass().getSimpleName()));
        }
    }

    PublicNames() throws IOException {
        try (InputStream input = PublicNames.class.getResourceAsStream("/pixeltail-bridge.properties")) {
            if (input == null) {
                throw new IOException("No target metadata.");
            }
            names.load(input);
        }
        required("bridge.mc");
        required("bridge.loader");
    }

    String required(String key) {
        String value = names.getProperty(key, "");
        if (value.isEmpty()) throw new Missing(key, null);
        return value;
    }

    boolean has(String key) {
        return names.containsKey(key);
    }

    Class<?> type(String name) {
        Class<?> cls = types.get(name);
        if (cls == null) {
            try {
                cls = Class.forName(required("class." + name).replace('/', '.'), false, loader);
                types.put(name, cls);
            } catch (ClassNotFoundException | LinkageError failure) {
                throw new Missing(name, failure);
            }
        }
        return cls;
    }

    private Member resolve(String key) {
        Member cached = members.get(key);
        if (cached != null) return cached;
        Class<?> owner = type(key.substring(0, key.indexOf('.')));
        String name = required(key);
        String descriptor = required(key + ".desc");
        try {
            if ("field".equals(names.getProperty(key + ".kind"))) {
                Field field = owner.getField(name);
                if (field.getType() != MethodType.fromMethodDescriptorString("()" + descriptor, loader).returnType()) {
                    throw new Missing(key, null);
                }
                cached = field;
            } else {
                MethodType signature = MethodType.fromMethodDescriptorString(descriptor, loader);
                Method method = owner.getMethod(name, signature.parameterArray());
                if (!signature.returnType().isAssignableFrom(method.getReturnType())) throw new Missing(key, null);
                cached = method;
            }
            if (!Modifier.isPublic(cached.getDeclaringClass().getModifiers())) throw new Missing(key, null);
            members.put(key, cached);
            return cached;
        } catch (ReflectiveOperationException | LinkageError | TypeNotPresentException | SecurityException failure) {
            throw new Missing(key, failure);
        }
    }

    boolean available(String key) {
        if (!has(key)) return false;
        try {
            resolve(key);
            return true;
        } catch (Missing missing) {
            return false;
        }
    }

    Class<?> argument(String key, int index) {
        return ((Method) resolve(key)).getParameterTypes()[index];
    }

    int arity(String key) {
        return ((Method) resolve(key)).getParameterCount();
    }

    Object call(String key, Object instance, Object... args) {
        Member member = resolve(key);
        try {
            if (member instanceof Field) return ((Field) member).get(instance);
            return ((Method) member).invoke(instance, args);
        } catch (InvocationTargetException failure) {
            throw new Missing(key, failure.getCause());
        } catch (IllegalAccessException | IllegalArgumentException | LinkageError failure) {
            throw new Missing(key, failure);
        }
    }

    Object create(String name, Class<?>[] types, Object... args) {
        try {
            Constructor<?> ctor = type(name).getConstructor(types);
            return ctor.newInstance(args);
        } catch (ReflectiveOperationException | LinkageError failure) {
            throw new Missing(name, failure);
        }
    }
}
