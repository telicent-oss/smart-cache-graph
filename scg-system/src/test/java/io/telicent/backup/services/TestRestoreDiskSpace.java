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
import io.telicent.smart.cache.configuration.sources.PropertiesSource;
import org.apache.jena.dboe.base.file.Location;
import org.apache.jena.tdb2.store.DatasetGraphSwitchable;
import org.apache.jena.tdb2.store.DatasetGraphTDB;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Properties;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TestRestoreDiskSpace {
    private static final Properties CONFIG = new Properties();
    @TempDir Path directory;
    private DatasetGraphSwitchable dataset;
    private Path rdf;
    private Path labels;

    @BeforeAll
    static void configure() {
        Configurator.addSource(new PropertiesSource(CONFIG));
    }

    @BeforeEach
    void setup() throws Exception {
        dataset = mock(DatasetGraphSwitchable.class);
        var tdb = mock(DatasetGraphTDB.class);
        when(dataset.get()).thenReturn(tdb);
        Path live = Files.createDirectory(directory.resolve("Data-0001"));
        Files.write(live.resolve("index.dat"), new byte[123]);
        when(tdb.getLocation()).thenReturn(Location.create(live));
        when(dataset.getContainerPath()).thenReturn(directory);
        rdf = directory.resolve("backup.nq.gz");
        labels = Files.createDirectory(directory.resolve("labels"));
    }

    @AfterEach
    void cleanup() {
        CONFIG.clear();
        RestoreDiskSpace.usableSpace = RestoreDiskSpace.FILE_SYSTEM_SPACE;
        RestoreDiskSpace.sameFileSystem = RestoreDiskSpace.FILE_STORES;
    }

    @Test
    void countsExpandedConcatenatedGzipAndNestedLabelBackups() throws Exception {
        byte[] data = new byte[2 * 1024 * 1024];
        for (int member = 0; member < 2; member++) {
            try (var output = new GZIPOutputStream(Files.newOutputStream(rdf,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND))) {
                output.write(data);
            }
        }
        Files.write(Files.createDirectory(labels.resolve("nested")).resolve("sst"), new byte[456]);
        var required = RestoreDiskSpace.estimate(dataset, rdf, labels);
        assertEquals(4L * 1024 * 1024, required.rdfBytes());
        assertTrue(Files.size(rdf) < required.rdfBytes() / 100);
        assertEquals(123, required.liveBytes());
        assertEquals(456, required.labelsBytes());
        assertEquals(RestoreDiskSpace.estimate(123, 4L * 1024 * 1024, 456, 2).bytes(), required.bytes());
        assertEquals(Files.size(rdf), required.compressedRdfBytes());
        assertEquals(1, required.backupQuads(), "Zero bytes contain no newline, so one unterminated line");
    }

    @Test
    void liveGenerationIsAFloorAndHeadroomIncludesLabels() throws Exception {
        var required = RestoreDiskSpace.estimate(1_000_000_000, 10, 123, 2);
        assertEquals(1_100_000_136L, required.bytes());
    }

    @Test
    void backupLargerThanLiveStoreAndSizesBeyondFourGiBAreNotCappedOrTruncated() throws Exception {
        long expanded = 5L * 1024 * 1024 * 1024;
        long expectedStore = RestoreDiskSpace.EMPTY_TDB2_BYTES + 2 * expanded;
        var required = RestoreDiskSpace.estimate(123, expanded, 0, 2);
        assertEquals(expectedStore + expectedStore / 10 + (expectedStore % 10 == 0 ? 0 : 1), required.bytes());
        assertTrue(required.bytes() > expanded);
    }

    @Test
    void emptyBackupStillAllowsForAnEmptyTdb2Store() throws Exception {
        assertTrue(RestoreDiskSpace.estimate(0, 0, 0, 2).bytes() > RestoreDiskSpace.EMPTY_TDB2_BYTES);
    }

    @Test
    void exactBoundaryPassesAndOneByteShortFailsOnTheDatasetFileSystem() throws Exception {
        var required = RestoreDiskSpace.estimate(1_000_000_000, 0, 0, 2);
        RestoreDiskSpace.usableSpace = path -> {
            assertEquals(directory, path);
            return required.bytes();
        };
        assertDoesNotThrow(() -> RestoreDiskSpace.check(dataset, "test", required));
        RestoreDiskSpace.usableSpace = path -> required.bytes() - 1;
        var failure = assertThrows(IOException.class, () -> RestoreDiskSpace.check(dataset, "test", required));
        assertTrue(failure.getMessage().contains("requires " + required.bytes()));
        assertTrue(failure.getMessage().contains((required.bytes() - 1) + " bytes are available"));
        assertTrue(failure.getMessage().contains(directory.toString()));
    }

    @Test
    void unknownSpaceAndFilesystemErrorsFailClosed() throws Exception {
        var required = RestoreDiskSpace.estimate(0, 0, 0, 2);
        RestoreDiskSpace.usableSpace = path -> -1;
        assertThrows(IOException.class, () -> RestoreDiskSpace.check(dataset, "test", required));
        RestoreDiskSpace.usableSpace = path -> { throw new IOException("filesystem unavailable"); };
        assertThrows(IOException.class, () -> RestoreDiskSpace.check(dataset, "test", required));
    }

    @Test
    void malformedGzipAndOverflowDoNotProduceAnUnderestimate() throws Exception {
        Files.writeString(rdf, "not gzip");
        assertThrows(IOException.class, () -> RestoreDiskSpace.estimate(dataset, rdf, labels));
        assertThrows(IOException.class, () -> RestoreDiskSpace.estimate(Long.MAX_VALUE, 1, 0, 2));
        assertThrows(IOException.class, () -> RestoreDiskSpace.estimate(1, Long.MAX_VALUE, 0, 2));
    }

    @Test
    void onlyAnExplicitFalseDisablesTheCheck() throws Exception {
        assertTrue(RestoreDiskSpace.enabled());
        CONFIG.put(RestoreDiskSpace.RESTORE_DISK_SPACE_CHECK, "false");
        assertFalse(RestoreDiskSpace.enabled());
        CONFIG.put(RestoreDiskSpace.RESTORE_DISK_SPACE_CHECK, "not-a-boolean");
        assertThrows(IOException.class, RestoreDiskSpace::enabled);
    }

    @Test
    void configuredFactorIsUsedAndInvalidFactorsAreRejected() throws Exception {
        try (var output = new GZIPOutputStream(Files.newOutputStream(rdf))) {
            output.write(new byte[1000]);
        }
        CONFIG.put(RestoreDiskSpace.RESTORE_DISK_SPACE_FACTOR, "3");
        assertEquals(RestoreDiskSpace.estimate(123, 1000, 0, 3).bytes(),
                     RestoreDiskSpace.estimate(dataset, rdf, labels).bytes());
        for (String factor : new String[]{"0", "-1", "NaN", "Infinity", "garbage"}) {
            CONFIG.put(RestoreDiskSpace.RESTORE_DISK_SPACE_FACTOR, factor);
            assertThrows(IOException.class, () -> RestoreDiskSpace.estimate(dataset, rdf, labels), factor);
        }
    }

    private void writeQuads(String text) throws IOException {
        try (var output = new GZIPOutputStream(Files.newOutputStream(rdf))) {
            output.write(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
    }

    private static RestoreDiskSpace.Requirement backupOf(long compressed, long quads, long labels) {
        return new RestoreDiskSpace.Requirement(0, 0, 0, labels, compressed, quads);
    }

    @Test
    void countsOneQuadPerLineWhetherOrNotTheLastLineEnds() throws Exception {
        writeQuads("<urn:a> <urn:p> <urn:o> .\n<urn:b> <urn:p> <urn:o> .\n<urn:c> <urn:p> <urn:o> .\n");
        assertEquals(3, RestoreDiskSpace.estimate(dataset, rdf, labels).backupQuads());
        writeQuads("<urn:a> <urn:p> <urn:o> .\n<urn:b> <urn:p> <urn:o> .\n<urn:c> <urn:p> <urn:o> .");
        assertEquals(3, RestoreDiskSpace.estimate(dataset, rdf, labels).backupQuads());
    }

    @Test
    void rollbackShareScalesTheBackupUpToTheLiveDataButNeverBelowIt() throws Exception {
        var backup = backupOf(1000, 100, 50);
        assertEquals(1500 + 75, RestoreDiskSpace.rollbackShare(backup, 150).bytes(), "RDF and labels ingested since the backup");
        assertEquals(1000 + 50, RestoreDiskSpace.rollbackShare(backup, 40).bytes(), "Never below the backup");
        assertEquals(1000 + 50, RestoreDiskSpace.rollbackShare(backup, 100).bytes());
    }

    @Test
    void rollbackLabelsGrowWithTheLiveDataset() throws Exception {
        var backup = backupOf(1000, 100, 1_000_000);
        var required = RestoreDiskSpace.rollbackShare(backup, 10_000);
        assertEquals(100_000 + 100_000_000, required.bytes());
        var peak = RestoreDiskSpace.rollback(java.util.List.of(required), false, true);
        RestoreDiskSpace.usableSpace = path -> 10_000_000;
        assertThrows(IOException.class, () -> RestoreDiskSpace.checkRollback(directory, peak),
                "Space that fits the old labels backup must not pass for a much larger live labels store");
    }

    @Test
    void emptyBackupsWithLabelsUseAPerLiveQuadAllowance() throws Exception {
        var backup = backupOf(20, 0, 1_000_000);
        long rdf = 10 * RestoreDiskSpace.FALLBACK_COMPRESSED_BYTES_PER_QUAD;
        long labels = 1_000_000 + 10 * RestoreDiskSpace.FALLBACK_LABEL_BYTES_PER_QUAD;
        assertEquals(rdf + labels, RestoreDiskSpace.rollbackShare(backup, 10).bytes());
        assertEquals(20 + 1_000_000, RestoreDiskSpace.rollbackShare(backup, 0).bytes());
        assertThrows(IOException.class, () -> RestoreDiskSpace.rollbackShare(backup, Long.MAX_VALUE));
    }

    @Test
    void rollbackLabelsScalingCannotOverflowIntoAnUnderestimate() {
        assertThrows(IOException.class, () -> RestoreDiskSpace.rollbackShare(
                backupOf(1, 1, Long.MAX_VALUE / 2), 3));
    }

    @Test
    void rollbackShareOfAnEmptyBackupFallsBackToBytesPerLiveQuad() throws Exception {
        var empty = backupOf(20, 0, 0);
        assertEquals(10 * RestoreDiskSpace.FALLBACK_COMPRESSED_BYTES_PER_QUAD,
                     RestoreDiskSpace.rollbackShare(empty, 10).bytes());
        assertEquals(20, RestoreDiskSpace.rollbackShare(empty, 0).bytes());
        assertThrows(IOException.class, () -> RestoreDiskSpace.rollbackShare(empty, Long.MAX_VALUE));
    }

    @Test
    void rollbackPeakCountsTheZipAndAnyEncryptedCopyBesideTheFiles() throws Exception {
        var shares = java.util.List.of(RestoreDiskSpace.rollbackShare(backupOf(600, 1, 0), 1),
                                       RestoreDiskSpace.rollbackShare(backupOf(400, 1, 0), 1));
        var deleting = RestoreDiskSpace.rollback(shares, true, true);
        assertEquals(1000, deleting.fileBytes());
        assertEquals(2, deleting.copies());
        assertEquals(2200, deleting.bytes());
        assertEquals(2, RestoreDiskSpace.rollback(shares, false, false).copies());
        assertEquals(2, RestoreDiskSpace.rollback(shares, false, true).copies());
        var keeping = RestoreDiskSpace.rollback(shares, true, false);
        assertEquals(3, keeping.copies());
        assertEquals(3300, keeping.bytes());
    }

    @Test
    void rollbackIsCheckedOnTheNearestExistingDirectoryOfTheBackupFileSystem() throws Exception {
        var rollback = RestoreDiskSpace.rollback(java.util.List.of(
                RestoreDiskSpace.rollbackShare(backupOf(1000, 1, 0), 1)), false, true);
        Path notYetCreated = directory.resolve("backups/7");
        RestoreDiskSpace.usableSpace = path -> {
            assertEquals(directory, path);
            return rollback.bytes();
        };
        assertDoesNotThrow(() -> RestoreDiskSpace.checkRollback(notYetCreated, rollback));
        RestoreDiskSpace.usableSpace = path -> rollback.bytes() - 1;
        var failure = assertThrows(IOException.class, () -> RestoreDiskSpace.checkRollback(notYetCreated, rollback));
        assertTrue(failure.getMessage().contains("rollback point backup: requires " + rollback.bytes()),
                   failure.getMessage());
    }

    @Test
    void rollbackOnTheSameFileSystemIsAddedToTheRestoreRequirement() throws Exception {
        var required = RestoreDiskSpace.estimate(1_000_000_000, 0, 0, 2);
        var rollback = RestoreDiskSpace.rollback(java.util.List.of(
                RestoreDiskSpace.rollbackShare(backupOf(1000, 1, 0), 1)), false, true);
        RestoreDiskSpace.usableSpace = path -> required.bytes();
        assertDoesNotThrow(() -> RestoreDiskSpace.check(dataset, "test", required));
        var failure = assertThrows(IOException.class,
                () -> RestoreDiskSpace.check(dataset, "test", required, rollback));
        assertTrue(failure.getMessage().contains("requires " + (required.bytes() + rollback.bytes())),
                   failure.getMessage());
        assertTrue(failure.getMessage().contains("rollback point backup on the same filesystem: " + rollback.bytes()),
                   failure.getMessage());
    }

    @Test
    void unknownFileSystemsAreAssumedSharedSoTheRollbackIsCounted() {
        RestoreDiskSpace.sameFileSystem = (first, second) -> { throw new IOException("no file store"); };
        assertTrue(RestoreDiskSpace.sharesFileSystem(dataset, directory.resolve("backups")));
        RestoreDiskSpace.sameFileSystem = (first, second) -> false;
        assertFalse(RestoreDiskSpace.sharesFileSystem(dataset, directory.resolve("backups")));
    }
}
