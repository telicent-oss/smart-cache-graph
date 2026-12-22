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

import io.telicent.core.RestoreMarker;
import io.telicent.backup.utils.BackupUtils;
import io.telicent.core.DatasetIngestPause;
import io.telicent.core.DatasetMaintenanceRegistry;
import io.telicent.core.FMod_FusekiKafkaSCG;
import io.telicent.smart.cache.configuration.Configurator;
import io.telicent.smart.cache.configuration.sources.PropertiesSource;
import io.telicent.core.RestoreMarkerStore;
import io.telicent.core.RestoreMarkerFaults;
import io.telicent.core.TDB2Restore;
import io.telicent.smart.cache.security.data.plugins.rdf.abac.RdfAbacPlugin;
import org.apache.jena.fuseki.kafka.FKRegistry;
import org.apache.jena.fuseki.kafka.FKS;
import org.apache.jena.fuseki.server.Endpoint;
import org.apache.jena.fuseki.server.DataAccessPoint;
import org.apache.jena.fuseki.server.DataAccessPointRegistry;
import org.apache.jena.fuseki.server.DataService;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.kafka.KConnectorDesc;
import org.apache.jena.kafka.common.FusekiOffsetStore;
import io.telicent.smart.cache.sources.kafka.RestoreKafkaSource;
import io.telicent.smart.cache.sources.kafka.policies.KafkaReadPolicy;
import io.telicent.smart.cache.projectors.driver.ProjectorDriver;
import io.telicent.smart.cache.payloads.RdfPayload;
import io.telicent.smart.cache.sources.Event;
import org.apache.kafka.common.utils.Bytes;
import org.apache.kafka.common.TopicPartition;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import io.telicent.smart.cache.sources.kafka.KafkaEventSource;
import org.apache.jena.system.Txn;
import org.apache.jena.tdb2.DatabaseMgr;
import org.apache.jena.tdb2.TDBException;
import org.apache.jena.tdb2.sys.StoreConnection;
import org.apache.jena.dboe.base.file.Location;
import org.apache.jena.tdb2.store.DatasetGraphSwitchable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;
import java.nio.file.Files;
import org.apache.jena.tdb2.store.DatasetGraphTDB;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.FileSystems;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.GZIPOutputStream;

import static io.telicent.backup.utils.JsonFileUtils.OBJECT_MAPPER;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.*;

class TestFreshGenerationRestore {
    private static final Properties CONFIG = new Properties();
    private final String originalBackupDir = BackupUtils.dirBackups;
    private final DatasetIngestPause originalIngestPause = DatasetBackupService.ingestPause;

    @BeforeAll
    static void configure() {
        Configurator.addSource(new PropertiesSource(CONFIG));
    }

    @TempDir Path directory;
    private DatasetGraphSwitchable dataset;
    private DatasetBackupService service;
    private DataAccessPointRegistry registry;
    private Path backup;

    @BeforeEach
    void setup() throws Exception {
        dataset = (DatasetGraphSwitchable) DatabaseMgr.connectDatasetGraph(directory.resolve("store").toString());
        Txn.executeWrite(dataset, () -> dataset.getDefaultGraph().add(NodeFactory.createURI("urn:old"),
                NodeFactory.createURI("urn:p"), NodeFactory.createURI("urn:o")));
        registry = mock(DataAccessPointRegistry.class);
        var dap = new DataAccessPoint("/test", DataService.newBuilder().dataset(dataset).build());
        when(registry.get("test")).thenReturn(dap);
        service = new DatasetBackupService(registry, new RdfAbacPlugin());
        backup = Files.createDirectories(directory.resolve("backup/1"));
        Files.createDirectories(backup.resolve("test/labels"));
        Files.createDirectories(backup.resolve("test/kafka"));
        Files.createDirectories(backup.resolve("test/tdb"));
        writeBackup("<urn:new> <urn:p> <urn:o> .\n");
    }

    private void writeBackup(String data) throws Exception {
        try (var stream = new GZIPOutputStream(Files.newOutputStream(backup.resolve("test/tdb/test_backup.nq.gz")))) {
            stream.write(data.getBytes(StandardCharsets.UTF_8));
        }
    }

    @AfterEach
    void cleanup() {
        CONFIG.clear();
        FMod_FusekiKafkaSCG.ACTIVE_DRIVER.set(FMod_FusekiKafkaSCG::hasActiveDriver);
        FMod_FusekiKafkaSCG.prepareOffsetReset = FMod_FusekiKafkaSCG.COMPLETION_AWARE_RESET;
        BackupUtils.dirBackups = originalBackupDir;
        DatasetBackupService.ingestPause = originalIngestPause;
        RestoreDiskSpace.usableSpace = RestoreDiskSpace.FILE_SYSTEM_SPACE;
        RestoreDiskSpace.sameFileSystem = RestoreDiskSpace.FILE_STORES;
        DatasetBackupService.deRegisterMethods("kafka");
        RestoreMarkerStore.complete(dataset, true, null);
        dataset.close();
    }

    private void assertLiveStoreUnchanged(Object old) throws Exception {
        assertSame(old, dataset.get());
        assertTrue(RestoreMarkerStore.marker(dataset).isEmpty());
        try (var files = Files.list(dataset.getContainerPath())) {
            assertFalse(files.anyMatch(path -> path.getFileName().toString().startsWith(TDB2Restore.TEMPORARY_PREFIX)));
        }
        Txn.executeRead(dataset, () ->
                assertTrue(dataset.getDefaultGraph().contains(NodeFactory.createURI("urn:old"), null, null)));
        var claim = DatasetMaintenanceRegistry.begin(dataset, "/test",
                DatasetMaintenanceRegistry.MaintenanceOperation.RESTORE).orElseThrow();
        DatasetMaintenanceRegistry.end(claim);
    }

    @Test
    void insufficientSpaceRejectsRestoreBeforePausingIngestOrCreatingAGeneration() throws Exception {
        var old = dataset.get();
        RestoreDiskSpace.usableSpace = path -> 0;
        DatasetBackupService.ingestPause = mock(DatasetIngestPause.class);
        var response = OBJECT_MAPPER.createObjectNode();
        assertFalse(service.restoreDataset(backup.toString(), "test", response));
        assertFalse(response.path("test").path("success").asBoolean(true));
        assertTrue(response.path("test").path("reason").asText().contains("Insufficient disk space"));
        verifyNoInteractions(DatasetBackupService.ingestPause);
        assertLiveStoreUnchanged(old);
    }

