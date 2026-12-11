import ca.spottedleaf.moonrise.patches.chunk_system.io.FiestaRegionAccessTracker;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;

public final class FiestaRegionAccessTrackerDisabledTest {

    public static void main(final String[] args) throws Exception {
        require(System.getProperty("fiesta.worldTier.accessTrackingEnabled") == null,
            "default-mode test must not inherit an access-tracking override");
        final Path dimension = Files.createTempDirectory("fiesta-access-disabled-");
        try {
            FiestaRegionAccessTracker.recordAccess(dimension, 0, 0);
            require(!Files.exists(dimension.resolve(".world-tier")),
                "disabled tracking must not create world metadata");
            require(!FiestaRegionAccessTracker.isCold(dimension, 0, 0, 1_000L),
                "disabled tracking must not select a region as cold");
            require(!FiestaRegionAccessTracker.isTrackingHealthy(dimension),
                "disabled tracking must not report itself healthy");

            final Path access = dimension.resolve(".world-tier/access");
            Files.createDirectories(access);
            Files.writeString(access.resolve("r.0.0.touch"), "1\n");
            require(!FiestaRegionAccessTracker.isCold(dimension, 0, 0, 1_000L, Long.MAX_VALUE),
                "disabled tracking must ignore existing access metadata");
            System.out.println("Fiesta disabled region access tracking checks passed");
        } finally {
            deleteTree(dimension);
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
