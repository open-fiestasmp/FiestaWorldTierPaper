package ca.spottedleaf.moonrise.patches.chunk_system.io;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Tracks region-level chunk I/O use for conservative cold-region selection. */
public final class FiestaRegionAccessTracker {

    private static final Logger LOGGER = Logger.getLogger(FiestaRegionAccessTracker.class.getName());
    private static final boolean TRACKING_ENABLED = Boolean.parseBoolean(
        System.getProperty("fiesta.worldTier.accessTrackingEnabled", "false"));
    private static final long TRACKING_STARTED_MILLIS = System.currentTimeMillis();
    private static final long WRITE_INTERVAL_MILLIS = configuredWriteIntervalMillis();
    private static final long RETRY_INTERVAL_MILLIS = configuredRetryIntervalMillis();
    private static final Set<PosixFilePermission> PRIVATE_FILE_PERMISSIONS = Set.of(
        PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE
    );
    private static final ConcurrentHashMap<RegionKey, Long> LAST_ACCESS = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<RegionKey, Long> LAST_PERSISTED = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Path, Long> UNHEALTHY_ROOTS = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Path, Long> TRACKING_EPOCHS = new ConcurrentHashMap<>();

    private FiestaRegionAccessTracker() { }

    private static long configuredWriteIntervalMillis() {
        try {
            return Math.max(1_000L, Long.parseLong(
                System.getProperty("fiesta.worldTier.accessWriteIntervalMillis", "60000")));
        } catch (final NumberFormatException ex) {
            return 1_000L;
        }
    }

    private static long configuredRetryIntervalMillis() {
        try {
            return Math.max(1_000L, Long.parseLong(
                System.getProperty("fiesta.worldTier.accessRetryMillis", "60000")));
        } catch (final NumberFormatException ex) {
            return 60_000L;
        }
    }

    /** Record a read/write request before it waits for the region I/O lease. */
    public static void recordAccess(final Path dimensionRoot, final int regionX, final int regionZ) {
        if (!TRACKING_ENABLED) {
            return;
        }
        final Path root = dimensionRoot.toAbsolutePath().normalize();
        final RegionKey key = new RegionKey(root, regionX, regionZ);
        final long now = System.currentTimeMillis();
        LAST_ACCESS.merge(key, now, Math::max);
        final Long recoveryToken = UNHEALTHY_ROOTS.get(root);
        if (recoveryToken != null && now < recoveryToken) {
            return;
        }
        final boolean recovering = recoveryToken != null;

        try {
            LAST_PERSISTED.compute(key, (ignored, persisted) -> {
                try {
                    final long previous = recovering ? 0L : (persisted == null ? readTimestamp(key) : persisted);
                    if (previous > 0L && now - previous < WRITE_INTERVAL_MILLIS) {
                        return previous;
                    }
                    writeTimestamp(key, now);
                    return now;
                } catch (final IOException ex) {
                    throw new AccessWriteFailure(ex);
                }
            });
            if (recoveryToken != null) {
                TRACKING_EPOCHS.merge(root, System.currentTimeMillis(), Math::max);
                UNHEALTHY_ROOTS.remove(root, recoveryToken);
            }
        } catch (final AccessWriteFailure ex) {
            markUnhealthy(root, ex.failure);
        }
    }

    public static boolean isCold(final Path dimensionRoot, final int regionX, final int regionZ,
                                 final long coldAgeMillis) {
        return isCold(dimensionRoot, regionX, regionZ, coldAgeMillis, System.currentTimeMillis());
    }

    public static boolean isCold(final Path dimensionRoot, final int regionX, final int regionZ,
                                  final long coldAgeMillis, final long nowMillis) {
        if (coldAgeMillis <= 0L || nowMillis <= 0L) {
            return false;
        }
        final long lastAccess = lastAccessMillis(dimensionRoot, regionX, regionZ);
        final long started = trackingStartedMillis(dimensionRoot);
        final long observed = Math.max(lastAccess, started);
        return lastAccess > 0L && started > 0L && nowMillis >= observed && nowMillis - observed >= coldAgeMillis;
    }

