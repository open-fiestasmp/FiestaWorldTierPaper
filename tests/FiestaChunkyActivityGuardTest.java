package net.minecraft.server;

import java.util.Map;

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

        Chunky(final Map<?, ?> generations, final Map<?, ?> trims) {
            this(generations, trims, false);
        }

        Chunky(final Map<?, ?> generations, final Map<?, ?> trims, final boolean finishing) {
            this.generations = generations;
            this.trims = trims;
            this.finishing = finishing;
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
    }

    public static final class LegacyChunky {
        public Map<?, ?> getGenerationTasks() {
            return Map.of();
        }

        public Map<?, ?> getTrimTasks() {
            return Map.of();
        }
    }

    private static void check(final boolean condition, final String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
