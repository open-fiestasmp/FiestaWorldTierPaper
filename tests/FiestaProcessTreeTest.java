package net.minecraft.server;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.concurrent.TimeUnit;

public final class FiestaProcessTreeTest {
    public static void main(final String[] args) throws Exception {
        final Path directory = Files.createTempDirectory("fiesta-process-tree-");
        final Path childScript = directory.resolve("child.py");
        final Path childPid = directory.resolve("child.pid");
        final Path ticks = directory.resolve("ticks.log");
        final Path command = directory.resolve("command.sh");
        Files.writeString(childScript,
            "import sys, time\n"
                + "while True:\n"
                + "    with open(sys.argv[1], 'a', encoding='utf-8') as output:\n"
                + "        output.write('tick\\n')\n"
                + "    time.sleep(0.05)\n");
        Files.writeString(command, "#!/bin/sh\n"
            + "set -eu\n"
            + "python3 '" + childScript + "' '" + ticks + "' &\n"
            + "child=$!\n"
            + "printf '%s\\n' \"$child\" > '" + childPid + "'\n"
            + "wait \"$child\"\n");
        Files.setPosixFilePermissions(command, PosixFilePermissions.fromString("rwx------"));

        Process process = null;
        try {
            process = FiestaProcessTree.start(new ProcessBuilder("/bin/sh", command.toString()));
            final long startupDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3L);
            while ((!Files.isRegularFile(childPid) || !Files.isRegularFile(ticks))
                && System.nanoTime() < startupDeadline) {
                Thread.sleep(10L);
            }
            check(Files.isRegularFile(childPid), "the child process did not start");
            check(Files.isRegularFile(ticks), "the child process did not write its liveness log");
            check(!FiestaProcessTree.waitFor(process, 100L, TimeUnit.MILLISECONDS),
                "the command should time out");
            check(!process.isAlive(), "the timed-out parent process is still running");
            checkProcessStopped(Long.parseLong(Files.readString(childPid).trim()),
                "the timed-out child process is still running");
            final int stoppedCount = Files.readAllLines(ticks).size();
            Thread.sleep(300L);
            check(Files.readAllLines(ticks).size() == stoppedCount,
                "a child process continued after its parent timed out");

            final Path interruptedPid = directory.resolve("interrupted-child.pid");
            final Path interruptedTicks = directory.resolve("interrupted-ticks.log");
            final Path interruptedCommand = directory.resolve("interrupted-command.sh");
            Files.writeString(interruptedCommand, "#!/bin/sh\n"
                + "set -eu\n"
                + "python3 '" + childScript + "' '" + interruptedTicks + "' &\n"
                + "child=$!\n"
                + "printf '%s\\n' \"$child\" > '" + interruptedPid + "'\n"
                + "wait \"$child\"\n");
            Files.setPosixFilePermissions(interruptedCommand, PosixFilePermissions.fromString("rwx------"));
            final Process interruptedProcess = FiestaProcessTree.start(
                new ProcessBuilder("/bin/sh", interruptedCommand.toString())
            );
            final Thread waiter = new Thread(() -> {
                try {
                    interruptedProcess.waitFor(30L, TimeUnit.SECONDS);
                } catch (final InterruptedException ex) {
                    FiestaProcessTree.destroy(interruptedProcess);
                    Thread.currentThread().interrupt();
                }
            });
            try {
                final long interruptedStartupDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3L);
                while ((!Files.isRegularFile(interruptedPid) || !Files.isRegularFile(interruptedTicks))
                    && System.nanoTime() < interruptedStartupDeadline) {
                    Thread.sleep(10L);
                }
                check(Files.isRegularFile(interruptedPid), "the interrupted child process did not start");
                check(Files.isRegularFile(interruptedTicks), "the interrupted child process did not write its liveness log");
                waiter.start();
                Thread.sleep(50L);
                waiter.interrupt();
                waiter.join(TimeUnit.SECONDS.toMillis(3L));
                check(!waiter.isAlive(), "the interrupted process waiter did not exit");
                check(!interruptedProcess.isAlive(), "the interrupted parent process is still running");
                checkProcessStopped(Long.parseLong(Files.readString(interruptedPid).trim()),
                    "the interrupted child process is still running");
                final int interruptedStoppedCount = Files.readAllLines(interruptedTicks).size();
                Thread.sleep(300L);
                check(Files.readAllLines(interruptedTicks).size() == interruptedStoppedCount,
                    "a child process continued after its parent wait was interrupted");
            } finally {
                if (waiter.isAlive()) {
                    waiter.interrupt();
                    waiter.join(TimeUnit.SECONDS.toMillis(3L));
                }
                if (interruptedProcess.isAlive()) {
                    FiestaProcessTree.destroy(interruptedProcess);
                }
                if (Files.isRegularFile(interruptedPid)) {
                    final long pid = Long.parseLong(Files.readString(interruptedPid).trim());
                    ProcessHandle.of(pid).ifPresent(ProcessHandle::destroyForcibly);
                }
            }
            System.out.println("Fiesta process-tree timeout and interruption checks passed");
        } finally {
            if (process != null && process.isAlive()) {
                FiestaProcessTree.destroy(process);
            }
            if (Files.isRegularFile(childPid)) {
                final long pid = Long.parseLong(Files.readString(childPid).trim());
                ProcessHandle.of(pid).ifPresent(ProcessHandle::destroyForcibly);
            }
            try (var paths = Files.walk(directory)) {
                for (final Path path : paths.sorted((left, right) -> right.compareTo(left)).toList()) {
                    Files.deleteIfExists(path);
                }
            }
        }
    }

    private static void check(final boolean condition, final String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static void checkProcessStopped(final long pid, final String message) throws InterruptedException {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3L);
        while (ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false) && System.nanoTime() < deadline) {
            Thread.sleep(10L);
        }
        check(!ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false), message);
    }
}