    @Test
    void inabilityToMeasureSpaceRejectsRestoreWithoutChangingLiveData() throws Exception {
        var old = dataset.get();
        RestoreDiskSpace.usableSpace = path -> { throw new IOException("disk unavailable"); };
        var response = OBJECT_MAPPER.createObjectNode();
        assertFalse(service.restoreDataset(backup.toString(), "test", response));
        assertTrue(response.path("test").path("reason").asText().contains("disk unavailable"));
        assertLiveStoreUnchanged(old);
    }

    @Test
    void insufficientSpaceBeforeRollbackTakesNoBackup() throws Exception {
        BackupUtils.dirBackups = backup.getParent().toString();
        service = spy(service);
        RestoreDiskSpace.usableSpace = path -> 0;
        var old = dataset.get();
        var response = OBJECT_MAPPER.createObjectNode();
        service.restoreDatasets("1", response);
        assertFalse(response.path("success").asBoolean(true));
        assertFalse(response.path("backup-success").asBoolean(true));
        assertFalse(response.has("rollback-point-backup-id"));
        assertTrue(response.path("reason").asText().contains("no rollback point was taken"));
        verify(service, never()).backupDatasets(any(), any());
        assertLiveStoreUnchanged(old);
    }

    @Test
    void spaceConsumedByRollbackPointIsDetectedBeforeLoading() throws Exception {
        BackupUtils.dirBackups = backup.getParent().toString();
        service = spy(service);
        AtomicInteger checks = new AtomicInteger();
        AtomicBoolean rollbackDone = new AtomicBoolean();
        RestoreDiskSpace.usableSpace = path -> {
            checks.incrementAndGet();
            return rollbackDone.get() ? 0 : Long.MAX_VALUE;
        };
        doAnswer(call -> {
            call.<com.fasterxml.jackson.databind.node.ObjectNode>getArgument(1).put("backup-id", "2");
            rollbackDone.set(true);
            return null;
        }).when(service).backupDatasets(any(), any());
        var old = dataset.get();
        var response = OBJECT_MAPPER.createObjectNode();
        service.restoreDatasets("1", response);
        assertFalse(response.path("success").asBoolean(true), response.toString());
        assertEquals("2", response.path("rollback-point-backup-id").asText());
        // Before the rollback point: its own filesystem, then the dataset's; after it: the dataset's again
        assertEquals(3, checks.get());
        assertLiveStoreUnchanged(old);
    }

    @Test
    void sufficientSpacePassesBothChecksAndCompletesRestore() throws Exception {
        BackupUtils.dirBackups = backup.getParent().toString();
        service = spy(service);
        AtomicInteger checks = new AtomicInteger();
        RestoreDiskSpace.usableSpace = path -> {
            checks.incrementAndGet();
            return Long.MAX_VALUE;
        };
        doAnswer(call -> {
            call.<com.fasterxml.jackson.databind.node.ObjectNode>getArgument(1).put("backup-id", "2");
            return null;
        }).when(service).backupDatasets(any(), any());
        var old = dataset.get();
        var response = OBJECT_MAPPER.createObjectNode();
        try (var diskSpace = mockStatic(RestoreDiskSpace.class, CALLS_REAL_METHODS)) {
            service.restoreDatasets("1", response);
            diskSpace.verify(() -> RestoreDiskSpace.estimate(eq(dataset), any(), any()), times(1));
        }
        assertTrue(response.path("success").asBoolean(false), response.toString());
        assertTrue(response.path("test").path("tdb").path("success").asBoolean(), response.toString());
        // Before the rollback point: its own filesystem, then the dataset's; after it: the dataset's again
        assertEquals(3, checks.get());
        assertNotSame(old, dataset.get());
        assertTrue(RestoreMarkerStore.marker(dataset).isEmpty());
    }

    /** What the restore itself needs on the dataset's filesystem, without any rollback point */
    private RestoreDiskSpace.Requirement restoreOnly() throws IOException {
        return RestoreDiskSpace.estimate(dataset, backup.resolve("test/tdb/test_backup.nq.gz"),
                                         backup.resolve("test/labels"));
    }

    @Test
    void rollbackPointOnTheDatasetsFileSystemIsCountedBeforeTakingIt() throws Exception {
        BackupUtils.dirBackups = backup.getParent().toString();
        long restoreOnly = restoreOnly().bytes();
        // Exactly enough for the restore, but not for the rollback point that would be written there first
        RestoreDiskSpace.usableSpace = path -> path.startsWith(dataset.getContainerPath()) ? restoreOnly
                                                                                           : Long.MAX_VALUE;
        RestoreDiskSpace.sameFileSystem = (first, second) -> true;
        service = spy(service);
        var old = dataset.get();
        var response = OBJECT_MAPPER.createObjectNode();
        service.restoreDatasets("1", response);
        assertFalse(response.path("success").asBoolean(true), response.toString());
        assertTrue(response.path("test").path("reason").asText().contains("rollback point backup on the same filesystem"),
                   response.toString());
        assertTrue(response.path("reason").asText().contains("no rollback point was taken"), response.toString());
        verify(service, never()).backupDatasets(any(), any());
        assertLiveStoreUnchanged(old);
    }

    @Test
    void rollbackPointThatDoesNotFitTheBackupFileSystemTakesNoBackup() throws Exception {
        BackupUtils.dirBackups = backup.getParent().toString();
        RestoreDiskSpace.usableSpace = path -> path.startsWith(dataset.getContainerPath()) ? Long.MAX_VALUE : 0;
        RestoreDiskSpace.sameFileSystem = (first, second) -> false;
        service = spy(service);
        var old = dataset.get();
        var response = OBJECT_MAPPER.createObjectNode();
        service.restoreDatasets("1", response);
        assertFalse(response.path("success").asBoolean(true), response.toString());
        assertTrue(response.path(DatasetBackupService.ROLLBACK_POINT).path("reason").asText()
                           .contains("rollback point backup"), response.toString());
        assertFalse(response.has("rollback-point-backup-id"), response.toString());
        verify(service, never()).backupDatasets(any(), any());
        assertLiveStoreUnchanged(old);
    }

