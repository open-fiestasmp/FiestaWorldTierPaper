package net.minecraft.server;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

public final class FiestaProcessTree {
    private static final long DESTROY_TIMEOUT_SECONDS = 10L;
    private static final Set<Long> ISOLATED_PROCESS_GROUPS = ConcurrentHashMap.newKeySet();
    private static final boolean LINUX = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("linux");

    private FiestaProcessTree() {}

    public static Process start(final ProcessBuilder builder) throws IOException {
        if (!LINUX) {
            return builder.start();
        }

        final List<String> command = new ArrayList<>(builder.command());
        command.add(0, "--");
        command.add(0, utility("setsid").toString());
        builder.command(command);
        final Process process = builder.start();
        if (process.isAlive() && !awaitIsolatedProcessGroup(process)) {
            destroy(process);
            throw new IOException("Could not isolate the Fiesta helper process group");
        }
        if (process.isAlive()) {
            ISOLATED_PROCESS_GROUPS.add(process.pid());
        }
        return process;
    }

    public static boolean waitFor(final Process process, final long timeout, final TimeUnit unit)
        throws InterruptedException {
        if (process.waitFor(timeout, unit)) {
            ISOLATED_PROCESS_GROUPS.remove(process.pid());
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

        if (ISOLATED_PROCESS_GROUPS.remove(process.pid())) {
            destroyProcessGroup(process.pid());
        }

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

    private static boolean awaitIsolatedProcessGroup(final Process process) {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1L);
        boolean interrupted = false;
        while (process.isAlive() && System.nanoTime() < deadline) {
            if (isIsolatedProcessGroup(process.pid())) {
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
                return true;
            }
            try {
                TimeUnit.MILLISECONDS.sleep(5L);
            } catch (final InterruptedException ex) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
        return !process.isAlive();
    }

    private static boolean isIsolatedProcessGroup(final long pid) {
        try {
            final String stat = Files.readString(Path.of("/proc", Long.toString(pid), "stat"));
            final int commandEnd = stat.lastIndexOf(')');
            if (commandEnd < 0) {
                return false;
            }
            final String[] fields = stat.substring(commandEnd + 2).trim().split("\\s+");
            return fields.length > 3
                && Long.parseLong(fields[2]) == pid
                && Long.parseLong(fields[3]) == pid;
        } catch (final Exception ignored) {
            return false;
        }
    }

    private static void destroyProcessGroup(final long pid) {
        Process killer = null;
        try {
            killer = new ProcessBuilder(utility("kill").toString(), "-KILL", "--", "-" + pid)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();
            if (!killer.waitFor(1L, TimeUnit.SECONDS)) {
                killer.destroyForcibly();
            }
        } catch (final IOException ignored) {
            // The descendant cleanup below remains the fallback.
        } catch (final InterruptedException ex) {
            if (killer != null) {
                killer.destroyForcibly();
            }
            Thread.currentThread().interrupt();
        }
    }

    private static Path utility(final String name) throws IOException {
        for (final Path path : List.of(Path.of("/usr/bin", name), Path.of("/bin", name))) {
            if (Files.isExecutable(path)) {
                return path;
            }
        }
        throw new IOException("Required Linux process utility is unavailable: " + name);
    }
}