    /** Returns zero for unknown history and minus one when tracking is unavailable. */
    public static long lastAccessMillis(final Path dimensionRoot, final int regionX, final int regionZ) {
        if (!TRACKING_ENABLED) return -1L;
        final Path root = dimensionRoot.toAbsolutePath().normalize();
        if (UNHEALTHY_ROOTS.containsKey(root)) {
            return -1L;
        }
        final RegionKey key = new RegionKey(root, regionX, regionZ);
        final long persisted;
        try {
            persisted = readTimestamp(key);
        } catch (final IOException ex) {
            markUnhealthy(root, ex);
            return -1L;
        }
        return Math.max(LAST_ACCESS.getOrDefault(key, 0L), persisted);
    }

    /** The earliest time from which this process can attest to access tracking. */
    public static long trackingStartedMillis(final Path dimensionRoot) {
        if (!isTrackingHealthy(dimensionRoot)) return -1L;
        return Math.max(TRACKING_STARTED_MILLIS,
            TRACKING_EPOCHS.getOrDefault(dimensionRoot.toAbsolutePath().normalize(), 0L));
    }

    public static boolean isTrackingHealthy(final Path dimensionRoot) {
        return TRACKING_ENABLED && !UNHEALTHY_ROOTS.containsKey(dimensionRoot.toAbsolutePath().normalize());
    }

    private static void markUnhealthy(final Path root, final IOException failure) {
        TRACKING_EPOCHS.merge(root, System.currentTimeMillis(), Math::max);
        LAST_PERSISTED.keySet().removeIf(key -> key.dimensionRoot.equals(root));
        final long retryAt = System.currentTimeMillis() + RETRY_INTERVAL_MILLIS;
        final AtomicBoolean firstFailure = new AtomicBoolean();
        UNHEALTHY_ROOTS.compute(root, (ignored, previous) -> {
            firstFailure.set(previous == null);
            return previous == null ? retryAt : Math.max(previous + 1L, retryAt);
        });
        if (firstFailure.get()) {
            LOGGER.log(Level.WARNING, "Fiesta region access tracking failed for " + root
                + "; cold offload is disabled for this dimension", failure);
        }
    }

