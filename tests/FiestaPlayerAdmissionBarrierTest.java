import net.minecraft.server.FiestaPlayerAdmissionBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

public final class FiestaPlayerAdmissionBarrierTest {
    public static void main(final String[] args) throws Exception {
        final FiestaPlayerAdmissionBarrier barrier = new FiestaPlayerAdmissionBarrier();
        expectFailure(() -> barrier.tryAcquire(() -> false, () -> true));
        expectFailure(() -> barrier.tryAcquire(() -> true, () -> false));
        expectFailure(() -> barrier.blocksAdmission(() -> false));
        require(!barrier.blocksAdmission(() -> true), "initial admission should be open");
        final var first = barrier.tryAcquire(() -> true, () -> true);
        require(barrier.blocksAdmission(() -> true), "lease must block admission");
        expectFailure(() -> barrier.tryAcquire(() -> true, () -> true));
        try (var worker = Executors.newSingleThreadExecutor()) {
            worker.submit(first::close).get(2, TimeUnit.SECONDS);
        }
        require(!barrier.blocksAdmission(() -> true), "worker release must reopen admission");
        try (var second = barrier.tryAcquire(() -> true, () -> true)) {
            first.close();
            require(barrier.blocksAdmission(() -> true), "old lease must not release a new lease");
        }
        require(!barrier.blocksAdmission(() -> true), "close must reopen admission");
        System.out.println("Fiesta player admission barrier checks passed");
    }

    private static void expectFailure(final Runnable action) {
        try {
            action.run();
        } catch (final IllegalStateException expected) {
            return;
        }
        throw new AssertionError("expected IllegalStateException");
    }

    private static void require(final boolean condition, final String message) {
        if (!condition) throw new AssertionError(message);
    }
}
