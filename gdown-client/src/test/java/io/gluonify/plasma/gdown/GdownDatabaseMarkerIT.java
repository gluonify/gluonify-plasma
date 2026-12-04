package io.gluonify.plasma.gdown;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The packaged jar, read as the builder (Bup) reads it: Bup copies the application's run-time classpath into a folder as {@code <groupId>.<artifactId>-<version>.jar},
 * keeps the jars whose name starts with a trusted group ({@code io.gluonify.plasma.}) and looks each one up for the entry {@code META-INF/gluonify/gdown-database}
 * ({@code GdownDatabaseInference.fromMarker}: {@code ZipFile.getEntry}, names only, nothing decompressed). Run by failsafe after {@code package}.
 *
 * @author David CABILLIC
 */
class GdownDatabaseMarkerIT {

    /** The trusted group Bup reads by default ({@code ServiceInference.DEFAULT_TRUSTED_GROUPS}). */
    static final String TRUSTED_GROUP = "io.gluonify.plasma";

    @Test
    void theBuiltJarCarriesTheDedicatedDatabaseMarkerWhereBupLooks(@TempDir final Path classpath) throws IOException {

        final Path jar = Path.of(System.getProperty("gluonify.gdown.jar"));
        assertTrue(Files.isRegularFile(jar), "packaged jar " + jar);
        Files.copy(jar, classpath.resolve(TRUSTED_GROUP + "." + jar.getFileName()));
        assertEquals(List.of(TRUSTED_GROUP + "." + jar.getFileName()), trustedJarsWithMarker(classpath));
    }

    @Test
    void bothMarkersAreFilesOfTheBuiltJar() throws IOException {

        try (ZipFile zip = new ZipFile(System.getProperty("gluonify.gdown.jar"))) {
            for (final String name : List.of(ServiceMarkerTest.DIR + GdownDriver.SERVICE, ServiceMarkerTest.DATABASE_MARKER)) {
                final ZipEntry entry = zip.getEntry(name);
                assertNotNull(entry, name);
                assertFalse(entry.isDirectory(), name);
            }
        }
    }

    /** Bup's reading: the jars of the folder named after the trusted group whose entry {@code META-INF/gluonify/gdown-database} exists. */
    private static List<String> trustedJarsWithMarker(final Path classpath) throws IOException {

        final List<Path> jars;
        try (Stream<Path> s = Files.list(classpath)) {
            jars = s.filter(p -> p.getFileName().toString().startsWith(TRUSTED_GROUP + ".") && p.getFileName().toString().endsWith(".jar")).sorted().toList();
        }
        final List<String> out = new ArrayList<>();
        for (final Path j : jars) {
            try (ZipFile zip = new ZipFile(j.toFile())) {
                if (zip.getEntry(ServiceMarkerTest.DATABASE_MARKER) != null) {
                    out.add(j.getFileName().toString());
                }
            }
        }
        return out;
    }
}
