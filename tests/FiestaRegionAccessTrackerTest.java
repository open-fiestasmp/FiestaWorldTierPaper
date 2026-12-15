import ca.spottedleaf.moonrise.patches.chunk_system.io.FiestaRegionAccessTracker;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Comparator;

public final class FiestaRegionAccessTrackerTest {

    public static void main(final String[] args) throws Exception {
        System.setProperty("fiesta.worldTier.accessTrackingEnabled", "true");
        System.setProperty("fiesta.worldTier.accessRetryMillis", "1000");
        java.util.logging.Logger.getLogger(FiestaRegionAccessTracker.class.getName())
            .setLevel(java.util.logging.Level.OFF);
        final Path dimension = Files.createTempDirectory("fiesta-access-tracker-");
        final int regionX = -1;
        final int regionZ = 2;
        final Path marker = dimension.resolve(".world-tier/access/r.-1.2.touch");
        Path recoveryDimension = null;
        Path legacyDimension = null;
        Path linkedDimension = null;

        try {
            require(!FiestaRegionAccessTracker.isCold(dimension, regionX, regionZ, 1_000L),
                "a region with unknown history must remain hot");
            require(FiestaRegionAccessTracker.lastAccessMillis(dimension, regionX, regionZ) == 0L,
                "unknown history must not be treated as a timestamp");
            FiestaRegionAccessTracker.recordAccess(dimension, regionX, regionZ);
            require(Files.isRegularFile(marker), "Paper access must create a durable region timestamp");
            final long timestamp = Long.parseLong(Files.readString(marker).trim());
            require(FiestaRegionAccessTracker.lastAccessMillis(dimension, regionX, regionZ) >= timestamp,
                "the latest in-memory access must be reported");
            require(!FiestaRegionAccessTracker.isCold(dimension, regionX, regionZ, 1_000L, timestamp + 500L),
                "recently used region must not be cold");
            require(FiestaRegionAccessTracker.isCold(dimension, regionX, regionZ, 1_000L, timestamp + 2_000L),
                "region older than its configured threshold may be cold");

            recoveryDimension = Files.createTempDirectory("fiesta-access-recovery-");
            final Path worldTierDirectory = recoveryDimension.resolve(".world-tier");
            final Path accessDirectory = recoveryDimension.resolve(".world-tier/access");
            Files.createDirectories(accessDirectory);
            Files.setPosixFilePermissions(worldTierDirectory, PosixFilePermissions.fromString("rwx------"));
            Files.setPosixFilePermissions(accessDirectory, PosixFilePermissions.fromString("rwxrwxrwx"));
            FiestaRegionAccessTracker.recordAccess(recoveryDimension, 0, 0);
            require(!FiestaRegionAccessTracker.isTrackingHealthy(recoveryDimension),
                "unsafe metadata permissions must disable cold selection");
            require(FiestaRegionAccessTracker.lastAccessMillis(recoveryDimension, 0, 0) < 0L,
                "unhealthy tracking must not report a usable timestamp");
            require(FiestaRegionAccessTracker.trackingStartedMillis(recoveryDimension) < 0L,
                "unhealthy tracking must not report a continuous tracking window");
            final long recoveryStarted = System.currentTimeMillis();
            require(!FiestaRegionAccessTracker.isCold(recoveryDimension, 0, 0, 1_000L),
                "an unhealthy dimension must remain ineligible for cold selection");
            Files.setPosixFilePermissions(accessDirectory, PosixFilePermissions.fromString("rwx------"));
            FiestaRegionAccessTracker.recordAccess(recoveryDimension, 0, 0);
            require(!Files.exists(accessDirectory.resolve("r.0.0.touch")),
                "a failed dimension must observe its retry backoff after permissions are repaired");
            Thread.sleep(1_100L);
            FiestaRegionAccessTracker.recordAccess(recoveryDimension, 0, 0);
            require(FiestaRegionAccessTracker.isTrackingHealthy(recoveryDimension),
                "tracking must recover after the retry window when metadata permissions are repaired");
            require(FiestaRegionAccessTracker.trackingStartedMillis(recoveryDimension) >= recoveryStarted,
                "recovery must start a new continuous tracking window");
            require(Files.isRegularFile(accessDirectory.resolve("r.0.0.touch")),
                "the recovery attempt must persist the region access timestamp");

            legacyDimension = Files.createTempDirectory("fiesta-access-legacy-");
            final Path legacyAccess = legacyDimension.resolve(".world-tier/access");
            Files.createDirectories(legacyAccess);
            Files.setPosixFilePermissions(legacyDimension.resolve(".world-tier"), PosixFilePermissions.fromString("rwx------"));
            Files.setPosixFilePermissions(legacyAccess, PosixFilePermissions.fromString("rwx------"));
            final Path legacyMarker = legacyAccess.resolve("r.0.0.touch");
            final long legacyTimestamp = System.currentTimeMillis() - 10_000L;
            Files.writeString(legacyMarker, Long.toString(legacyTimestamp) + "\n");
            Files.setPosixFilePermissions(legacyMarker, PosixFilePermissions.fromString("rw-rw-r--"));
            require(!FiestaRegionAccessTracker.isCold(legacyDimension, 0, 0, 1_000L, legacyTimestamp + 2_000L),
                "history from before tracking began cannot establish coldness");
            require(FiestaRegionAccessTracker.isCold(legacyDimension, 0, 0, 1_000L,
                FiestaRegionAccessTracker.trackingStartedMillis(legacyDimension) + 2_000L),
                "a valid restored marker may become cold after continuous tracking");
            require(Files.getPosixFilePermissions(legacyMarker).equals(PosixFilePermissions.fromString("rw-------")),
                "a safe restored marker must be normalized to owner-only permissions");
            require(FiestaRegionAccessTracker.isTrackingHealthy(legacyDimension),
                "normalizing a valid restored marker must keep tracking healthy");

            linkedDimension = Files.createTempDirectory("fiesta-access-linked-");
            final Path linkedAccess = linkedDimension.resolve(".world-tier/access");
            Files.createDirectories(linkedAccess);
            Files.setPosixFilePermissions(linkedDimension.resolve(".world-tier"), PosixFilePermissions.fromString("rwx------"));
            Files.setPosixFilePermissions(linkedAccess, PosixFilePermissions.fromString("rwx------"));
            final Path linkedMarker = linkedAccess.resolve("r.0.0.touch");
            Files.writeString(linkedMarker, Long.toString(legacyTimestamp) + "\n");
            Files.setPosixFilePermissions(linkedMarker, PosixFilePermissions.fromString("rw-rw-r--"));
            Files.createLink(linkedAccess.resolve("marker-alias"), linkedMarker);
            require(!FiestaRegionAccessTracker.isCold(linkedDimension, 0, 0, 1_000L, legacyTimestamp + 2_000L),
                "a hard-linked marker must fail closed");
            require(Files.getPosixFilePermissions(linkedMarker).equals(PosixFilePermissions.fromString("rw-rw-r--")),
                "a hard-linked marker must not have its permissions changed");

            Files.writeString(marker, "invalid\n");
            require(!FiestaRegionAccessTracker.isCold(dimension, regionX, regionZ, 1_000L, timestamp + 100_000L),
                "corrupt access history must fail closed");

            System.out.println("Fiesta region access tracker checks passed");
        } finally {
            try {
                if (recoveryDimension != null) {
                    deleteTree(recoveryDimension);
                }
                if (legacyDimension != null) {
                    deleteTree(legacyDimension);
                }
                if (linkedDimension != null) {
                    deleteTree(linkedDimension);
                }
            } finally {
                deleteTree(dimension);
            }
        }
    }

    private static void require(final boolean condition, final String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static void deleteTree(final Path root) throws IOException {
        try (var paths = Files.walk(root)) {
            for (final Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }
}
