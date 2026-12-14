package net.minecraft.server;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

public final class FiestaChunkyActivityGuardTest {
    public static void main(final String[] args) {
        check(FiestaChunkyActivityGuard.check(null) == FiestaChunkyActivityGuard.Status.IDLE,
            "an absent Chunky plugin should not block tiering");
        check(FiestaChunkyActivityGuard.check(new Plugin(true, new Chunky(Map.of(), Map.of())))
            == FiestaChunkyActivityGuard.Status.IDLE,
            "idle generation and trim maps should allow tiering");
        check(FiestaChunkyActivityGuard.check(new Plugin(true, new Chunky(Map.of(), Map.of(), true)))
            == FiestaChunkyActivityGuard.Status.ACTIVE,
            "finish callbacks should block tiering after generation leaves the active map");
        check(FiestaChunkyActivityGuard.check(new Plugin(true,
            new Chunky(Map.of(), Map.of(), false, Set.of(new FutureTask<>(() -> null)))))
            == FiestaChunkyActivityGuard.Status.ACTIVE,
            "queued Chunky work should block tiering before it enters the task map");
        final FutureTask<Void> completedTask = new FutureTask<>(() -> null);
        completedTask.run();
        check(FiestaChunkyActivityGuard.check(new Plugin(true,
            new Chunky(Map.of(), Map.of(), false, Set.of(completedTask))))
            == FiestaChunkyActivityGuard.Status.IDLE,
            "completed Chunky executor tasks should not block tiering");
        check(FiestaChunkyActivityGuard.check(new Plugin(true, new Chunky(Map.of("world", new Object()), Map.of())))
            == FiestaChunkyActivityGuard.Status.ACTIVE,
            "active generation should block tiering");
        check(FiestaChunkyActivityGuard.check(new Plugin(true, new Chunky(Map.of(), Map.of("world", new Object()))))
            == FiestaChunkyActivityGuard.Status.ACTIVE,
            "active trim should block tiering");
        check(FiestaChunkyActivityGuard.check(new Plugin(false, new Chunky(Map.of(), Map.of())))
            == FiestaChunkyActivityGuard.Status.UNKNOWN,
            "a disabled plugin should fail closed");
        check(FiestaChunkyActivityGuard.check(new Plugin(true, null))
            == FiestaChunkyActivityGuard.Status.UNKNOWN,
            "a missing Chunky runtime should fail closed");
        check(FiestaChunkyActivityGuard.check(new Plugin(true, new LegacyChunky()))
            == FiestaChunkyActivityGuard.Status.UNKNOWN,
            "a Chunky runtime without lifecycle state should fail closed");
        final InstalledChunky installed = new InstalledChunky();
        check(FiestaChunkyActivityGuard.check(new Plugin(true, installed)) == FiestaChunkyActivityGuard.Status.IDLE,
            "Chunky 1.5.3 should use its executor when no finishing-task API exists");
        final CountDownLatch running = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        installed.scheduler.executor.execute(() -> {
            running.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (final InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        });
        try {
            check(running.await(5, TimeUnit.SECONDS), "test executor did not start");
            check(FiestaChunkyActivityGuard.check(new Plugin(true, installed)) == FiestaChunkyActivityGuard.Status.ACTIVE,
                "an active Chunky worker must cover the task-finish callback window");
        } catch (final InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted while waiting for test executor", ex);
        } finally {
            release.countDown();
            installed.scheduler.executor.shutdownNow();
        }
        check(FiestaChunkyActivityGuard.check(new Object()) == FiestaChunkyActivityGuard.Status.UNKNOWN,
            "an unsupported plugin should fail closed");
        System.out.println("Fiesta Chunky activity guard checks passed");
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
        private final Map<?, ?> generations;
        private final Map<?, ?> trims;
        private final boolean finishing;
        private final Scheduler scheduler;

        Chunky(final Map<?, ?> generations, final Map<?, ?> trims) {
            this(generations, trims, false, Set.of());
        }

        Chunky(final Map<?, ?> generations, final Map<?, ?> trims, final boolean finishing) {
            this(generations, trims, finishing, Set.of());
        }

        Chunky(final Map<?, ?> generations, final Map<?, ?> trims, final boolean finishing,
               final Set<?> scheduledTasks) {
            this.generations = generations;
            this.trims = trims;
            this.finishing = finishing;
            this.scheduler = new Scheduler(scheduledTasks);
        }

        public Map<?, ?> getGenerationTasks() {
            return this.generations;
        }

        public Map<?, ?> getTrimTasks() {
            return this.trims;
        }

        public boolean hasFinishingTasks() {
            return this.finishing;
        }

        public Scheduler getScheduler() {
            return this.scheduler;
        }
    }

    public static final class Scheduler {
        private final Set<?> futures;

        Scheduler(final Set<?> futures) {
            this.futures = futures;
        }
    }

    public static final class LegacyChunky {
        public Map<?, ?> getGenerationTasks() {
            return Map.of();
        }

        public Map<?, ?> getTrimTasks() {
            return Map.of();
        }
    }

    public static final class InstalledChunky {
        private final Map<?, ?> generations = Map.of();
        private final Map<?, ?> trims = Map.of();
        private final InstalledScheduler scheduler = new InstalledScheduler();

        public Map<?, ?> getGenerationTasks() {
            return this.generations;
        }

        public Map<?, ?> getTrimTasks() {
            return this.trims;
        }

        public InstalledScheduler getScheduler() {
            return this.scheduler;
        }
    }

    public static final class InstalledScheduler {
        private final Set<?> futures = Set.of();
        private final ThreadPoolExecutor executor = new ThreadPoolExecutor(
            1, 1, 0, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>()
        );
    }

    private static void check(final boolean condition, final String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
