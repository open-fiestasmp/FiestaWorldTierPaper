package net.minecraft.server;

import java.util.concurrent.TimeUnit;

public final class FiestaProcessTree {
    private FiestaProcessTree() {}

    public static boolean waitFor(final Process process, final long timeout, final TimeUnit unit)
        throws InterruptedException {
        if (process.waitFor(timeout, unit)) {
            return true;
        }
        destroy(process);
        return false;
    }

    public static void destroy(final Process process) {
        process.toHandle().descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
        try {
            process.waitFor(10L, TimeUnit.SECONDS);
        } catch (final InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