    @Test
    void rollbackPointOnAnotherFileSystemIsNotChargedToTheDataset() throws Exception {
        BackupUtils.dirBackups = backup.getParent().toString();
        long restoreOnly = restoreOnly().bytes();
        RestoreDiskSpace.usableSpace = path -> path.startsWith(dataset.getContainerPath()) ? restoreOnly
                                                                                           : Long.MAX_VALUE;
        RestoreDiskSpace.sameFileSystem = (first, second) -> false;
        service = spy(service);
        doAnswer(call -> {
            call.<com.fasterxml.jackson.databind.node.ObjectNode>getArgument(1).put("backup-id", "2");
            return null;
        }).when(service).backupDatasets(any(), any());
        var old = dataset.get();
        var response = OBJECT_MAPPER.createObjectNode();
        service.restoreDatasets("1", response);
        assertTrue(response.path("success").asBoolean(false), response.toString());
        assertNotSame(old, dataset.get());
    }

    @Test
    void unreadableBackupEstimateFailsBeforeTakingRollbackPoint() throws Exception {
        BackupUtils.dirBackups = backup.getParent().toString();
        Files.writeString(backup.resolve("test/tdb/test_backup.nq.gz"), "invalid gzip");
        service = spy(service);
        var old = dataset.get();
        var response = OBJECT_MAPPER.createObjectNode();
        service.restoreDatasets("1", response);
        assertFalse(response.path("success").asBoolean(true));
        verify(service, never()).backupDatasets(any(), any());
        assertLiveStoreUnchanged(old);
    }

    @Test
    void explicitlyDisabledCheckDoesNotMeasureDiskOrEstimateSpace() {
        CONFIG.put(RestoreDiskSpace.RESTORE_DISK_SPACE_CHECK, "false");
        CONFIG.put(RestoreDiskSpace.RESTORE_DISK_SPACE_FACTOR, "invalid");
        RestoreDiskSpace.usableSpace = path -> { throw new AssertionError("Disk check was disabled"); };
        var old = dataset.get();
        var response = OBJECT_MAPPER.createObjectNode();
        assertTrue(service.restoreDataset(backup.toString(), "test", response));
        assertTrue(response.path("test").path("tdb").path("success").asBoolean(), response.toString());
        assertNotSame(old, dataset.get());
    }

    @Test
    void restoresOffsetsAndLabelsBeforeSwitchingData() {
        var old = dataset.get();
        AtomicBoolean offsets = new AtomicBoolean();
        DatasetBackupService.registerMethods("kafka", (dap, path, node) -> {}, (dap, path, node) -> {
            assertSame(old, dataset.get());
            offsets.set(true);
            node.put("success", true);
        });
        DatasetBackupService.registerMethods("labels", (dap, path, node) -> {}, (dap, path, node) -> {
            assertSame(old, dataset.get());
            assertTrue(Files.exists(RestoreMarkerStore.markerFile(dataset).toPath()));
            assertFalse(RestoreMarkerStore.marker(dataset).orElseThrow().completedModules().contains("tdb"));
            RestoreMarkerStore.moduleStarted(dataset, "labels");
            node.put("success", true);
        });
        var response = OBJECT_MAPPER.createObjectNode();
        assertTrue(service.restoreDataset(backup.toString(), "test", response));
        assertTrue(response.path("test").path("tdb").path("success").asBoolean(), response.toString());
        assertTrue(offsets.get());
        assertNotSame(old, dataset.get());
        assertTrue(RestoreMarkerStore.marker(dataset).isEmpty());
        Txn.executeRead(dataset, () -> {
            assertTrue(dataset.getDefaultGraph().contains(NodeFactory.createURI("urn:new"), null, null));
            assertFalse(dataset.getDefaultGraph().contains(NodeFactory.createURI("urn:old"), null, null));
        });
    }

    @Test
    void datasetWithoutLabelsStillPublishesRestoredData() {
        var old = dataset.get();
        var response = OBJECT_MAPPER.createObjectNode();
        service.restoreDataset(backup.toString(), "test", response);
        assertTrue(response.path("test").path("tdb").path("success").asBoolean(), response.toString());
        assertTrue(response.path("test").path("success").asBoolean(true), response.toString());
        assertNotSame(old, dataset.get());
        assertTrue(RestoreMarkerStore.marker(dataset).isEmpty());
    }

    @Test
    void restoreAppliesLabelsAfterEveryOtherModule() {
        DatasetBackupService.registerMethods("kafka", (dap, path, node) -> {}, (dap, path, node) -> {});
        DatasetBackupService.registerMethods("later", (dap, path, node) -> {}, (dap, path, node) -> {});
        try {
            List<String> order = DatasetBackupService.restoreOrder().stream().map(java.util.Map.Entry::getKey)
                                                     .toList();
            assertEquals("labels", order.get(order.size() - 1), order.toString());
            assertTrue(order.indexOf("tdb") < order.indexOf("kafka"), order.toString());
            assertTrue(order.indexOf("kafka") < order.indexOf("later"), order.toString());
        } finally {
            DatasetBackupService.deRegisterMethods("later");
        }
    }

    @Test
    void inMemoryTdb2DatasetKeepsTheTransactionalRestoreWithTheDiskCheckOn() throws Exception {
        // tdb2:location "--mem--": a TDB2 switchable with no container directory
        var memory = (DatasetGraphSwitchable) DatabaseMgr.createDatasetGraph();
        assertNull(memory.getContainerPath());
        Txn.executeWrite(memory, () -> memory.getDefaultGraph().add(NodeFactory.createURI("urn:old"),
                NodeFactory.createURI("urn:p"), NodeFactory.createURI("urn:o")));
        var memoryDap = new DataAccessPoint("/test", DataService.newBuilder().dataset(memory).build());
        when(registry.get("test")).thenReturn(memoryDap);
        when(registry.accessPoints()).thenReturn(List.of(memoryDap));
        BackupUtils.dirBackups = backup.getParent().toString();
        RestoreDiskSpace.usableSpace = path -> { throw new AssertionError("No disk to check for " + path); };
        service = spy(service);
        doAnswer(call -> {
            call.<com.fasterxml.jackson.databind.node.ObjectNode>getArgument(1).put("backup-id", "2");
            return null;
        }).when(service).backupDatasets(any(), any());
        var response = OBJECT_MAPPER.createObjectNode();
        service.restoreDatasets("1", response);
        assertTrue(response.path("success").asBoolean(false), response.toString());
        assertTrue(response.path("test").path("tdb").path("success").asBoolean(false), response.toString());
        Txn.executeRead(memory, () -> {
            assertTrue(memory.getDefaultGraph().contains(NodeFactory.createURI("urn:new"), null, null));
            assertFalse(memory.getDefaultGraph().contains(NodeFactory.createURI("urn:old"), null, null));
        });
    }

