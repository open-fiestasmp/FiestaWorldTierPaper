package net.minecraft.server;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/** Coordinates offloads with the optional Fiesta build of Chunky. */
public final class FiestaChunkyTaskLock {
    private FiestaChunkyTaskLock() {}

    /** Returns null when Chunky already owns its task lock. */
    public static Lease tryAcquire(final Object plugin) throws IOException {
        if (plugin == null) {
            return new Lease(null, null);
        }

        final Path path = lockPath(plugin);
        if (Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Chunky task lock is missing or is not a regular file");
        }

        final FileChannel channel = FileChannel.open(path, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
        try {
            final FileLock lock;
            try {
                lock = channel.tryLock();
            } catch (final OverlappingFileLockException ex) {
                channel.close();
                return null;
            }
            if (lock == null) {
                channel.close();
                return null;
            }
            return new Lease(channel, lock);
        } catch (final IOException | RuntimeException ex) {
            if (channel.isOpen()) {
                try {
                    channel.close();
                } catch (final IOException closeFailure) {
                    ex.addSuppressed(closeFailure);
                }
            }
            throw ex;
        }
    }

    private static Path lockPath(final Object plugin) throws IOException {
        try {
            if (!Boolean.TRUE.equals(invoke(plugin, "isEnabled"))) {
                throw new IOException("Chunky is not enabled");
            }
            final Object chunky = invoke(plugin, "getChunky");
            if (chunky == null) {
                throw new IOException("Chunky runtime is unavailable");
            }
            final Object value = invoke(chunky, "getTaskProcessLockPath");
            if (!(value instanceof Path path)) {
                throw new IOException("Chunky does not expose its task lock path");
            }
            return path.toAbsolutePath().normalize();
        } catch (final ReflectiveOperationException | RuntimeException ex) {
            throw new IOException("Chunky does not expose a usable task lock", ex);
        }
    }

    private static Object invoke(final Object target, final String name) throws ReflectiveOperationException {
        final Method method = target.getClass().getMethod(name);
        try {
            return method.invoke(target);
        } catch (final InvocationTargetException ex) {
            final Throwable cause = ex.getCause();
            if (cause instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            throw ex;
        }
    }

    public static final class Lease implements AutoCloseable {
        private final FileChannel channel;
        private final FileLock lock;
        private boolean closed;

        private Lease(final FileChannel channel, final FileLock lock) {
            this.channel = channel;
            this.lock = lock;
        }

        @Override
        public synchronized void close() throws IOException {
            if (this.closed) {
                return;
            }
            this.closed = true;
            IOException failure = null;
            if (this.lock != null && this.lock.isValid()) {
                try {
                    this.lock.release();
                } catch (final IOException ex) {
                    failure = ex;
                }
            }
            if (this.channel != null && this.channel.isOpen()) {
                try {
                    this.channel.close();
                } catch (final IOException ex) {
                    if (failure == null) {
                        failure = ex;
                    } else {
                        failure.addSuppressed(ex);
                    }
                }
            }
            if (failure != null) {
                throw failure;
            }
        }
    }
}
