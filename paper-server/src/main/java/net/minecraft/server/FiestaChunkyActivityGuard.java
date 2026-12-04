package net.minecraft.server;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;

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
            final Object scheduler = invoke(chunky, "getScheduler", new Class<?>[0]);
            if (scheduler == null) {
                return Status.UNKNOWN;
            }
            final Object scheduledTasks = readField(scheduler, "futures");
            if (!(scheduledTasks instanceof Set<?> futures)) {
                return Status.UNKNOWN;
            }
            for (final Object task : futures) {
                if (!(task instanceof Future<?> future)) {
                    return Status.UNKNOWN;
                }
                if (!future.isDone()) {
                    return Status.ACTIVE;
                }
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
            try {
                final Object finishingTasks = invoke(chunky, "hasFinishingTasks", new Class<?>[0]);
                if (!(finishingTasks instanceof Boolean finishing)) {
                    return Status.UNKNOWN;
                }
                return finishing ? Status.ACTIVE : Status.IDLE;
            } catch (final NoSuchMethodException ex) {
                final Object executor = readField(scheduler, "executor");
                if (!(executor instanceof ThreadPoolExecutor pool)) {
                    return Status.UNKNOWN;
                }
                return pool.getActiveCount() == 0 ? Status.IDLE : Status.ACTIVE;
            }
        } catch (final ReflectiveOperationException | RuntimeException ex) {
            return Status.UNKNOWN;
        }
    }

    private static Object readField(final Object target, final String name) throws ReflectiveOperationException {
        final Field field = target.getClass().getDeclaredField(name);
        if (!field.trySetAccessible()) {
            throw new IllegalAccessException("Cannot inspect Chunky scheduler state");
        }
        return field.get(target);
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
