package net.minecraft.server;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Base64;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Optional local control for the isolated tier mover. All paths must be private to the server user. */
public final class FiestaTierControl {
    private static final Logger LOGGER = LoggerFactory.getLogger(FiestaTierControl.class);
    private static final String DIRECTORY = "fiesta.worldTier.controlDirectory";
    private static FileChannel startupChannel;
    private static FileLock startupLock;
    private static ServerSocketChannel listener;
    private static volatile boolean stopping;
    private static final Set<ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO.RegionTieringLease> ORPHANS = ConcurrentHashMap.newKeySet();

    private FiestaTierControl() {}

    /** Called before opening world data. The mover takes an exclusive lock on the same file. */
    public static synchronized void beginStartup() throws IOException {
        final String configured = System.getProperty(DIRECTORY);
        if (configured == null) return;
        if (startupChannel != null) throw new IOException("Tier startup gate already opened");
        final Path directory = Path.of(configured);
        if (!directory.isAbsolute() || !directory.equals(directory.normalize())
            || !directory.toRealPath().equals(directory)
            || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)
            || !Files.getPosixFilePermissions(directory, LinkOption.NOFOLLOW_LINKS)
                .equals(Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE))
            || !Files.getOwner(directory, LinkOption.NOFOLLOW_LINKS).equals(Files.getOwner(Path.of("/proc/self")))) {
            throw new IOException("Tier control directory must be a private, owned, real directory");
        }
        final Path path = directory.resolve("control.lock");
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
            || !Files.getOwner(path, LinkOption.NOFOLLOW_LINKS).equals(Files.getOwner(directory))
            || !Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS)
                .equals(Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE))
            || ((Number)Files.getAttribute(path, "unix:nlink", LinkOption.NOFOLLOW_LINKS)).longValue() != 1) {
            throw new IOException("Tier startup lock must be a private, owned regular file");
        }
        final FileChannel channel = FileChannel.open(path, StandardOpenOption.READ, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
        try {
            final FileLock lock = channel.tryLock();
            if (lock == null) {
                throw new IOException("Tier mover holds the startup gate");
            }
            if (Files.exists(directory.resolve("control.sock"), LinkOption.NOFOLLOW_LINKS)) {
                lock.close();
                throw new IOException("Tier control socket already exists; inspect the previous server before removing it");
            }
            startupChannel = channel;
            startupLock = lock;
        } catch (final Throwable failure) {
            channel.close();
            throw failure;
        }
    }

    /** Starts the local endpoint after world initialization and releases the startup gate. */
    public static synchronized void ready(final MinecraftServer server) throws IOException {
        if (startupChannel == null) return;
        final Path socket = Path.of(System.getProperty(DIRECTORY)).resolve("control.sock");
        // Never remove an unknown existing socket. A stale endpoint requires operator cleanup.
        listener = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
        try {
            listener.bind(UnixDomainSocketAddress.of(socket));
            Files.setPosixFilePermissions(socket, Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
            final ServerSocketChannel bound = listener;
            Thread.ofVirtual().name("Fiesta tier control").start(() -> serve(bound, server));
            releaseStartup();
        } catch (final Throwable failure) {
            listener.close();
            listener = null;
            throw failure;
        }
    }

    private static void serve(final ServerSocketChannel bound, final MinecraftServer server) {
        while (!stopping && bound.isOpen()) {
            try {
                final SocketChannel client = bound.accept();
                Thread.ofVirtual().name("Fiesta tier permit").start(() -> handle(client, server));
            } catch (final IOException ex) {
                if (!stopping) LOGGER.warn("Tier control listener stopped", ex);
                return;
            }
        }
    }

    private static String readLine(final BufferedReader reader) throws IOException {
        final StringBuilder line = new StringBuilder();
        for (int i = 0; i < 512; ++i) {
            final int c = reader.read();
            if (c < 0) return null;
            if (c == '\n') return line.toString();
            if (c < 32 || c > 126) throw new IOException("Invalid tier control message");
            line.append((char)c);
        }
        throw new IOException("Tier control message too long");
    }

    private static void reply(final BufferedWriter writer, final String message) throws IOException {
        writer.write(message);
        writer.write('\n');
        writer.flush();
    }

    private static void handle(final SocketChannel client, final MinecraftServer server) {
        try (client;
             final BufferedReader reader = new BufferedReader(Channels.newReader(client, StandardCharsets.US_ASCII));
             final BufferedWriter writer = new BufferedWriter(Channels.newWriter(client, StandardCharsets.US_ASCII))) {
            final String request = readLine(reader);
            if (request == null) return;
            final String[] parts = request.split(" ", -1);
            if (parts.length != 4 || !parts[0].equals("ACQUIRE")) {
                reply(writer, "ERR request");
                return;
            }
            final var dimension = switch (parts[1]) {
                case "overworld" -> net.minecraft.world.level.Level.OVERWORLD;
                case "nether" -> net.minecraft.world.level.Level.NETHER;
                case "end" -> net.minecraft.world.level.Level.END;
                default -> throw new IOException("Unknown tier dimension");
            };
            final int x = Integer.parseInt(parts[2]);
            final int z = Integer.parseInt(parts[3]);
            final var world = server.getLevel(dimension);
            if (world == null || stopping || !moverGateHeld()) {
                reply(writer, "ERR world");
                return;
            }
            final var future = ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO
                .acquireTieringLease(world, x, z);
            final ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO.RegionTieringLease lease;
            try {
                lease = future.get(10, TimeUnit.SECONDS);
            } catch (final Exception ex) {
                if (!future.cancel(false)) future.thenAccept(held -> held.close());
                reply(writer, "ERR unavailable");
                return;
            }
            if (stopping) {
                lease.close();
                reply(writer, "ERR stopping");
                return;
            }
            boolean released = false;
            try {
                final String root = Base64.getUrlEncoder().withoutPadding().encodeToString(
                    lease.dimensionRoot().toAbsolutePath().normalize().toString().getBytes(StandardCharsets.UTF_8));
                reply(writer, "OK " + ProcessHandle.current().pid() + " " + root);
                String command;
                while ((command = readLine(reader)) != null) {
                    if (command.equals("PING")) {
                        reply(writer, stopping ? "ERR stopping" : "HELD");
                    } else if (command.equals("ACCESS")) {
                        final long access = ca.spottedleaf.moonrise.patches.chunk_system.io.FiestaRegionAccessTracker
                            .lastAccessMillis(lease.dimensionRoot(), x, z);
                        final long started = ca.spottedleaf.moonrise.patches.chunk_system.io.FiestaRegionAccessTracker
                            .trackingStartedMillis(lease.dimensionRoot());
                        reply(writer, stopping || access < 0L || started <= 0L
                            ? "ERR access" : "ACCESS " + access + " " + started);
                    } else if (command.equals("RELEASE")) {
                        lease.close();
                        released = true;
                        reply(writer, "RELEASED");
                        return;
                    } else {
                        reply(writer, "ERR request");
                        return;
                    }
                }
            } finally {
                if (!released) {
                    // The mover may still be removing files. Keep the barrier until
                    // process exit if its connection disappears without a release.
                    ORPHANS.add(lease);
                    LOGGER.error("Tier control disconnected without release; retaining barriers until the mover gate is free");
                    Thread.ofVirtual().name("Fiesta tier orphan recovery").start(() -> recoverOrphan(lease));
                }
            }
        } catch (final IOException | RuntimeException ex) {
            LOGGER.debug("Tier control connection closed", ex);
        }
    }

    private static synchronized boolean moverGateHeld() throws IOException {
        final Path path = Path.of(System.getProperty(DIRECTORY)).resolve("control.lock");
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            try (FileLock lock = channel.tryLock()) {
                return lock == null;
            } catch (final OverlappingFileLockException ex) {
                return false;
            }
        }
    }

    private static void recoverOrphan(final ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO.RegionTieringLease lease) {
        final Path path = Path.of(System.getProperty(DIRECTORY)).resolve("control.lock");
        while (true) {
            try {
                synchronized (FiestaTierControl.class) {
                    try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                         FileLock lock = channel.tryLock()) {
                        if (lock != null) {
                            lease.close();
                            ORPHANS.remove(lease);
                            return;
                        }
                    } catch (final OverlappingFileLockException ignored) {
                        // A startup or another recovery owns the gate.
                    }
                }
                Thread.sleep(1000);
            } catch (final IOException ex) {
                LOGGER.error("Could not recover orphaned tier lease; barriers remain held", ex);
                return;
            } catch (final InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /** Stop accepting new permits before saving worlds. Existing permits remain held. */
    public static void beginStopping() {
        stopping = true;
    }

    /** Called after world shutdown. */
    public static synchronized void stop() {
        stopping = true;
        if (listener != null) {
            try {
                listener.close();
                Files.deleteIfExists(Path.of(System.getProperty(DIRECTORY)).resolve("control.sock"));
            } catch (final IOException ex) {
                LOGGER.warn("Could not close tier control listener", ex);
            }
            listener = null;
        }
        releaseStartup();
    }

    private static void releaseStartup() {
        try {
            if (startupLock != null) startupLock.close();
        } catch (final IOException ex) {
            LOGGER.warn("Could not release tier startup lock", ex);
        } finally {
            startupLock = null;
            try {
                if (startupChannel != null) startupChannel.close();
            } catch (final IOException ex) {
                LOGGER.warn("Could not close tier startup channel", ex);
            }
            startupChannel = null;
        }
    }
}
