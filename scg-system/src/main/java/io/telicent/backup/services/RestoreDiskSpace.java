/*
 *  Copyright (c) Telicent Ltd.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package io.telicent.backup.services;

import io.telicent.smart.cache.configuration.Configurator;
import org.apache.jena.atlas.iterator.Iter;
import org.apache.jena.system.Txn;
import org.apache.jena.tdb2.store.DatasetGraphSwitchable;
import org.apache.jena.tdb2.store.DatasetGraphTDB;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.FileVisitResult;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Collection;
import java.util.zip.GZIPInputStream;

/** Estimates additional space for a fresh-generation restore, while the old generation still exists. */
final class RestoreDiskSpace {
    static final String RESTORE_DISK_SPACE_CHECK = "RESTORE_DISK_SPACE_CHECK";
    static final String RESTORE_DISK_SPACE_FACTOR = "RESTORE_DISK_SPACE_FACTOR";
    static final long EMPTY_TDB2_BYTES = 200L * 1024 * 1024;
    /**
     * Compressed N-Quads bytes per quad assumed for a rollback point when the backup being restored has no quads to
     * measure the ratio from. Gzipped N-Quads are typically well under this.
     */
    static final long FALLBACK_COMPRESSED_BYTES_PER_QUAD = 64;
    /** Labels allowance per live quad when an empty backup provides no growth ratio. */
    static final long FALLBACK_LABEL_BYTES_PER_QUAD = 128;
    private static final Logger LOG = LoggerFactory.getLogger(RestoreDiskSpace.class);

    @FunctionalInterface
    interface SpaceProbe {
        long usableBytes(Path path) throws IOException;
    }

    @FunctionalInterface
    interface SameFileSystemProbe {
        boolean sameFileSystem(Path first, Path second) throws IOException;
    }

    static final SpaceProbe FILE_SYSTEM_SPACE = path -> Files.getFileStore(path).getUsableSpace();
    static SpaceProbe usableSpace = FILE_SYSTEM_SPACE;
    static final SameFileSystemProbe FILE_STORES =
            (first, second) -> Files.getFileStore(first).equals(Files.getFileStore(second));
    static SameFileSystemProbe sameFileSystem = FILE_STORES;

    /**
     * Space a dataset's fresh-generation restore needs on its TDB2 container's filesystem
     *
     * @param bytes              Required free bytes, with headroom
     * @param liveBytes          Current live generation's file sizes
     * @param rdfBytes           Uncompressed size of the backup's N-Quads
     * @param labelsBytes        Size of the backup's labels files
     * @param compressedRdfBytes Size of the backup's gzipped N-Quads file
     * @param backupQuads        Quads in the backup's N-Quads (one per line)
     */
    record Requirement(long bytes, long liveBytes, long rdfBytes, long labelsBytes, long compressedRdfBytes,
                       long backupQuads) { }

    /**
     * A dataset's share of the rollback point backup taken before the restore
     *
     * @param bytes       Estimated size of its files in the rollback point
     * @param liveQuads   Quads in the live dataset, which the rollback point backs up
     * @param requirement The dataset's restore requirement, measured from the backup being restored
     */
    record RollbackShare(long bytes, long liveQuads, Requirement requirement) { }

    /**
     * Space the rollback point needs at its peak, on the backup directory's filesystem
     *
     * @param bytes     Required free bytes: the backup's files times {@code copies}, with headroom
     * @param fileBytes Estimated size of the rollback point's files
     * @param copies    How many copies of the files exist at once while the backup is zipped (and encrypted)
     */
    record Rollback(long bytes, long fileBytes, int copies) {
        static final Rollback NONE = new Rollback(0, 0, 0);
    }

    private RestoreDiskSpace() { }

    static boolean enabled() throws IOException {
        String value = Configurator.get(RESTORE_DISK_SPACE_CHECK, text -> text, "true");
        if ("true".equalsIgnoreCase(value)) {
            return true;
        }
        if ("false".equalsIgnoreCase(value)) {
            return false;
        }
        throw new IOException("Invalid " + RESTORE_DISK_SPACE_CHECK + ": expected true or false");
    }

    static Requirement estimate(DatasetGraphSwitchable dataset, Path rdf, Path labels) throws IOException {
        final double factor;
        try {
            // Parse outside Configurator: its typed getter falls back to the default on parsing errors.
            factor = Double.parseDouble(Configurator.get(RESTORE_DISK_SPACE_FACTOR, text -> text, "2.0"));
        } catch (RuntimeException ex) {
            throw new IOException("Invalid " + RESTORE_DISK_SPACE_FACTOR + ": expected a finite number >= 1", ex);
        }
        if (!Double.isFinite(factor) || factor < 1) {
            throw new IOException("Invalid " + RESTORE_DISK_SPACE_FACTOR + ": expected a finite number >= 1");
        }
        DatasetGraphTDB current = (DatasetGraphTDB) dataset.get();
        long liveBytes = directoryBytes(Path.of(current.getLocation().getDirectoryPath()));
        long compressedRdfBytes = Files.size(rdf);
        long[] measured;
        // Read the entire stream: gzip's trailer wraps at 4 GiB, and compressed size is a poor store-size estimate.
        // This validates gzip integrity too, without writing an expanded copy or retaining the RDF in memory.
        LOG.info("[RESTORE] Measuring uncompressed backup {} for disk-space preflight", rdf);
        try (var file = Files.newInputStream(rdf);
             var input = new GZIPInputStream(file, 64 * 1024)) {
            measured = bytesAndLines(input);
        }
        long labelsBytes = Files.exists(labels) ? directoryBytes(labels) : 0;
        Requirement required = estimate(liveBytes, measured[0], labelsBytes, factor);
        return new Requirement(required.bytes(), required.liveBytes(), required.rdfBytes(), required.labelsBytes(),
                               compressedRdfBytes, measured[1]);
    }

