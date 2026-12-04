package net.minecraft.server;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Map;

final class FiestaChunkyActivityGuard {
    enum Status {
        IDLE,
        ACTIVE,
        UNKNOWN
    }

    private FiestaChunkyActivityGuard() {}

    static Status check(final Object plugin) {
        if (plugin == null) {
            return Status.IDLE;
        }
        try {
            if (!Boolean.TRUE.equals(invoke(plugin, "isEnabled", new Class<?>[0]))) {
                return Status.UNKNOWN;
            }
            final Object chunky = invoke(plugin, "getChunky", new Class<?>[0]);
            if (chunky == null) {
                return Status.UNKNOWN;
            }
            final Object generationTasks = invoke(chunky, "getGenerationTasks", new Class<?>[0]);
            if (!(generationTasks instanceof Map<?, ?> generations)) {
                return Status.UNKNOWN;
            }
            if (!generations.isEmpty()) {
                return Status.ACTIVE;
            }
            final Object trimTasks = invoke(chunky, "getTrimTasks", new Class<?>[0]);
            if (!(trimTasks instanceof Map<?, ?> trims)) {
                return Status.UNKNOWN;
            }
            if (!trims.isEmpty()) {
                return Status.ACTIVE;
            }
            final Object finishingTasks = invoke(chunky, "hasFinishingTasks", new Class<?>[0]);
            if (!(finishingTasks instanceof Boolean finishing)) {
                return Status.UNKNOWN;
            }
            return finishing ? Status.ACTIVE : Status.IDLE;
        } catch (final ReflectiveOperationException | RuntimeException ex) {
            return Status.UNKNOWN;
        }
    }

    private static Object invoke(final Object target, final String name, final Class<?>[] parameterTypes,
                                 final Object... arguments)
        throws ReflectiveOperationException {
        final Method method = target.getClass().getMethod(name, parameterTypes);
        try {
            return method.invoke(target, arguments);
        } catch (final InvocationTargetException ex) {
            final Throwable cause = ex.getCause();
            if (cause instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            throw ex;
        }
    }
}