    @Test
    void transactionalRestoreStopsAndWithholdsWhenKafkaFailsAfterResettingSomeOffsets() {
        // In-memory TDB2 takes the transactional restore. Connector A's offsets are reset, then connector B's fail.
        var memory = (DatasetGraphSwitchable) DatabaseMgr.createDatasetGraph();
        var memoryDap = new DataAccessPoint("/test", DataService.newBuilder().dataset(memory).build());
        when(registry.get("test")).thenReturn(memoryDap);
        AtomicBoolean labelsTouched = new AtomicBoolean();
        DatasetBackupService.registerMethods("kafka", (dap, path, node) -> {}, (dap, path, node) -> {
            RestoreMarkerStore.moduleStarted(memory, "kafka");
            node.put("success", false);
            node.put("reason", "second connector's reset failed");
        });
        DatasetBackupService.registerMethods("labels", (dap, path, node) -> {}, (dap, path, node) -> {
            labelsTouched.set(true);
            node.put("success", true);
        });
        try {
            var response = OBJECT_MAPPER.createObjectNode();
            service.restoreDataset(backup.toString(), "test", response);
            assertFalse(response.path("test").path("success").asBoolean(true), response.toString());
            assertEquals("second connector's reset failed", response.path("test").path("reason").asText(),
                         response.toString());
            assertFalse(labelsTouched.get(), "Nothing more may be replaced after offsets were part reset");
            var withheld = RestoreMarkerStore.quarantine(memory).orElseThrow();
            assertEquals(RestoreMarker.State.INCOMPLETE, withheld.state());
            assertTrue(withheld.unfinishedModules().contains("kafka"), withheld.toString());
        } finally {
            RestoreMarkerStore.complete(memory, true, null);
        }
    }

    @Test
    void transactionalRestoreKeepsGoingAfterAFailureThatChangedNothing() {
        // Long-standing behaviour on this path: a module that failed without starting irreversible work (here, a
        // missing labels store) does not stop the restore
        var memory = (DatasetGraphSwitchable) DatabaseMgr.createDatasetGraph();
        var memoryDap = new DataAccessPoint("/test", DataService.newBuilder().dataset(memory).build());
        when(registry.get("test")).thenReturn(memoryDap);
        DatasetBackupService.registerMethods("kafka", (dap, path, node) -> {}, (dap, path, node) -> {
            node.put("success", false);
            node.put("reason", "validation failed before any reset");
        });
        try {
            var response = OBJECT_MAPPER.createObjectNode();
            service.restoreDataset(backup.toString(), "test", response);
            assertTrue(response.path("test").path("tdb").path("success").asBoolean(false), response.toString());
            assertTrue(response.path("test").has("labels"), "Later modules still run: " + response);
            assertTrue(RestoreMarkerStore.quarantine(memory).isEmpty());
        } finally {
            RestoreMarkerStore.complete(memory, true, null);
        }
    }