    private static long readTimestamp(final RegionKey key) throws IOException {
        final Path marker = markerPath(key);
        validateAccessDirectories(key);
        if (!Files.exists(marker, LinkOption.NOFOLLOW_LINKS)) {
            return 0L;
        }
        if (Files.isSymbolicLink(marker) || !Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Unsafe Fiesta region access marker: " + marker);
        }
        restrictLegacyMarkerPermissions(key, marker);

        final String value;
        try (final FileChannel channel = FileChannel.open(marker, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            if (channel.size() > 32L) {
                throw new IOException("Unsafe Fiesta region access marker: " + marker);
            }
            final ByteBuffer data = ByteBuffer.allocate(33);
            while (data.hasRemaining() && channel.read(data) >= 0) {
                // Read at most one byte beyond the accepted marker size.
            }
            if (data.position() > 32) {
                throw new IOException("Unsafe Fiesta region access marker: " + marker);
            }
            data.flip();
            value = java.nio.charset.StandardCharsets.US_ASCII.decode(data).toString().trim();
        }
        try {
            final long timestamp = Long.parseLong(value);
            if (timestamp <= 0L) {
                throw new IOException("Invalid Fiesta region access timestamp: " + marker);
            }
            final long now = System.currentTimeMillis();
            return timestamp > now + TimeUnit.MINUTES.toMillis(5) ? now : timestamp;
        } catch (final NumberFormatException ex) {
            throw new IOException("Invalid Fiesta region access timestamp: " + marker, ex);
        }
    }

    private static void restrictLegacyMarkerPermissions(final RegionKey key, final Path marker) throws IOException {
        final Path root = key.dimensionRoot;
        final Path worldTier = root.resolve(".world-tier");
        final Path accessDirectory = worldTier.resolve("access");
        final UserPrincipal owner = Files.getOwner(root, LinkOption.NOFOLLOW_LINKS);
        if (!owner.equals(Files.getOwner(worldTier, LinkOption.NOFOLLOW_LINKS))
            || !owner.equals(Files.getOwner(accessDirectory, LinkOption.NOFOLLOW_LINKS))
            || !owner.equals(Files.getOwner(marker, LinkOption.NOFOLLOW_LINKS))) {
            throw new IOException("Fiesta region access marker owner does not match its private directories: " + marker);
        }
        final Object linkCount = Files.getAttribute(marker, "unix:nlink", LinkOption.NOFOLLOW_LINKS);
        if (!(linkCount instanceof Number count) || count.longValue() != 1L) {
            throw new IOException("Fiesta region access marker is not a single-link file: " + marker);
        }
        final Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(marker, LinkOption.NOFOLLOW_LINKS);
        if (!permissions.equals(PRIVATE_FILE_PERMISSIONS)) {
            Files.setAttribute(marker, "posix:permissions", PRIVATE_FILE_PERMISSIONS, LinkOption.NOFOLLOW_LINKS);
        }
        if (!Files.getPosixFilePermissions(marker, LinkOption.NOFOLLOW_LINKS).equals(PRIVATE_FILE_PERMISSIONS)) {
            throw new IOException("Could not restrict Fiesta region access marker permissions: " + marker);
        }
    }

    private static void writeTimestamp(final RegionKey key, final long timestamp) throws IOException {
        final Path root = key.dimensionRoot;
        if (Files.isSymbolicLink(root) || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Unsafe Fiesta dimension root for access tracking: " + root);
        }
        final Path worldTier = root.resolve(".world-tier");
        final Path accessDirectory = worldTier.resolve("access");
        createPrivateDirectory(worldTier);
        createPrivateDirectory(accessDirectory);
        validateAccessDirectories(key);

        final Path marker = markerPath(key);
        final Path temporary = Files.createTempFile(accessDirectory, marker.getFileName().toString(), ".tmp",
            PosixFilePermissions.asFileAttribute(Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)));
        try {
            try (final FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                final ByteBuffer data = ByteBuffer.wrap((Long.toString(timestamp) + "\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                while (data.hasRemaining()) {
                    channel.write(data);
                }
                channel.force(true);
            }
            try {
                Files.move(temporary, marker, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (final AtomicMoveNotSupportedException ex) {
                throw new IOException("Atomic Fiesta access-marker publication is unsupported", ex);
            }
            try (final FileChannel directory = FileChannel.open(accessDirectory, StandardOpenOption.READ)) {
                directory.force(true);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static void createPrivateDirectory(final Path directory) throws IOException {
        if (Files.isSymbolicLink(directory)) {
            throw new IOException("Fiesta access tracking directory is a symlink: " + directory);
        }
        if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
            Files.createDirectory(directory, PosixFilePermissions.asFileAttribute(Set.of(
                PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE
            )));
        }
        if (Files.isSymbolicLink(directory) || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Fiesta access tracking path is not a directory: " + directory);
        }
        Files.setPosixFilePermissions(directory, Set.of(
            PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE
        ));
    }

    private static void validateAccessDirectories(final RegionKey key) throws IOException {
        final Path root = key.dimensionRoot;
        if (Files.isSymbolicLink(root) || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Unsafe Fiesta dimension root for access tracking: " + root);
        }
        for (final Path directory : new Path[] { root.resolve(".world-tier"), root.resolve(".world-tier/access") }) {
            if (Files.isSymbolicLink(directory)) {
                throw new IOException("Fiesta access tracking directory is a symlink: " + directory);
            }
            if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
                continue;
            }
            if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)
                || !directory.toRealPath(LinkOption.NOFOLLOW_LINKS).startsWith(root.toRealPath(LinkOption.NOFOLLOW_LINKS))) {
                throw new IOException("Unsafe Fiesta access tracking directory: " + directory);
            }
            final Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(directory, LinkOption.NOFOLLOW_LINKS);
            if (permissions.stream().anyMatch(permission -> switch (permission) {
                case GROUP_READ, GROUP_WRITE, GROUP_EXECUTE, OTHERS_READ, OTHERS_WRITE, OTHERS_EXECUTE -> true;
                default -> false;
            })) {
                throw new IOException("Fiesta access tracking directory permissions are too broad: " + directory);
            }
        }
    }

    private static Path markerPath(final RegionKey key) {
        return key.dimensionRoot.resolve(".world-tier").resolve("access")
            .resolve("r." + key.x + "." + key.z + ".touch");
    }

    private record RegionKey(Path dimensionRoot, int x, int z) { }

    private static final class AccessWriteFailure extends RuntimeException {
        private final IOException failure;

        private AccessWriteFailure(final IOException cause) {
            super(cause);
            this.failure = cause;
        }
    }
}
