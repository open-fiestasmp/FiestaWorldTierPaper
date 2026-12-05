package net.minecraft.server;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

public final class FiestaChunkyTaskLockTest {
    public static void main(final String[] args) throws Exception {
        final Path directory = Files.createTempDirectory("fiesta-chunky-lock-");
        final Path lockPath = directory.resolve("active-task.lock");
        Files.createFile(lockPath);
        final Plugin plugin = new Plugin(true, new Chunky(lockPath));

        final FiestaChunkyTaskLock.Lease lease = FiestaChunkyTaskLock.tryAcquire(plugin);
        check(lease != null, "idle Chunky should let the offloader acquire the process lock");
        check(!tryLockFromAnotherOwner(lockPath), "the offloader lock must block new Chunky tasks");
        lease.close();
        check(tryLockFromAnotherOwner(lockPath), "closing the lease should let Chunky start again");

        final FileChannel heldChannel = FileChannel.open(lockPath, StandardOpenOption.WRITE);
        final FileLock held = heldChannel.tryLock();
        check(held != null, "test could not acquire the Chunky lock");
        check(FiestaChunkyTaskLock.tryAcquire(plugin) == null,
            "an active Chunky task must prevent an offload lease");
        held.release();
        heldChannel.close();

        check(FiestaChunkyTaskLock.tryAcquire(null) != null,
            "an absent Chunky plugin should not block an offload");
        expectIOException(() -> FiestaChunkyTaskLock.tryAcquire(new OldPlugin()),
            "an older plugin without the lock API must fail closed");
        expectIOException(() -> FiestaChunkyTaskLock.tryAcquire(new Plugin(false, new Chunky(lockPath))),
            "a disabled Chunky plugin must fail closed");
        checkConcurrentAdmission(plugin);
        Files.delete(lockPath);
        Files.delete(directory);
        System.out.println("Fiesta Chunky task lock checks passed");
    }

    private static void checkConcurrentAdmission(final Plugin plugin) throws Exception {
        for (int attempt = 0; attempt < 20; ++attempt) {
            final CountDownLatch ready = new CountDownLatch(2);
            final CountDownLatch start = new CountDownLatch(1);
            final AtomicInteger acquired = new AtomicInteger();
            final Runnable contender = () -> {
                ready.countDown();
                try {
                    start.await();
                    final FiestaChunkyTaskLock.Lease lease = FiestaChunkyTaskLock.tryAcquire(plugin);
                    if (lease != null) {
                        acquired.incrementAndGet();
                        Thread.sleep(5);
                        lease.close();
                    }
                } catch (final Exception ex) {
                    throw new AssertionError(ex);
                }
            };
            final Thread first = new Thread(contender);
            final Thread second = new Thread(contender);
            first.start();
            second.start();
            ready.await();
            start.countDown();
            first.join();
            second.join();
            check(acquired.get() == 1, "concurrent Chunky and offload admission must have one winner");
        }
    }

    private static boolean tryLockFromAnotherOwner(final Path path) throws IOException {
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.WRITE)) {
            try {
                final FileLock lock = channel.tryLock();
                if (lock == null) {
                    return false;
                }
                lock.release();
                return true;
            } catch (final OverlappingFileLockException ex) {
                return false;
            }
        }
    }

    private static void expectIOException(final IOAction action, final String message) throws Exception {
        try {
            action.run();
        } catch (final IOException expected) {
            return;
        }
        throw new AssertionError(message);
    }

    private static void check(final boolean condition, final String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    @FunctionalInterface
    private interface IOAction {
        void run() throws Exception;
    }

    public static final class Plugin {
        private final boolean enabled;
        private final Object chunky;

        Plugin(final boolean enabled, final Object chunky) {
            this.enabled = enabled;
            this.chunky = chunky;
        }

        public boolean isEnabled() {
            return this.enabled;
        }

        public Object getChunky() {
            return this.chunky;
        }
    }

    public static final class Chunky {
        private final Path lockPath;

        Chunky(final Path lockPath) {
            this.lockPath = lockPath;
        }

        public Path getTaskProcessLockPath() {
            return this.lockPath;
        }
    }

    public static final class OldPlugin {
        public boolean isEnabled() {
            return true;
        }

        public Object getChunky() {
            return new Object();
        }
    }
}