    @Test
    void oldGenerationThatCannotBeDeletedDoesNotFailOrWithholdARestore() throws Exception {
        assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));
        Path old = Path.of(((DatasetGraphTDB) dataset.get()).getLocation().getDirectoryPath());
        var writable = Files.getPosixFilePermissions(old);
        var readOnly = PosixFilePermissions.fromString("r-xr-xr-x");
        // Skip where permissions don't stop deletes (e.g. running as root)
        Path probe = Files.createDirectory(directory.resolve("probe"));
        Files.setPosixFilePermissions(probe, readOnly);
        boolean enforced;
        try {
            Files.createFile(probe.resolve("x"));
            enforced = false;
        } catch (IOException expected) {
            enforced = true;
        } finally {
            Files.setPosixFilePermissions(probe, writable);
        }
        assumeTrue(enforced, "File permissions are not enforced for this user");
        // Inside the switch window, just before publication: make the old generation's files undeletable
        DatasetBackupService.registerMethods("labels", (dap, path, node) -> {}, (dap, path, node) -> {
            try {
                Files.setPosixFilePermissions(old, readOnly);
            } catch (IOException ex) {
                throw new java.io.UncheckedIOException(ex);
            }
            node.put("success", true);
        });
        var before = dataset.get();
        try {
            var response = OBJECT_MAPPER.createObjectNode();
            assertTrue(service.restoreDataset(backup.toString(), "test", response));
            assertTrue(response.path("test").path("success").asBoolean(true), response.toString());
            assertTrue(response.path("test").path("tdb").path("success").asBoolean(false), response.toString());
            assertNotSame(before, dataset.get());
            assertTrue(RestoreMarkerStore.marker(dataset).isEmpty(), "A restore that succeeded is not withheld");
            assertTrue(Files.exists(old), "The old generation could not be deleted, so it is left in place");
            Txn.executeRead(dataset, () ->
                    assertTrue(dataset.getDefaultGraph().contains(NodeFactory.createURI("urn:new"), null, null)));
        } finally {
            Files.setPosixFilePermissions(old, writable);
        }
    }

    @Test
    void restoreKeepsTheDatasetsPrefixes() throws Exception {
        Txn.executeWrite(dataset, () -> dataset.prefixes().add("ex", "http://example.org/"));
        var before = dataset.get();

        var response = OBJECT_MAPPER.createObjectNode();
        assertTrue(service.restoreDataset(backup.toString(), "test", response));

        assertTrue(response.path("test").path("tdb").path("success").asBoolean(false), response.toString());
        assertNotSame(before, dataset.get(), "The restore must have switched to a new generation");
        assertEquals("http://example.org/", Txn.calculateRead(dataset, () -> dataset.prefixes().get("ex")));
    }

    @Test
    void markerThatCannotBeUpdatedIsReportedAndDoesNotAbortTheRequest() {
        DatasetBackupService.registerMethods("kafka", (dap, path, node) -> {}, (dap, path, node) -> {
            RestoreMarkerStore.moduleStarted(dataset, "kafka");
            RestoreMarkerFaults.failWrites("marker disk unavailable");
            node.put("success", false);
            node.put("reason", "second connector's reset failed");
        });
        var before = dataset.get();
        try {
            var response = OBJECT_MAPPER.createObjectNode();
            assertDoesNotThrow(() -> service.restoreDataset(backup.toString(), "test", response));

            var result = response.path("test");
            assertFalse(result.path("success").asBoolean(true), response.toString());
            String reason = result.path("reason").asText();
            assertTrue(reason.contains("second connector's reset failed"), reason);
            assertTrue(reason.contains("restore marker could not be updated"), reason);
            assertTrue(reason.contains("stays withheld"), reason);
            assertTrue(reason.contains("Cannot persist restore marker"), reason);
            assertSame(before, dataset.get());
            assertTrue(RestoreMarkerStore.quarantine(dataset).isPresent(), "Kept withheld in memory");
        } finally {
            RestoreMarkerFaults.reset();
        }
    }

    @Test
    void realKafkaModuleWithoutConnectorsAllowsPublication() {
        // The real module, not a stub: it must report its own success or the restore never publishes
        DatasetBackupService.registerMethods("kafka", (dap, path, node) -> {}, new FMod_FusekiKafkaSCG()::restoreKafka);
        var old = dataset.get();
        var response = OBJECT_MAPPER.createObjectNode();
        assertTrue(service.restoreDataset(backup.toString(), "test", response));
        assertTrue(response.path("test").path("kafka").path("success").asBoolean(false), response.toString());
        assertTrue(response.path("test").path("success").asBoolean(true), response.toString());
        assertNotSame(old, dataset.get());
        assertTrue(RestoreMarkerStore.marker(dataset).isEmpty());
        Txn.executeRead(dataset, () ->
                assertTrue(dataset.getDefaultGraph().contains(NodeFactory.createURI("urn:new"), null, null)));
    }

    @Test
    void realKafkaModuleWithoutARunningDriverKeepsOldData() throws Exception {
        // Valid saved offsets, but the connector is not running: Fuseki Kafka would silently reset nothing
        FusekiOffsetStore saved = FusekiOffsetStore.builder()
                                                   .stateFile(backup.resolve("test/kafka/test.json").toFile())
                                                   .datasetName("/test")
                                                   .consumerGroup("group")
                                                   .build();
        saved.saveOffset(KafkaEventSource.externalOffsetStoreKey("restore-test-topic", 0, "group"), 42);
        saved.close();
        KConnectorDesc connector = mock(KConnectorDesc.class);
        when(connector.getDatasetName()).thenReturn("/test");
        when(connector.getConsumerGroupId()).thenReturn("group");
        List<String> topics = List.of("restore-test-topic");
        FKRegistry.get().register(topics, connector);
        try {
            DatasetBackupService.registerMethods("kafka", (dap, path, node) -> {},
                                                 new FMod_FusekiKafkaSCG()::restoreKafka);
            var old = dataset.get();
            var response = OBJECT_MAPPER.createObjectNode();
            service.restoreDataset(backup.toString(), "test", response);
            assertFalse(response.path("test").path("kafka").path("success").asBoolean(true), response.toString());
            assertTrue(response.path("test").path("kafka").path("reason").asText().contains("no running driver"),
                       response.toString());
            assertFalse(response.path("test").path("success").asBoolean(true), response.toString());
            assertSame(old, dataset.get());
            assertTrue(RestoreMarkerStore.quarantine(dataset).isEmpty(), "Nothing was reset, so not withheld");
        } finally {
            FKRegistry.get().unregister(topics, connector);
        }
    }

    @Test
    void realKafkaModuleWithMissingOffsetsKeepsOldData() {
        KConnectorDesc connector = mock(KConnectorDesc.class);
        when(connector.getDatasetName()).thenReturn("/test");
        List<String> topics = List.of("restore-test-topic");
        FKRegistry.get().register(topics, connector);
        try {
            // Registered after "labels", as here, Kafka must still be restored first
            DatasetBackupService.registerMethods("labels", (dap, path, node) -> {},
                    (dap, path, node) -> fail("Must not restore labels after Kafka offsets failed"));
            DatasetBackupService.registerMethods("kafka", (dap, path, node) -> {},
                                                 new FMod_FusekiKafkaSCG()::restoreKafka);
            var old = dataset.get();
            var response = OBJECT_MAPPER.createObjectNode();
            service.restoreDataset(backup.toString(), "test", response);
            assertFalse(response.path("test").path("kafka").path("success").asBoolean(true), response.toString());
            assertFalse(response.path("test").path("success").asBoolean(true), response.toString());
            assertFalse(response.path("test").has("labels"), response.toString());
            assertSame(old, dataset.get());
            // Nothing irreversible happened, so the dataset is not withheld
            assertTrue(RestoreMarkerStore.quarantine(dataset).isEmpty());
            Txn.executeRead(dataset, () ->
                    assertTrue(dataset.getDefaultGraph().contains(NodeFactory.createURI("urn:old"), null, null)));
        } finally {
            FKRegistry.get().unregister(topics, connector);
        }
    }

    /** Uses the real source reset state machine and production completion adapter, with no Kafka network. */
    private final class AsyncKafka implements AutoCloseable {
        @SuppressWarnings("unchecked")
        final KafkaReadPolicy<Bytes, RdfPayload> policy = mock(KafkaReadPolicy.class);
        final RestoreKafkaSource source = new RestoreKafkaSource(java.util.Set.of("async-topic"), policy);
        final KConnectorDesc connector = mock(KConnectorDesc.class);
        final List<String> topics = List.of("async-topic");
        final Map<String, Object> drivers;
        final Object previous;

        @SuppressWarnings({"unchecked", "rawtypes"})
        AsyncKafka() throws Exception {
            this(true);
        }

        AsyncKafka(boolean initialized) throws Exception {
            if (initialized) {
                source.initialize();
            }
            var field = FKS.class.getDeclaredField("DRIVERS");
            field.setAccessible(true);
            drivers = (Map<String, Object>) field.get(null);
            ProjectorDriver<Bytes, RdfPayload, Event<Bytes, RdfPayload>> driver = mock(ProjectorDriver.class);
            when(driver.getSource()).thenReturn(source);
            previous = drivers.put("/test", List.of(driver));
            when(connector.getDatasetName()).thenReturn("/test");
            when(connector.getConsumerGroupId()).thenReturn("group");
            when(connector.getTopics()).thenReturn(topics);
            FKRegistry.get().register(topics, connector);
            Files.writeString(backup.resolve("test/kafka/test.json"),
                    "{\"dataset\":\"/test\",\"endpoint\":\"\",\"topic\":\"async-topic\",\"offset\":10}");
            DatasetBackupService.registerMethods("kafka", (dap, path, node) -> {},
                    new FMod_FusekiKafkaSCG()::restoreKafka);
        }

        @Override
        public void close() {
            FKRegistry.get().unregister(topics, connector);
            if (previous == null) {
                drivers.remove("/test");
            } else {
                drivers.put("/test", previous);
            }
            source.close();
        }
    }

    @Test
    void publicationWaitsForTheRealPollingThreadResetAcknowledgement() throws Exception {
        try (var kafka = new AsyncKafka(); var worker = Executors.newSingleThreadExecutor()) {
            var handle = stubIngestPause();
            var old = dataset.get();
            var result = OBJECT_MAPPER.createObjectNode();
            var restore = worker.submit(() -> service.restoreDataset(backup.toString(), "test", result));
            kafka.source.awaitRequest();
            assertFalse(restore.isDone(), "Queueing a reset is not acknowledgement");
            assertSame(old, dataset.get());
            assertFalse(RestoreMarkerStore.marker(dataset).orElseThrow().completedModules().contains("kafka"));
            verify(kafka.policy, never()).resetOffsets(anyMap());
            verify(handle, never()).close();
            kafka.source.pollReset();
            assertTrue(restore.get(10, TimeUnit.SECONDS));
            assertTrue(result.path("test").path("kafka").path("success").asBoolean(), result.toString());
            assertNotSame(old, dataset.get());
            assertTrue(RestoreMarkerStore.marker(dataset).isEmpty());
            verify(kafka.policy).resetOffsets(anyMap());
            verify(handle).close();
        }
    }

    @Test
    void latePollingThreadFailureKeepsTheOldGenerationQuarantinedAndPaused() throws Exception {
        try (var kafka = new AsyncKafka(); var worker = Executors.newSingleThreadExecutor()) {
            var handle = stubIngestPause();
            var old = dataset.get();
            doThrow(new IllegalStateException("late broker failure")).when(kafka.policy).resetOffsets(anyMap());
            var result = OBJECT_MAPPER.createObjectNode();
            var restore = worker.submit(() -> service.restoreDataset(backup.toString(), "test", result));
            kafka.source.awaitRequest();
            assertThrows(RuntimeException.class, kafka.source::pollReset);
            restore.get(10, TimeUnit.SECONDS);
            assertFalse(result.path("test").path("success").asBoolean(true), result.toString());
            assertSame(old, dataset.get());
            assertTrue(RestoreMarkerStore.quarantine(dataset).isPresent());
            assertTrue(RestoreMarkerStore.marker(dataset).orElseThrow().unfinishedModules().contains("kafka"));
            verify(handle, never()).close();
            RestoreMarkerStore.recover(dataset, "/test");
            assertTrue(RestoreMarkerStore.quarantine(dataset).isPresent());
        }
    }

    @Test
    void pollingThreadResetTimeoutCannotPublishOrResumeIngest() throws Exception {
        CONFIG.put("KAFKA_RESTORE_RESET_TIMEOUT", "PT0.05S");
        try (var kafka = new AsyncKafka()) {
            var handle = stubIngestPause();
            var old = dataset.get();
            var result = OBJECT_MAPPER.createObjectNode();
            service.restoreDataset(backup.toString(), "test", result);
            assertFalse(result.path("test").path("success").asBoolean(true), result.toString());
            assertTrue(result.path("test").path("reason").asText().contains("Timed out"), result.toString());
            assertSame(old, dataset.get());
            assertTrue(RestoreMarkerStore.quarantine(dataset).isPresent());
            verify(handle, never()).close();
        }
    }

    @Test
    void failedInitialMarkerWriteCannotRequestAnyKafkaReset() throws Exception {
        try (var kafka = new AsyncKafka()) {
            var old = dataset.get();
            Files.createDirectory(RestoreMarkerStore.markerFile(dataset).toPath());
            var result = OBJECT_MAPPER.createObjectNode();
            service.restoreDataset(backup.toString(), "test", result);
            assertFalse(result.path("test").path("success").asBoolean(true), result.toString());
            assertFalse(kafka.source.resetPending());
            verify(kafka.policy, never()).resetOffsets(anyMap());
            assertSame(old, dataset.get());
            RestoreMarkerStore.recover(dataset, "/test");
            assertTrue(RestoreMarkerStore.quarantine(dataset).isPresent(), "An unreadable marker cannot release quarantine");
        }
    }

    private final class KafkaPair implements AutoCloseable {
        private final KConnectorDesc first = mock(KConnectorDesc.class);
        private final KConnectorDesc second = mock(KConnectorDesc.class);
        private final List<String> firstTopics = List.of("restore-pair-first");
        private final List<String> secondTopics = List.of("restore-pair-second");

        private KafkaPair() throws Exception {
            when(first.getDatasetName()).thenReturn("/test");
            when(first.getConsumerGroupId()).thenReturn("group");
            when(second.getDatasetName()).thenReturn("/test/upload");
            when(second.getConsumerGroupId()).thenReturn("group");
            var dataService = mock(DataService.class);
            when(dataService.getDataset()).thenReturn(dataset);
            var upload = mock(Endpoint.class);
            when(upload.getName()).thenReturn("upload");
            when(dataService.getEndpoints()).thenReturn(List.of(upload));
            var dap = mock(DataAccessPoint.class);
            when(dap.getName()).thenReturn("/test");
            when(dap.getDataService()).thenReturn(dataService);
            when(registry.get("test")).thenReturn(dap);
            String offsets = "{\"dataset\":\"/test\",\"endpoint\":\"\",\"topic\":\"test-topic\",\"offset\":10}";
            Files.writeString(backup.resolve("test/kafka/test.json"), offsets);
            Files.writeString(backup.resolve("test/kafka/test_upload.json"), offsets);
            DatasetBackupService.registerMethods("kafka", (dap2, path, node) -> {},
                                                 new FMod_FusekiKafkaSCG()::restoreKafka);
            FKRegistry.get().register(firstTopics, first);
            FKRegistry.get().register(secondTopics, second);
            // Neither connector is started, so Fuseki Kafka has no drivers for them; the tests stub FKS as if it did
            FMod_FusekiKafkaSCG.ACTIVE_DRIVER.set(name -> true);
            FMod_FusekiKafkaSCG.prepareOffsetReset = (connector, savedOffsets) -> timeout ->
                    FKS.restoreOffsetForDataset(connector.getDatasetName(), savedOffsets);
        }

        @Override
        public void close() {
            FMod_FusekiKafkaSCG.ACTIVE_DRIVER.set(FMod_FusekiKafkaSCG::hasActiveDriver);
            FMod_FusekiKafkaSCG.prepareOffsetReset = FMod_FusekiKafkaSCG.COMPLETION_AWARE_RESET;
            FKRegistry.get().unregister(firstTopics, first);
            FKRegistry.get().unregister(secondTopics, second);
        }
    }

    private DatasetIngestPause.Handle stubIngestPause() {
        var handle = mock(DatasetIngestPause.Handle.class);
        when(handle.isIngestStopped()).thenReturn(true);
        DatasetBackupService.ingestPause = mock(DatasetIngestPause.class);
        when(DatasetBackupService.ingestPause.pause(anyString(), any())).thenReturn(handle);
        when(DatasetBackupService.ingestPause.pauseKeepingStopped(anyString(), any())).thenReturn(handle);
        return handle;
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void allKafkaStateFilesAreValidatedBeforeAnyOffsetsChange(boolean malformed) throws Exception {
        try (var pair = new KafkaPair(); var kafka = mockStatic(FKS.class)) {
            Path secondFile = backup.resolve("test/kafka/test_upload.json");
            if (malformed) {
                Files.writeString(secondFile, "not JSON");
            } else {
                Files.delete(secondFile);
            }
            var handle = stubIngestPause();
            var old = dataset.get();
            var result = OBJECT_MAPPER.createObjectNode();
            service.restoreDataset(backup.toString(), "test", result);
            assertFalse(result.path("test").path("success").asBoolean(true), result.toString());
            kafka.verify(() -> FKS.restoreOffsetForDataset(anyString(), any()), never());
            assertSame(old, dataset.get());
            assertTrue(RestoreMarkerStore.quarantine(dataset).isEmpty());
            verify(handle).close();
        }
    }

    @Test
    void partialKafkaResetRetainsPauseThroughPublicRetryPreflightAndSuccessfulRestore() throws Exception {
        try (var pair = new KafkaPair(); var kafka = mockStatic(FKS.class)) {
            var handle = stubIngestPause();
            var old = dataset.get();
            kafka.when(() -> FKS.restoreOffsetForDataset(eq("/test"), any())).thenAnswer(call -> {
                assertTrue(RestoreMarkerStore.marker(dataset).orElseThrow().startedModules().contains("kafka"));
                assertTrue(Files.readString(RestoreMarkerStore.markerFile(dataset).toPath()).contains("kafka"),
                           "The marker must be durable before the first reset");
                return null;
            });
            kafka.when(() -> FKS.restoreOffsetForDataset(eq("/test/upload"), any()))
                 .thenThrow(new IllegalStateException("second reset failed"));
            var result = OBJECT_MAPPER.createObjectNode();
            service.restoreDataset(backup.toString(), "test", result);
            kafka.verify(() -> FKS.restoreOffsetForDataset(eq("/test"), any()), times(1));
            kafka.verify(() -> FKS.restoreOffsetForDataset(eq("/test/upload"), any()), times(1));
            assertFalse(result.path("test").path("success").asBoolean(true), result.toString());
            assertSame(old, dataset.get());
            assertEquals(RestoreMarker.State.INCOMPLETE, RestoreMarkerStore.quarantine(dataset).orElseThrow().state());
            assertTrue(RestoreMarkerStore.marker(dataset).orElseThrow().unfinishedModules().contains("kafka"));
            verify(handle, never()).close();
            RestoreMarkerStore.recover(dataset, "/test");
            assertTrue(RestoreMarkerStore.quarantine(dataset).isPresent(), "Quarantine must survive restart");

            // Exercise the public entry point: its pause probe must not resume quarantined ingest, even when
            // a subsequent disk check rejects the retry before a rollback point or restore can begin.
            BackupUtils.dirBackups = backup.getParent().toString();
            RestoreDiskSpace.usableSpace = path -> 0;
            var refused = OBJECT_MAPPER.createObjectNode();
            service.restoreDatasets("1", refused);
            assertFalse(refused.path("success").asBoolean(true), refused.toString());
            assertTrue(RestoreMarkerStore.quarantine(dataset).isPresent());
            verify(handle, never()).close();

            RestoreDiskSpace.usableSpace = path -> Long.MAX_VALUE;
            service = spy(service);
            doAnswer(call -> {
                call.<com.fasterxml.jackson.databind.node.ObjectNode>getArgument(1).put("backup-id", "2");
                return null;
            }).when(service).backupDatasets(any(), any());
            kafka.when(() -> FKS.restoreOffsetForDataset(eq("/test/upload"), any())).thenAnswer(call -> null);
            var retry = OBJECT_MAPPER.createObjectNode();
            service.restoreDatasets("1", retry);
            assertTrue(retry.path("test").path("success").asBoolean(true), retry.toString());
            assertNotSame(old, dataset.get());
            assertTrue(RestoreMarkerStore.quarantine(dataset).isEmpty());
            verify(handle).close();
        }
    }

    @Test
    void existingLabelsStoreWithoutRestoreSupportPreventsPublication() {
        var plugin = mock(io.telicent.smart.cache.security.data.plugins.DataSecurityPlugin.class);
        when(plugin.prepareLabelToNode()).thenReturn(new RdfAbacPlugin().prepareLabelToNode());
        io.telicent.core.LabelsMaintenanceTestSupport.withLabelsStore(plugin, null,
                mock(io.telicent.smart.cache.storage.labels.LabelsStore.class));
        service = new DatasetBackupService(registry, plugin);
        var old = dataset.get();
        var response = OBJECT_MAPPER.createObjectNode();
        service.restoreDataset(backup.toString(), "test", response);
        assertFalse(response.path("test").path("success").asBoolean(true), response.toString());
        assertSame(old, dataset.get());
        assertTrue(RestoreMarkerStore.quarantine(dataset).isEmpty());
    }

    @Test
    void corruptBackupNeverTouchesLabelsOrQuarantinesLiveData() throws Exception {
        writeBackup("this is not N-Quads");
        DatasetBackupService.registerMethods("labels", (dap, path, node) -> {},
                (dap, path, node) -> fail("Must not restore labels after a failed load"));
        var old = dataset.get();
        var response = OBJECT_MAPPER.createObjectNode();
        service.restoreDataset(backup.toString(), "test", response);
        assertFalse(response.path("test").path("success").asBoolean(true));
        assertSame(old, dataset.get());
        assertTrue(RestoreMarkerStore.quarantine(dataset).isEmpty());
        assertFalse(Files.exists(RestoreMarkerStore.markerFile(dataset).toPath()));
    }

    @Test
    void labelFailureKeepsOldDataAndQuarantinesTheDataset() {
        var old = dataset.get();
        DatasetBackupService.registerMethods("labels", (dap, path, node) -> {}, (dap, path, node) -> {
            RestoreMarkerStore.moduleStarted(dataset, "labels");
            throw new IllegalStateException("labels failed");
        });
        var response = OBJECT_MAPPER.createObjectNode();
        service.restoreDataset(backup.toString(), "test", response);
        assertFalse(response.path("test").path("success").asBoolean(true));
        assertSame(old, dataset.get());
        assertEquals(RestoreMarker.State.INCOMPLETE, RestoreMarkerStore.quarantine(dataset).orElseThrow().state());
        assertFalse(RestoreMarkerStore.marker(dataset).orElseThrow().completedModules().contains("tdb"));
    }

    @Test
    void publicRetryAfterRenamedGenerationFailsToOpenClearsQuarantineAndResumesIngest() throws Exception {
        var handle = stubIngestPause();
        var old = dataset.get();
        Path failedGeneration = dataset.getContainerPath().resolve("Data-0002");
        try (var connections = mockStatic(StoreConnection.class, CALLS_REAL_METHODS)) {
            connections.when(() -> StoreConnection.connectCreate(any(Location.class))).thenAnswer(call -> {
                Location location = call.getArgument(0);
                if (failedGeneration.equals(Path.of(location.getDirectoryPath()))) {
                    throw new TDBException("transient reopen failure");
                }
                return call.callRealMethod();
            });
            var failure = OBJECT_MAPPER.createObjectNode();
            service.restoreDataset(backup.toString(), "test", failure);
            assertFalse(failure.path("test").path("success").asBoolean(true), failure.toString());
            assertTrue(failure.path("test").path("reason").asText().contains("transient reopen failure"),
                       failure.toString());
        }
        assertSame(old, dataset.get());
        assertTrue(Files.isDirectory(failedGeneration));
        assertTrue(RestoreMarkerStore.quarantine(dataset).isPresent());
        assertTrue(RestoreMarkerStore.marker(dataset).orElseThrow().unfinishedModules().contains("tdb"));
        verify(handle, never()).close();

        // Retry without restarting or removing the failed generation. Only the rollback-point backup is stubbed.
        BackupUtils.dirBackups = backup.getParent().toString();
        RestoreDiskSpace.usableSpace = path -> Long.MAX_VALUE;
        service = spy(service);
        doAnswer(call -> {
            call.<com.fasterxml.jackson.databind.node.ObjectNode>getArgument(1).put("backup-id", "2");
            return null;
        }).when(service).backupDatasets(any(), any());
        var retry = OBJECT_MAPPER.createObjectNode();
        service.restoreDatasets("1", retry);
        assertTrue(retry.path("success").asBoolean(false), retry.toString());
        assertTrue(retry.path("test").path("success").asBoolean(true), retry.toString());
        assertNotSame(old, dataset.get());
        assertEquals(dataset.getContainerPath().resolve("Data-0003"),
                     Path.of(((DatasetGraphTDB) dataset.get()).getLocation().getDirectoryPath()));
        assertTrue(Files.isDirectory(failedGeneration), "The failed publication must not be overwritten or deleted");
        assertTrue(RestoreMarkerStore.marker(dataset).isEmpty());
        verify(handle).close();
        Txn.executeRead(dataset, () -> {
            assertTrue(dataset.getDefaultGraph().contains(NodeFactory.createURI("urn:new"), null, null));
            assertFalse(dataset.getDefaultGraph().contains(NodeFactory.createURI("urn:old"), null, null));
        });
    }

    @Test
    void sourcePausedBeforeFirstPollDoesNotQuarantineAndPublicRetryUsesRealPolling() throws Exception {
        try (var kafka = new AsyncKafka(false); var poller = Executors.newSingleThreadExecutor();
             var restorer = Executors.newSingleThreadExecutor()) {
            var handle = stubIngestPause();
            doAnswer(call -> { kafka.source.pause(); return handle; }).when(DatasetBackupService.ingestPause)
                    .pause(anyString(), any());
            doAnswer(call -> { kafka.source.resume(); return null; }).when(handle).close();
            var old = dataset.get();
            kafka.source.pause();
            assertNull(poller.submit(() -> kafka.source.poll(Duration.ofMillis(1)))
                             .get(5, TimeUnit.SECONDS));
            CONFIG.put("KAFKA_RESTORE_RESET_TIMEOUT", "PT0.1S");
            var failure = OBJECT_MAPPER.createObjectNode();
            service.restoreDataset(backup.toString(), "test", failure);
            assertFalse(failure.path("test").path("success").asBoolean(true), failure.toString());
            assertTrue(failure.path("test").path("reason").asText().contains("not initialized"), failure.toString());
            assertSame(old, dataset.get());
            assertTrue(RestoreMarkerStore.quarantine(dataset).isEmpty());
            assertFalse(RestoreMarkerStore.marker(dataset).orElseThrow().startedModules().contains("kafka"));
            assertFalse(kafka.source.resetPending());
            verify(kafka.policy, never()).resetOffsets(anyMap());
            verify(handle).close();
            assertFalse(kafka.source.isPaused(), "A harmless startup refusal must release ingest to initialize");

            assertNull(poller.submit(() -> kafka.source.poll(Duration.ZERO)).get(5, TimeUnit.SECONDS));
            CONFIG.put("KAFKA_RESTORE_RESET_TIMEOUT", "PT5S");
            BackupUtils.dirBackups = backup.getParent().toString();
            RestoreDiskSpace.usableSpace = path -> Long.MAX_VALUE;
            service = spy(service);
            doAnswer(call -> {
                call.<com.fasterxml.jackson.databind.node.ObjectNode>getArgument(1).put("backup-id", "2");
                return null;
            }).when(service).backupDatasets(any(), any());
            AtomicReference<Map<TopicPartition, Long>> applied = new AtomicReference<>();
            doAnswer(call -> {
                assertTrue(kafka.source.isPaused());
                applied.set(Map.copyOf(call.getArgument(0)));
                return null;
            }).when(kafka.policy).resetOffsets(anyMap());
            var retry = OBJECT_MAPPER.createObjectNode();
            var completion = restorer.submit(() -> {
                service.restoreDatasets("1", retry);
                return null;
            });
            kafka.source.awaitRequest();
            assertNull(poller.submit(() -> kafka.source.poll(Duration.ofMillis(1)))
                             .get(5, TimeUnit.SECONDS));
            completion.get(10, TimeUnit.SECONDS);
            assertTrue(retry.path("test").path("success").asBoolean(true), retry.toString());
            assertEquals(Map.of(new TopicPartition("async-topic", 0), 11L), applied.get());
            assertNotSame(old, dataset.get());
            assertTrue(RestoreMarkerStore.marker(dataset).isEmpty());
            assertFalse(kafka.source.isPaused());
        }
    }
}