    /** Counts a stream's bytes and its lines; a backup's N-Quads has one quad per line. */
    private static long[] bytesAndLines(InputStream input) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        long bytes = 0;
        long lines = 0;
        byte last = '\n';
        for (int read = input.read(buffer); read != -1; read = input.read(buffer)) {
            bytes += read;
            for (int i = 0; i < read; i++) {
                if (buffer[i] == '\n') {
                    lines++;
                }
            }
            last = buffer[read - 1];
        }
        // A final quad without a trailing newline is still a quad
        return new long[]{bytes, last == '\n' ? lines : lines + 1};
    }

    /**
     * Counts the quads in a live dataset, default and named graphs alike: what a rollback point would back up
     * <p>
     * This scans an index in a read transaction, which does not block ingest.
     * </p>
     */
    static long liveQuads(DatasetGraphSwitchable dataset) {
        return Txn.calculateRead(dataset, () -> Iter.count(dataset.find()));
    }

    /**
     * Estimates one dataset's share of the rollback point: its live data as gzipped N-Quads, plus its labels
     * <p>
     * The backup being restored was written the same way, so its compressed bytes per quad are scaled up to the live
     * quad count; data ingested since that backup is therefore counted, and the estimate never falls below the backup's
     * own size. The same growth factor applies to the labels backup: using its old size unchanged would omit
     * labels ingested since that backup.
     * </p>
     */
    static RollbackShare rollbackShare(Requirement required, long liveQuads) throws IOException {
        try {
            double scale = Math.max(1.0, (double) liveQuads / Math.max(1, required.backupQuads()));
            long rdf = required.backupQuads() > 0
                    ? scaledRollbackBytes(required.compressedRdfBytes(), scale)
                    : Math.max(required.compressedRdfBytes(),
                               Math.multiplyExact(liveQuads, FALLBACK_COMPRESSED_BYTES_PER_QUAD));
            long labels;
            if (required.backupQuads() > 0) {
                labels = scaledRollbackBytes(required.labelsBytes(), scale);
            } else if (required.labelsBytes() == 0) {
                labels = 0;
            } else {
                labels = Math.addExact(required.labelsBytes(),
                                       Math.multiplyExact(liveQuads, FALLBACK_LABEL_BYTES_PER_QUAD));
            }
            return new RollbackShare(Math.addExact(rdf, labels), liveQuads, required);
        } catch (ArithmeticException ex) {
            throw new IOException("Rollback point disk-space estimate exceeds the supported size", ex);
        }
    }

    private static long scaledRollbackBytes(long bytes, double scale) {
        double scaled = Math.ceil(bytes * scale);
        if (!Double.isFinite(scaled) || scaled >= Long.MAX_VALUE) {
            throw new ArithmeticException("Rollback estimate is too large");
        }
        return (long) scaled;
    }

    /**
     * Totals the rollback point's peak need: its files are written, then zipped beside them, and the zip may be
     * encrypted beside that before the copies that are no longer needed are deleted
     *
     * @param shares                 Each dataset's share of the rollback point
     * @param encrypted              Whether backups are encrypted
     * @param deleteGeneratedFiles   Whether intermediate copies are deleted ({@code BACKUP_DELETE_GENERATED_FILES})
     */
    static Rollback rollback(Collection<RollbackShare> shares, boolean encrypted, boolean deleteGeneratedFiles)
            throws IOException {
        // Files + zip; then zip + encrypted copy once the files are gone. Keeping the files means all three at once.
        int copies = encrypted && !deleteGeneratedFiles ? 3 : 2;
        try {
            long files = 0;
            for (RollbackShare share : shares) {
                files = Math.addExact(files, share.bytes());
            }
            long peak = Math.multiplyExact(files, copies);
            long headroom = peak / 10 + (peak % 10 == 0 ? 0 : 1);
            return new Rollback(Math.addExact(peak, headroom), files, copies);
        } catch (ArithmeticException ex) {
            throw new IOException("Rollback point disk-space estimate exceeds the supported size", ex);
        }
    }

    /**
     * Checks the backup directory's filesystem can hold the rollback point at its peak
     */
    static void checkRollback(Path backupDirectory, Rollback rollback) throws IOException {
        Path existing = existingAncestor(backupDirectory);
        long available = usable(existing, "the rollback point backup");
        if (available < rollback.bytes()) {
            throw new IOException("Insufficient disk space for the restore's rollback point backup: requires "
                    + rollback.bytes() + " bytes free (" + rollback.copies() + " copies of an estimated "
                    + rollback.fileBytes() + " bytes while it is zipped, plus 10% headroom), but only " + available
                    + " bytes are available on " + existing);
        }
        LOG.info("[RESTORE] Disk space check for the rollback point on {}: {} bytes required, {} available",
                 existing, rollback.bytes(), available);
    }

    /**
     * @return Whether the dataset's TDB2 container and the backup directory share a filesystem; assumed so if it
     * cannot be told, so that the rollback point is never left out of a check it belongs in
     */
    static boolean sharesFileSystem(DatasetGraphSwitchable dataset, Path backupDirectory) {
        try {
            return sameFileSystem.sameFileSystem(dataset.getContainerPath(), existingAncestor(backupDirectory));
        } catch (IOException | RuntimeException ex) {
            LOG.warn("[RESTORE] Cannot tell whether {} and {} share a filesystem; assuming they do: {}",
                     dataset.getContainerPath(), backupDirectory, ex.getMessage());
            return true;
        }
    }

    private static Path existingAncestor(Path path) throws IOException {
        Path existing = path.toAbsolutePath();
        while (existing != null && !Files.exists(existing)) {
            existing = existing.getParent();
        }
        if (existing == null) {
            throw new IOException("No existing directory contains " + path);
        }
        return existing;
    }

    private static long usable(Path path, String purpose) throws IOException {
        final long available;
        try {
            available = usableSpace.usableBytes(path);
        } catch (IOException | RuntimeException ex) {
            throw new IOException("Cannot determine usable disk space for " + purpose + " on " + path
                    + ": " + ex.getMessage(), ex);
        }
        if (available < 0) {
            throw new IOException("Cannot determine usable disk space for " + purpose + " on " + path);
        }
        return available;
    }

    static Requirement estimate(long liveBytes, long rdfBytes, long labelsBytes, double factor) throws IOException {
        try {
            double scaled = Math.ceil(rdfBytes * factor);
            if (!Double.isFinite(scaled) || scaled >= Long.MAX_VALUE) {
                throw new ArithmeticException("Restore estimate is too large");
            }
            long generation = Math.max(liveBytes, Math.addExact(EMPTY_TDB2_BYTES, (long) scaled));
            long stores = Math.addExact(generation, labelsBytes);
            long headroom = stores / 10 + (stores % 10 == 0 ? 0 : 1);
            return new Requirement(Math.addExact(stores, headroom), liveBytes, rdfBytes, labelsBytes, 0, 0);
        } catch (ArithmeticException ex) {
            throw new IOException("Restore disk-space estimate exceeds the supported size", ex);
        }
    }

    static void check(DatasetGraphSwitchable dataset, String name, Requirement required) throws IOException {
        check(dataset, name, required, Rollback.NONE);
    }

    /**
     * Checks the dataset's TDB2 container filesystem has room for its restore, plus the rollback point if that is to
     * be written to the same filesystem first
     *
     * @param rollback The rollback point still to be written to this filesystem, or {@link Rollback#NONE}
     */
    static void check(DatasetGraphSwitchable dataset, String name, Requirement required, Rollback rollback)
            throws IOException {
        Path container = dataset.getContainerPath();
        long available = usable(container, "TDB2 restore");
        final long total;
        try {
            total = Math.addExact(required.bytes(), rollback.bytes());
        } catch (ArithmeticException ex) {
            throw new IOException("Restore disk-space estimate exceeds the supported size", ex);
        }
        if (available < total) {
            String breakdown = rollback.bytes() == 0
                    ? "estimated generation and labels plus 10% headroom"
                    : "estimated generation and labels plus 10% headroom: " + required.bytes()
                      + "; rollback point backup on the same filesystem: " + rollback.bytes();
            throw new IOException("Insufficient disk space for TDB2 restore of " + name + ": requires "
                    + total + " bytes free (" + breakdown + "), but only " + available
                    + " bytes are available on " + container);
        }
        LOG.info("[RESTORE] Disk space check for {} on {}: {} bytes required, {} available "
                         + "(live generation: {}, uncompressed N-Quads: {}, labels backup: {}, rollback point: {})",
                 name, container, total, available, required.liveBytes(), required.rdfBytes(),
                 required.labelsBytes(), rollback.bytes());
    }

    private static long directoryBytes(Path directory) throws IOException {
        long[] total = {0};
        try {
            Files.walkFileTree(directory, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
                    if (attributes.isRegularFile()) {
                        total[0] = Math.addExact(total[0], attributes.size());
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (ArithmeticException ex) {
            throw new IOException("Directory size exceeds the supported size: " + directory, ex);
        }
        return total[0];
    }
}
