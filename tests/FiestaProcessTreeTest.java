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
            process = new ProcessBuilder("/bin/sh", command.toString()).start();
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
            final int stoppedCount = Files.readAllLines(ticks).size();
            Thread.sleep(300L);
            check(Files.readAllLines(ticks).size() == stoppedCount,
                "a child process continued after its parent timed out");
            System.out.println("Fiesta process-tree timeout checks passed");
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
}
