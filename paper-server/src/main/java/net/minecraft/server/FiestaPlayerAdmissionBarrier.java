package net.minecraft.server;

import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/** Excludes new player admissions while an idle-only tier operation holds a lease. */
public final class FiestaPlayerAdmissionBarrier {
    public static final FiestaPlayerAdmissionBarrier INSTANCE = new FiestaPlayerAdmissionBarrier();

    private final AtomicReference<Lease> active = new AtomicReference<>();

    /** Both this call and the admission check must run on the server thread. */
    public Lease tryAcquire(final BooleanSupplier serverThread, final BooleanSupplier noPlayers) {
        if (!serverThread.getAsBoolean()) {
            throw new IllegalStateException("Player admission leases require the server thread");
        }
        if (!noPlayers.getAsBoolean()) {
            throw new IllegalStateException("Players are online; idle-only tiering is unavailable");
        }
        final Lease lease = new Lease();
        if (!this.active.compareAndSet(null, lease)) {
            throw new IllegalStateException("A player admission lease is already held");
        }
        return lease;
    }

    /** Called before PlayerList registers a new player. */
    public boolean blocksAdmission(final BooleanSupplier serverThread) {
        if (!serverThread.getAsBoolean()) {
            throw new IllegalStateException("Player admission checks require the server thread");
        }
        return this.active.get() != null;
    }

    public final class Lease implements AutoCloseable {
        private Lease() {}

        /** May be released by the tier worker after its operation finishes. */
        @Override
        public void close() {
            FiestaPlayerAdmissionBarrier.this.active.compareAndSet(this, null);
        }
    }
}
