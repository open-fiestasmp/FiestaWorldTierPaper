package net.minecraft.server;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

public final class FiestaProcessTree {
    private static final long DESTROY_TIMEOUT_SECONDS = 10L;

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
        final ProcessHandle root = process.toHandle();
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(DESTROY_TIMEOUT_SECONDS);
        final Set<ProcessHandle> descendants = new LinkedHashSet<>();
        boolean interrupted = false;

        while (root.isAlive() && System.nanoTime() < deadline) {
            final List<ProcessHandle> current = root.descendants().toList();
            if (current.isEmpty()) {
                break;
            }
            descendants.addAll(current);
            for (final ProcessHandle descendant : current) {
                descendant.destroyForcibly();
            }
            for (final ProcessHandle descendant : current) {
                interrupted |= waitForExit(descendant, deadline);
            }
        }

        root.destroyForcibly();
        while (process.isAlive() && System.nanoTime() < deadline) {
            try {
                process.waitFor(Math.max(1L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            } catch (final InterruptedException ex) {
                interrupted = true;
            }
        }
        for (final ProcessHandle descendant : descendants) {
            if (descendant.isAlive()) {
                descendant.destroyForcibly();
                interrupted |= waitForExit(descendant, deadline);
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static boolean waitForExit(final ProcessHandle process, final long deadline) {
        boolean interrupted = false;
        while (process.isAlive() && System.nanoTime() < deadline) {
            try {
                TimeUnit.MILLISECONDS.sleep(10L);
            } catch (final InterruptedException ex) {
                interrupted = true;
            }
        }
        return interrupted;
    }
}
