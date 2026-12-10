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

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.telicent.backup.utils.BackupUtils;
import io.telicent.backup.utils.CompressionUtils;
import io.telicent.backup.utils.EncryptionUtils;
import io.telicent.core.DatasetMaintenanceRegistry;
import io.telicent.core.FMod_RequestIDFilter;
import io.telicent.core.RestoreMarkerStore;
import io.telicent.jena.abac.ABAC;
import io.telicent.jena.abac.SysABAC;
import io.telicent.jena.abac.core.DatasetGraphABAC;
import io.telicent.jena.abac.labels.LabelsStoreMem;
import io.telicent.smart.cache.payloads.RdfPayload;
import io.telicent.smart.cache.projectors.Projector;
import io.telicent.smart.cache.projectors.driver.ProjectorDriver;
import io.telicent.smart.cache.projectors.sinks.NullSink;
import io.telicent.smart.cache.sources.Event;
import io.telicent.smart.cache.sources.EventSource;
import org.apache.jena.fuseki.kafka.FKRegistry;
import org.apache.jena.fuseki.kafka.FKS;
import org.apache.jena.fuseki.server.DataAccessPoint;
import org.apache.jena.fuseki.server.DataAccessPointRegistry;
import org.apache.jena.fuseki.server.DataService;
import org.apache.jena.kafka.KConnectorDesc;
import org.apache.jena.kafka.common.FusekiProjector;
import org.apache.jena.sparql.core.DatasetGraphFactory;
import org.apache.jena.tdb2.store.DatasetGraphSwitchable;
import org.apache.kafka.common.utils.Bytes;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.slf4j.MDC;

import io.telicent.backup.utils.RSAKeyPairGenerator;
import io.telicent.model.KeyPair;
import io.telicent.smart.cache.security.data.plugins.DataSecurityPlugin;
import org.apache.jena.sparql.core.DatasetGraph;
import org.bouncycastle.jce.provider.BouncyCastleProvider;

import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.Security;
import java.util.Collections;
import java.util.Comparator;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

import static io.telicent.backup.utils.JsonFileUtils.OBJECT_MAPPER;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class TestRestoreWithKafkaPause {

    private static final String DATASET_NAME = "restore-test-ds";
    private static final String DAP_NAME = "/" + DATASET_NAME;
    private static final String SUCCESS = "success";
    private static final String REASON = "reason";
    private static final String BACKUP_SUCCESS = "backup-success";
    private static final String ROLLBACK_POINT_BACKUP_ID = "rollback-point-backup-id";
    private static final String GOT = "Got: ";
    private static final String BACKUP_FILE_SUFFIX = "_backup.nq.gz";
    private static final String OTHER_NAME = "other-ds";
    private static final String THIRD_NAME = "third-ds";
    private static final String PAUSE = "pause";
    private static final String RESUME = "resume";
    private static final String RESTORE_SHOULD_SUCCEED = "Restore should succeed: ";
    private static final String MISSING_DATASET = "missing";
    private static final String UNKNOWN_DATASET = "unknown-ds";
    private static final String UNKNOWN_DATASET_DOES_NOT_EXIST = UNKNOWN_DATASET + " does not exist";
    private static final String PRIVATE_KEY = "private.asc";
    private static final String PUBLIC_KEY = "public.asc";
    private static final String PASSKEY = "dummy";

    private DataAccessPointRegistry mockRegistry;
    private DatasetGraphABAC dsg;
    private DatasetBackupService_Test cut;
    private ObjectNode resultNode;
    private Path baseDir;

    @BeforeEach
    public void setup() throws Exception {
        DatasetBackupService_Test.clear();
        fksDrivers().clear();

        mockRegistry = mock(DataAccessPointRegistry.class);

        dsg = ABAC.authzDataset(DatasetGraphFactory.createTxnMem(),
                                 null,
                                 LabelsStoreMem.create(),
                                 SysABAC.allowLabel,
                                 null);
        DataAccessPoint dap = new DataAccessPoint(DAP_NAME,
                                                  DataService.newBuilder().dataset(dsg).build());
        when(mockRegistry.get(DAP_NAME)).thenReturn(dap);
        // listDatasets() / accessPoints() not exercised here but harmless to wire up
        when(mockRegistry.accessPoints()).thenReturn(List.of(dap));

        cut = new DatasetBackupService_Test(mockRegistry);
        resultNode = OBJECT_MAPPER.createObjectNode();

        baseDir = Files.createTempDirectory("scg-restore-pause-test");
        BackupUtils.dirBackups = baseDir.toString();
        Path datasetDir = baseDir.resolve("1").resolve(DATASET_NAME);
        Path tdbDir = datasetDir.resolve("tdb");
        Path labelsDir = datasetDir.resolve("labels");
        Files.createDirectories(tdbDir);
        Files.createDirectories(labelsDir);
        Files.createFile(tdbDir.resolve(DATASET_NAME + BACKUP_FILE_SUFFIX));
    }

    @AfterEach
    public void cleanup() throws Exception {
        fksDrivers().clear();
        if (baseDir != null && Files.exists(baseDir)) {
            Files.walk(baseDir)
                 .sorted((a, b) -> b.compareTo(a))
                 .map(Path::toFile)
                 .forEach(java.io.File::delete);
        }
    }

    // -----------------------------------------------------------------------------------
    // Happy path
    // -----------------------------------------------------------------------------------

    @Test
    public void givenRegisteredProjectorAtPausePoint_whenRestoreDataset_thenPauseRestoreResumeOrder()
            throws Exception {
        // Given
        FusekiProjector projector = mock(FusekiProjector.class);
        when(projector.isAtPausePoint()).thenReturn(true);
        registerDrivers(DAP_NAME, mockDriverFor(projector));

        // When
        boolean ok = cut.restoreDataset(baseDir.resolve("1").toString(), DATASET_NAME, resultNode);

        // Then
        assertTrue(ok, "restore should succeed");
        InOrder order = inOrder(projector);
        order.verify(projector).requestPause();
        order.verify(projector, times(1)).requestResume();
        assertTrue(DatasetBackupService_Test.getCallCount(DatasetBackupService_Test.RESTORE_TDB) >= 1,
                   "restoreTDB should have been invoked");
    }

    // -----------------------------------------------------------------------------------
    // Timeout path
    // -----------------------------------------------------------------------------------

    @Test
    public void givenProjectorNeverPauses_whenRestoreDataset_thenAbortedAndProjectorResumed()
            throws Exception {
        // Given
        FusekiProjector projector = mock(FusekiProjector.class);
        when(projector.isAtPausePoint()).thenReturn(false);
        registerDrivers(DAP_NAME, mockDriverFor(projector));

        Duration originalTimeout = setPauseTimeoutForTest(Duration.ofMillis(200));
        try {
            // When
            boolean ok = cut.restoreDataset(baseDir.resolve("1").toString(), DATASET_NAME, resultNode);

            // Then
            assertFalse(ok, "restore should refuse when projector won't pause");
            assertFalse(DatasetBackupService_Test.getCallCount(DatasetBackupService_Test.RESTORE_TDB) > 0,
                        "restoreTDB must not run if the projector did not pause");
            verify(projector, times(1)).requestPause();
            verify(projector, times(1)).requestResume();
            assertTrue(resultNode.get(DATASET_NAME).get(REASON).asText().toLowerCase().contains(PAUSE),
                       "Aborted-restore reason should mention the pause timeout, got: "
                               + resultNode.get(DATASET_NAME).get(REASON));
        } finally {
            setPauseTimeoutForTest(originalTimeout);
        }
    }

    // -----------------------------------------------------------------------------------
    // Exception path
    // -----------------------------------------------------------------------------------

    @Test
    public void givenRestoreThrows_whenRestoreDataset_thenProjectorStillResumed() {
        // Given
        FusekiProjector projector = mock(FusekiProjector.class);
        when(projector.isAtPausePoint()).thenReturn(true);
        registerDrivers(DAP_NAME, mockDriverFor(projector));

        DatasetBackupService_Test.setupExceptionForMethod(DatasetBackupService_Test.RESTORE_TDB,
                                                         "simulated restore failure");

        // When
        cut.restoreDataset(baseDir.resolve("1").toString(), DATASET_NAME, resultNode);

        // Then
        verify(projector, times(1)).requestPause();
        verify(projector, times(1)).requestResume();
    }

    // -----------------------------------------------------------------------------------
    // No-projector path (dataset has no Kafka connector)
    // -----------------------------------------------------------------------------------

    @Test
    public void givenNoProjectorRegistered_whenRestoreDataset_thenSucceedsWithoutPauseCalls() {
        // Given
        // When
        boolean ok = cut.restoreDataset(baseDir.resolve("1").toString(), DATASET_NAME, resultNode);

        // Then
        assertTrue(ok, "restore should succeed when there is no projector to pause");
        assertTrue(DatasetBackupService_Test.getCallCount(DatasetBackupService_Test.RESTORE_TDB) >= 1,
                   "restoreTDB should have been invoked");
    }

    // -----------------------------------------------------------------------------------
    // Real projector + real driver, i.e. the quiet dataset case seen in system-release where a
    // restore aborted with "Timed out ... waiting for Kafka projectors ... to reach a safe pause
    // point".  Every other test here stubs isAtPausePoint(), so only this one exercises the
    // handshake the deployed code actually performs.
    // -----------------------------------------------------------------------------------

    @Test
    public void givenQuietTopicWithRealProjector_whenRestoreDataset_thenPauseHandshakeSucceeds()
            throws Exception {
        // Given -- a real projector driven by a real driver over a caught up topic.  The driver
        // only notifies the projector of the FIRST of a run of consecutive stalls, so we wait until
        // we are several stalls deep before restoring: at that point the pause request can only be
        // observed via the driver's idle() callback.
        QuietEventSource source = new QuietEventSource();
        FusekiProjector projector = FusekiProjector.builder()
                                                  .connector(mockConnector())
                                                  .source(source)
                                                  .dataset(dsg)
                                                  .batchSize(100)
                                                  .maxTransactionDuration(Duration.ofSeconds(30))
                                                  .build();
        ProjectorDriver<Bytes, RdfPayload, Event<Bytes, RdfPayload>> driver =
                ProjectorDriver.<Bytes, RdfPayload, Event<Bytes, RdfPayload>>create()
                               .source(source)
                               .projector(projector)
                               .destination(NullSink.of())
                               .unlimited()
                               .pollTimeout(Duration.ofMillis(200))
                               .build();
        registerDrivers(DAP_NAME, driver);

        CompletableFuture<Void> driverRun = CompletableFuture.runAsync(driver);
        // Fail fast rather than sitting out the production 30s timeout if the handshake regresses
        Duration originalTimeout = setPauseTimeoutForTest(Duration.ofSeconds(5));
        try {
            waitFor(() -> driver.getConsecutiveStalls() >= 3, Duration.ofSeconds(10),
                    "Driver did not stall repeatedly on the quiet source");

            // When
            boolean ok = cut.restoreDataset(baseDir.resolve("1").toString(), DATASET_NAME, resultNode);

            // Then
            assertTrue(ok, "Restore should succeed once the projector reaches its pause point, reason: "
                    + resultNode.path(DATASET_NAME).path(REASON).asText("<none>"));
            assertTrue(DatasetBackupService_Test.getCallCount(DatasetBackupService_Test.RESTORE_TDB) >= 1,
                       "restoreTDB should have been invoked");
            // Resume is asynchronous: FKS.resumeProjectors() only clears the pause flag and notifies,
            // the projector thread clears atPausePoint itself once it wakes.  Poll rather than
            // assert instantaneously, otherwise this races the projector thread on a loaded runner.
            waitFor(() -> !projector.isAtPausePoint(), Duration.ofSeconds(10),
                    "Projector was not resumed after the restore");
        } finally {
            setPauseTimeoutForTest(originalTimeout);
            driver.cancel();
            driverRun.get(10, TimeUnit.SECONDS);
        }
    }

    // -----------------------------------------------------------------------------------
    // Pre-restore checks: a restore that cannot start must fail BEFORE the rollback point
    // backup is taken, and ingest must not be held paused while it is.
    // -----------------------------------------------------------------------------------

    @Test
    public void givenProjectorNeverPauses_whenRestoreDatasets_thenFailsWithoutRollbackPoint() throws Exception {
        // Given
        FusekiProjector projector = mock(FusekiProjector.class);
        when(projector.isAtPausePoint()).thenReturn(false);
        registerDrivers(DAP_NAME, mockDriverFor(projector));
        List<String> before = backupDirEntries();

        Duration originalTimeout = setPauseTimeoutForTest(Duration.ofMillis(200));
        try {
            // When
            cut.restoreDatasets("1", resultNode);

            // Then
            assertFalse(resultNode.path(SUCCESS).asBoolean(true));
            assertFalse(resultNode.path(BACKUP_SUCCESS).asBoolean(true));
            assertTrue(resultNode.path(REASON).asText().contains("no rollback point was taken"),
                       "Reason should say no rollback point was taken, got: " + resultNode.path(REASON));
            assertTrue(resultNode.path(DATASET_NAME).path(REASON).asText().startsWith("Pre-restore check: "),
                       "Per-dataset reason should come from the pre-restore check, got: "
                       + resultNode.path(DATASET_NAME));
            assertFalse(resultNode.has(ROLLBACK_POINT_BACKUP_ID));
            assertEquals(0, DatasetBackupService_Test.getCallCount(DatasetBackupService_Test.BACKUP_TDB),
                         "No rollback point backup may be taken");
            assertEquals(before, backupDirEntries(), "No rollback point backup may be written");
            assertEquals(0, DatasetBackupService_Test.getCallCount(DatasetBackupService_Test.RESTORE_TDB));
            // The probe paused once, and released that pause again
            verify(projector, times(1)).requestPause();
            verify(projector, times(1)).requestResume();
        } finally {
            setPauseTimeoutForTest(originalTimeout);
        }
    }

    @Test
    public void givenProjectorPauses_whenRestoreDatasets_thenIngestRunsDuringRollbackPoint() throws Exception {
        // Given
        List<String> events = Collections.synchronizedList(new ArrayList<>());
        FusekiProjector projector = mock(FusekiProjector.class);
        when(projector.isAtPausePoint()).thenReturn(true);
        doAnswer(invocation -> events.add(PAUSE)).when(projector).requestPause();
        doAnswer(invocation -> events.add(RESUME)).when(projector).requestResume();
        registerDrivers(DAP_NAME, mockDriverFor(projector));
        DatasetBackupService_Test recording = new DatasetBackupService_Test(mockRegistry) {
            @Override
            void executeBackupTDB(DatasetGraph dsg, String backupFile, ObjectNode node) {
                events.add("rollback-backup");
                super.executeBackupTDB(dsg, backupFile, node);
            }

            @Override
            void executeRestoreTDB(DatasetGraph dsg, String tdbRestoreFile) {
                events.add("restore");
                super.executeRestoreTDB(dsg, tdbRestoreFile);
            }
        };

        // When
        recording.restoreDatasets("1", resultNode);

        // Then
        assertTrue(resultNode.path(SUCCESS).asBoolean(false), RESTORE_SHOULD_SUCCEED + resultNode);
        assertTrue(resultNode.has(ROLLBACK_POINT_BACKUP_ID));
        assertEquals(List.of(PAUSE, RESUME, "rollback-backup", PAUSE, "restore", RESUME), events,
                     "Probe pause must be released before the rollback point, and ingest paused again to restore");
    }

    @Test
    public void givenSecondDatasetCannotPause_whenRestoreDatasets_thenFirstIsRolledBackAndRestored()
            throws Exception {
        // Given -- two datasets; the one the restore reaches second cannot pause
        addSecondDataset(OTHER_NAME);
        List<String> order = restoreOrder();
        String first = order.get(0);
        String second = order.get(1);
        FusekiProjector ready = projectorAtPausePoint(true);
        registerDrivers("/" + first, mockDriverFor(ready));
        FusekiProjector stuck = projectorAtPausePoint(false);
        registerDrivers("/" + second, mockDriverFor(stuck));

        Duration originalTimeout = setPauseTimeoutForTest(Duration.ofMillis(200));
        try {
            // When
            cut.restoreDatasets("1", resultNode);

            // Then
            assertFalse(resultNode.path(SUCCESS).asBoolean(true), "One dataset failed, so the restore did");
            assertTrue(resultNode.has(ROLLBACK_POINT_BACKUP_ID), "A dataset was ready, so roll back point");
            // The rollback point covers only the dataset actually restored
            assertEquals(1, DatasetBackupService_Test.getCallCount(DatasetBackupService_Test.BACKUP_TDB));
            assertTrue(resultNode.path(BACKUP_SUCCESS).has(first), GOT + resultNode);
            assertFalse(resultNode.path(BACKUP_SUCCESS).has(second), GOT + resultNode);
            // ...which is restored, while the other is reported as failed by the pre-restore check
            assertEquals(1, DatasetBackupService_Test.getCallCount(DatasetBackupService_Test.RESTORE_TDB));
            assertTrue(resultNode.path(first).path("tdb").path(SUCCESS).asBoolean(false), GOT + resultNode);
            assertFalse(resultNode.path(second).path(SUCCESS).asBoolean(true));
            assertTrue(resultNode.path(second).path(REASON).asText().startsWith("Pre-restore check: "));
            verify(stuck, times(1)).requestPause();
            verify(stuck, times(1)).requestResume();
        } finally {
            setPauseTimeoutForTest(originalTimeout);
        }
    }

    @Test
    public void givenFirstDatasetCannotPause_whenRestoreDatasets_thenRestSkippedWithoutRollbackPoint()
            throws Exception {
        // Given -- two datasets; the one the restore reaches first cannot pause
        addSecondDataset(OTHER_NAME);
        List<String> order = restoreOrder();
        String first = order.get(0);
        String second = order.get(1);
        registerDrivers("/" + first, mockDriverFor(projectorAtPausePoint(false)));
        registerDrivers("/" + second, mockDriverFor(projectorAtPausePoint(true)));

        Duration originalTimeout = setPauseTimeoutForTest(Duration.ofMillis(200));
        try {
            // When
            cut.restoreDatasets("1", resultNode);

            // Then -- as when a dataset cannot start its restore, the datasets after it are skipped
            assertFalse(resultNode.path(SUCCESS).asBoolean(true), GOT + resultNode);
            assertFalse(resultNode.has(ROLLBACK_POINT_BACKUP_ID), "Nothing to restore, so no roll back point");
            assertEquals(0, DatasetBackupService_Test.getCallCount(DatasetBackupService_Test.BACKUP_TDB));
            assertEquals(0, DatasetBackupService_Test.getCallCount(DatasetBackupService_Test.RESTORE_TDB));
            assertTrue(resultNode.path(first).path(REASON).asText().startsWith("Pre-restore check: "),
                       GOT + resultNode);
            assertFalse(resultNode.has(second), "A skipped dataset is not reported, got: " + resultNode);
            String reason = resultNode.path(REASON).asText();
            assertTrue(reason.contains("no rollback point was taken") && reason.contains(first), GOT + reason);
            assertFalse(reason.contains(second), GOT + reason);
        } finally {
            setPauseTimeoutForTest(originalTimeout);
        }
    }

    @Test
    public void givenFirstDatasetCannotStartItsRestore_whenRestoreDatasets_thenRestSkipped() throws Exception {
        // Given -- both pass the pre-restore check, but the first then cannot pause for the restore proper
        addSecondDataset(OTHER_NAME);
        List<String> order = restoreOrder();
        String first = order.get(0);
        String second = order.get(1);
        FusekiProjector pausesOnlyOnce = mock(FusekiProjector.class);
        when(pausesOnlyOnce.isAtPausePoint()).thenReturn(true, false);
        registerDrivers("/" + first, mockDriverFor(pausesOnlyOnce));
        registerDrivers("/" + second, mockDriverFor(projectorAtPausePoint(true)));

        Duration originalTimeout = setPauseTimeoutForTest(Duration.ofMillis(200));
        try {
            // When
            cut.restoreDatasets("1", resultNode);

            // Then
            assertFalse(resultNode.path(SUCCESS).asBoolean(true), GOT + resultNode);
            assertTrue(resultNode.has(ROLLBACK_POINT_BACKUP_ID), "Both were ready, so roll back point");
            assertEquals(2, DatasetBackupService_Test.getCallCount(DatasetBackupService_Test.BACKUP_TDB));
            assertEquals(0, DatasetBackupService_Test.getCallCount(DatasetBackupService_Test.RESTORE_TDB),
                         "The dataset after the one that could not start must be skipped, got: " + resultNode);
            assertFalse(resultNode.path(first).path(SUCCESS).asBoolean(true), GOT + resultNode);
            assertFalse(resultNode.path(first).path(REASON).asText().startsWith("Pre-restore check: "),
                        GOT + resultNode);
            assertFalse(resultNode.has(second), "A skipped dataset is not reported, got: " + resultNode);
        } finally {
            setPauseTimeoutForTest(originalTimeout);
        }
    }

    @Test
    public void givenMiddleOfThreeDatasetsCannotPause_whenRestoreDatasets_thenFirstRestoredAndLastSkipped()
            throws Exception {
        // Given -- three datasets; the one the restore reaches second cannot pause
        addDatasets(OTHER_NAME, THIRD_NAME);
        List<String> order = restoreOrder();
        String first = order.get(0);
        String middle = order.get(1);
        String last = order.get(2);
        registerDrivers("/" + first, mockDriverFor(projectorAtPausePoint(true)));
        registerDrivers("/" + middle, mockDriverFor(projectorAtPausePoint(false)));
        registerDrivers("/" + last, mockDriverFor(projectorAtPausePoint(true)));

        Duration originalTimeout = setPauseTimeoutForTest(Duration.ofMillis(200));
        try {
            // When
            cut.restoreDatasets("1", resultNode);

            // Then -- the rollback point covers only the dataset before the failure, which is restored
            assertFalse(resultNode.path(SUCCESS).asBoolean(true), GOT + resultNode);
            assertTrue(resultNode.has(ROLLBACK_POINT_BACKUP_ID), GOT + resultNode);
            assertEquals(1, DatasetBackupService_Test.getCallCount(DatasetBackupService_Test.BACKUP_TDB));
            assertTrue(resultNode.path(BACKUP_SUCCESS).has(first), GOT + resultNode);
            assertFalse(resultNode.path(BACKUP_SUCCESS).has(middle), GOT + resultNode);
            assertFalse(resultNode.path(BACKUP_SUCCESS).has(last), GOT + resultNode);
            assertEquals(1, DatasetBackupService_Test.getCallCount(DatasetBackupService_Test.RESTORE_TDB));
            assertTrue(resultNode.path(first).path("tdb").path(SUCCESS).asBoolean(false), GOT + resultNode);
            // ...the failing one is reported, and the one after it is skipped
            assertTrue(resultNode.path(middle).path(REASON).asText().startsWith("Pre-restore check: "),
                       GOT + resultNode);
            assertFalse(resultNode.has(last), "A skipped dataset is not reported, got: " + resultNode);
        } finally {
            setPauseTimeoutForTest(originalTimeout);
        }
    }

    @Test
    public void givenDatasetSkippedAfterFailedCheck_whenRestoreDatasets_thenItsCheckPauseWasReleased()
            throws Exception {
        // Given -- every dataset is checked, so one that is then skipped has still had its ingest paused
        addSecondDataset(OTHER_NAME);
        List<String> order = restoreOrder();
        registerDrivers("/" + order.get(0), mockDriverFor(projectorAtPausePoint(false)));
        FusekiProjector skipped = projectorAtPausePoint(true);
        registerDrivers("/" + order.get(1), mockDriverFor(skipped));

        Duration originalTimeout = setPauseTimeoutForTest(Duration.ofMillis(200));
        try {
            // When
            cut.restoreDatasets("1", resultNode);

            // Then -- its ingest was resumed after the check, since no restore will resume it
            assertFalse(resultNode.has(order.get(1)), GOT + resultNode);
            verify(skipped, times(1)).requestPause();
            verify(skipped, times(1)).requestResume();
        } finally {
            setPauseTimeoutForTest(originalTimeout);
        }
    }

    @Test
    public void givenMiddleOfThreeDatasetsCannotStartItsRestore_whenRestoreDatasets_thenFirstRestoredAndLastSkipped()
            throws Exception {
        // Given -- all three pass their checks, but the second then cannot pause for the restore proper
        addDatasets(OTHER_NAME, THIRD_NAME);
        List<String> order = restoreOrder();
        String first = order.get(0);
        String middle = order.get(1);
        String last = order.get(2);
        FusekiProjector pausesOnlyOnce = mock(FusekiProjector.class);
        when(pausesOnlyOnce.isAtPausePoint()).thenReturn(true, false);
        FusekiProjector lastProjector = projectorAtPausePoint(true);
        registerDrivers("/" + first, mockDriverFor(projectorAtPausePoint(true)));
        registerDrivers("/" + middle, mockDriverFor(pausesOnlyOnce));
        registerDrivers("/" + last, mockDriverFor(lastProjector));

        Duration originalTimeout = setPauseTimeoutForTest(Duration.ofMillis(200));
        try {
            // When
            cut.restoreDatasets("1", resultNode);

            // Then
            assertFalse(resultNode.path(SUCCESS).asBoolean(true), GOT + resultNode);
            assertEquals(3, DatasetBackupService_Test.getCallCount(DatasetBackupService_Test.BACKUP_TDB),
                         "All three were ready, so all are in the rollback point");
            assertEquals(1, DatasetBackupService_Test.getCallCount(DatasetBackupService_Test.RESTORE_TDB));
            assertTrue(resultNode.path(first).path("tdb").path(SUCCESS).asBoolean(false), GOT + resultNode);
            assertFalse(resultNode.path(middle).path(SUCCESS).asBoolean(true), GOT + resultNode);
            assertFalse(resultNode.has(last), "A skipped dataset is not reported, got: " + resultNode);
            // the last one was only paused for its check
            verify(lastProjector, times(1)).requestPause();
            verify(lastProjector, times(1)).requestResume();
        } finally {
            setPauseTimeoutForTest(originalTimeout);
        }
    }

    @Test
    public void givenFirstDatasetsRequestsDoNotDrain_whenRestoreDatasets_thenRestSkipped() throws Exception {
        // Given -- two managed datasets; a request on the first in restore order never finishes. Draining requests
        // is not part of the pre-restore check, so this only shows when the restore proper starts.
        Map<String, DatasetGraphSwitchable> datasets = managedDatasets(OTHER_NAME);
        List<String> order = restoreOrder();
        String first = order.get(0);
        String second = order.get(1);
        DatasetMaintenanceRegistry.RequestAdmission request =
                DatasetMaintenanceRegistry.admitRequest(datasets.get(first), true);
        assertTrue(request.allowed());
        Duration originalDrainTimeout = DatasetBackupService.REQUEST_DRAIN_TIMEOUT;
        DatasetBackupService.REQUEST_DRAIN_TIMEOUT = Duration.ofMillis(200);
        try {
            // When
            cut.restoreDatasets("1", resultNode);

            // Then
            assertFalse(resultNode.path(SUCCESS).asBoolean(true), GOT + resultNode);
            assertTrue(resultNode.has(ROLLBACK_POINT_BACKUP_ID), "Both passed their checks, got: " + resultNode);
            assertEquals(0, DatasetBackupService_Test.getCallCount(DatasetBackupService_Test.RESTORE_TDB));
            assertTrue(resultNode.path(first).path(REASON).asText().contains("in-flight requests"),
                       GOT + resultNode);
            assertFalse(resultNode.has(second), "A skipped dataset is not reported, got: " + resultNode);
        } finally {
            DatasetBackupService.REQUEST_DRAIN_TIMEOUT = originalDrainTimeout;
            request.close();
        }
    }

    @Test
    public void givenBackupIdOutsideTheBackupsDirectory_whenRestoreDatasets_thenRefusedBeforeTouchingAnything() {
        // Given -- ids (and a dataset part) that would reach outside the backups directory, or aren't a backup id
        for (String restoreId : List.of("../etc", "..", "1/../../etc", "a\\b", "1 2", "1/..")) {
            ObjectNode result = OBJECT_MAPPER.createObjectNode();
            DatasetBackupService_Test.clear();

            // When
            assertDoesNotThrow(() -> cut.restoreDatasets(restoreId, result));

            // Then
            assertTrue(result.path(REASON).asText().startsWith("Invalid backup id"), restoreId + GOT + result);
            assertFalse(result.path(SUCCESS).asBoolean(true), restoreId + GOT + result);
            assertFalse(result.has("restorePath"), restoreId + GOT + result);
            assertFalse(result.has(ROLLBACK_POINT_BACKUP_ID), restoreId + GOT + result);
            assertEquals(0, DatasetBackupService_Test.getCallCount(DatasetBackupService_Test.BACKUP_TDB), restoreId);
            assertEquals(0, DatasetBackupService_Test.getCallCount(DatasetBackupService_Test.RESTORE_TDB), restoreId);
        }
    }

    /**
     * Adds datasets, each with a backup, alongside the default one
     *
     * @param names Dataset names, as the backup names them
     */
    private void addDatasets(String... names) throws Exception {
        List<DataAccessPoint> daps = new ArrayList<>();
        daps.add(mockRegistry.get(DAP_NAME));
        for (String name : names) {
            Path tdb = baseDir.resolve("1").resolve(name).resolve("tdb");
            Files.createDirectories(tdb);
            Files.createFile(tdb.resolve(name + BACKUP_FILE_SUFFIX));
            daps.add(new DataAccessPoint("/" + name,
                                         DataService.newBuilder().dataset(DatasetGraphFactory.createTxnMem()).build()));
        }
        when(mockRegistry.accessPoints()).thenReturn(daps);
    }

    /**
     * Replaces the default dataset with datasets the maintenance registry manages: the default one and the given ones,
     * each with a backup
     *
     * @param names Dataset names to add, as the backup names them
     * @return Each dataset, by name
     */
    private Map<String, DatasetGraphSwitchable> managedDatasets(String... names) throws Exception {
        List<String> all = new ArrayList<>(List.of(DATASET_NAME));
        all.addAll(List.of(names));
        Map<String, DatasetGraphSwitchable> datasets = new java.util.HashMap<>();
        List<DataAccessPoint> daps = new ArrayList<>();
        for (String name : all) {
            Path tdb = baseDir.resolve("1").resolve(name).resolve("tdb");
            if (!Files.exists(tdb.resolve(name + BACKUP_FILE_SUFFIX))) {
                Files.createDirectories(tdb);
                Files.createFile(tdb.resolve(name + BACKUP_FILE_SUFFIX));
            }
            Path container = Files.createDirectories(baseDir.resolve("dsg-" + name));
            Files.createDirectories(container.resolve("Data-0001"));
            DatasetGraphSwitchable switchable =
                    new DatasetGraphSwitchable(container, null, DatasetGraphFactory.createTxnMem());
            DataAccessPoint dap = new DataAccessPoint("/" + name, DataService.newBuilder().dataset(switchable).build());
            when(mockRegistry.get("/" + name)).thenReturn(dap);
            daps.add(dap);
            datasets.put(name, switchable);
        }
        when(mockRegistry.accessPoints()).thenReturn(daps);
        return datasets;
    }

    /**
     * The order the restore goes through the datasets in the backup being restored, i.e. its directory order
     */
    private List<String> restoreOrder() {
        return BackupUtils.getSubdirectoryNames(baseDir.resolve("1").toString());
    }

    private static FusekiProjector projectorAtPausePoint(boolean atPausePoint) {
        FusekiProjector projector = mock(FusekiProjector.class);
        when(projector.isAtPausePoint()).thenReturn(atPausePoint);
        return projector;
    }

    @Test
    public void givenNoProjectorRegistered_whenRestoreDatasets_thenRollsBackAndRestores() throws Exception {
        // When
        cut.restoreDatasets("1", resultNode);

        // Then
        assertTrue(resultNode.path(SUCCESS).asBoolean(false), RESTORE_SHOULD_SUCCEED + resultNode);
        assertTrue(resultNode.has(ROLLBACK_POINT_BACKUP_ID));
        assertEquals(1, DatasetBackupService_Test.getCallCount(DatasetBackupService_Test.BACKUP_TDB));
        assertEquals(1, DatasetBackupService_Test.getCallCount(DatasetBackupService_Test.RESTORE_TDB));
    }

    @Test
    public void givenMissingBackup_whenRestoreDatasets_thenFailsWithoutRollbackPoint() throws Exception {
        // Given
        List<String> before = backupDirEntries();

        // When
        cut.restoreDatasets("42", resultNode);

        // Then
        assertFalse(resultNode.path(SUCCESS).asBoolean(true));
        assertFalse(resultNode.path(BACKUP_SUCCESS).asBoolean(true));
        assertTrue(resultNode.path(REASON).asText().contains("no rollback point was taken"));
        assertEquals(0, DatasetBackupService_Test.getCallCount(DatasetBackupService_Test.BACKUP_TDB));
        assertEquals(before, backupDirEntries());
    }

    @Test
    public void givenUndecryptableBackup_whenRestoreDatasets_thenFailsWithoutRollbackPoint() throws Exception {
        // Given
        // encryption enabled, and a backup that is not valid PGP
        Path keys = generateKeys();
        DatasetBackupService encrypted = encryptedService(keys);
        Files.write(baseDir.resolve("2.zip.enc"), "definitely not PGP".getBytes(StandardCharsets.UTF_8));
        List<String> before = backupDirEntries();

        try {
            // When / Then
            assertThrows(Exception.class, () -> encrypted.restoreDatasets("2", resultNode));
            assertFalse(resultNode.has(ROLLBACK_POINT_BACKUP_ID));
            assertEquals(before, backupDirEntries(),
                         "No rollback point may be written, nor a (partial) decrypted zip left behind");
        } finally {
            deleteRecursively(keys);
        }
    }

    @Test
    public void givenEncryptedBackup_whenRestoreDatasets_thenDecryptedBeforeTheChecks() throws Exception {
        // Given
        // an encrypted backup of a dataset this server doesn't have, so its check fails
        Path keys = generateKeys();
        DatasetBackupService encrypted = encryptedService(keys);
        Path staging = Files.createDirectories(baseDir.resolve("staging").resolve(UNKNOWN_DATASET).resolve("tdb"));
        Files.createFile(staging.resolve(UNKNOWN_DATASET + BACKUP_FILE_SUFFIX));
        Path zip = baseDir.resolve("3.zip");
        CompressionUtils.zipDirectory(baseDir.resolve("staging"), zip, true);
        try (InputStream privateKey = Files.newInputStream(keys.resolve(PRIVATE_KEY))) {
            new EncryptionUtils(privateKey, PASSKEY).encryptFile(zip, baseDir.resolve("3.zip.enc"),
                                                                 keys.resolve(PUBLIC_KEY).toUri().toURL());
        }
        Files.delete(zip);
        List<String> before = backupDirEntries();

        try {
            // When
            encrypted.restoreDatasets("3", resultNode);

            // Then
            // the dataset inside the archive was found, so it was decrypted and unzipped; its check then failed, so
            // no rollback point was taken, and no decrypted zip is left behind
            assertTrue(resultNode.path(REASON).asText().contains(UNKNOWN_DATASET_DOES_NOT_EXIST),
                       GOT + resultNode);
            assertFalse(resultNode.has(ROLLBACK_POINT_BACKUP_ID));
            assertFalse(Files.exists(zip), "The decrypted zip must not be left behind");
            assertEquals(before, backupDirEntries().stream().filter(name -> !name.equals("3")).toList());
        } finally {
            deleteRecursively(keys);
        }
    }

    @Test
    public void givenPauseThrows_whenRestoreDatasets_thenCheckFailsWithoutRollbackPoint() throws Exception {
        // Given
        FusekiProjector projector = mock(FusekiProjector.class);
        doThrow(new IllegalStateException("pause broke")).when(projector).requestPause();
        registerDrivers(DAP_NAME, mockDriverFor(projector));

        // When
        cut.restoreDatasets("1", resultNode);

        // Then
        assertEquals("Pre-restore check: Failed to pause Kafka ingest: pause broke",
                     resultNode.path(DATASET_NAME).path(REASON).asText());
        assertFalse(resultNode.has(ROLLBACK_POINT_BACKUP_ID));
        assertEquals(0, DatasetBackupService_Test.getCallCount(DatasetBackupService_Test.RESTORE_TDB));
    }

    @Test
    public void givenCheckFailsUnexpectedly_whenRestoreDatasets_thenCheckFailsWithoutRollbackPoint() throws Exception {
        // Given
        // an Error, which the check itself doesn't catch, so it surfaces from the check's thread
        FusekiProjector projector = mock(FusekiProjector.class);
        doThrow(new Error("pause exploded")).when(projector).requestPause();
        registerDrivers(DAP_NAME, mockDriverFor(projector));

        // When
        cut.restoreDatasets("1", resultNode);

        // Then
        assertEquals("Pre-restore check: Failed unexpectedly: pause exploded",
                     resultNode.path(DATASET_NAME).path(REASON).asText());
        assertFalse(resultNode.has(ROLLBACK_POINT_BACKUP_ID));
        assertEquals(0, DatasetBackupService_Test.getCallCount(DatasetBackupService_Test.RESTORE_TDB));
    }

    @Test
    public void givenInterrupted_whenRestoreDatasets_thenEveryCheckFailsWithoutRollbackPoint() throws Exception {
        // Given
        Thread.currentThread().interrupt();
        boolean stillInterrupted;
        try {
            // When
            cut.restoreDatasets("1", resultNode);
        } finally {
            stillInterrupted = Thread.interrupted();
        }

        // Then
        assertTrue(stillInterrupted, "The interrupt must be preserved");
        assertEquals("Pre-restore check: Interrupted while running the pre-restore check",
                     resultNode.path(DATASET_NAME).path(REASON).asText());
        assertFalse(resultNode.has(ROLLBACK_POINT_BACKUP_ID));
        assertEquals(0, DatasetBackupService_Test.getCallCount(DatasetBackupService_Test.RESTORE_TDB));
    }

    @Test
    public void givenUnknownDataset_whenRestoreDataset_thenFails() {
        // When
        boolean restored = cut.restoreDataset(baseDir.resolve("1").toString(), UNKNOWN_DATASET, resultNode);

        // Then
        assertFalse(restored);
        assertEquals(UNKNOWN_DATASET_DOES_NOT_EXIST, resultNode.path(UNKNOWN_DATASET).path(REASON).asText());
    }

    @Test
    public void givenMaintenanceInProgress_whenRestoreDataset_thenFails() throws Exception {
        // Given
        // a managed dataset that another maintenance operation holds
        DatasetGraphSwitchable switchable = managedDataset();
        DatasetMaintenanceRegistry.MaintenanceHandle compaction =
                DatasetMaintenanceRegistry.begin(switchable, DAP_NAME,
                                                 DatasetMaintenanceRegistry.MaintenanceOperation.COMPACTION)
                                          .orElseThrow();
        try {
            // When
            boolean restored = cut.restoreDataset(baseDir.resolve("1").toString(), DATASET_NAME, resultNode);

            // Then
            assertFalse(restored);
            assertEquals("Another maintenance operation is already in progress.",
                         resultNode.path(DATASET_NAME).path(REASON).asText());
            assertEquals(0, DatasetBackupService_Test.getCallCount(DatasetBackupService_Test.RESTORE_TDB));
        } finally {
            DatasetMaintenanceRegistry.end(compaction);
        }
    }

    @Test
    public void givenDatasetWithoutDataService_whenBackupDataset_thenReportedAsNotExisting() {
        // Given
        DataAccessPoint ghost = mock(DataAccessPoint.class);
        when(ghost.getName()).thenReturn("/" + UNKNOWN_DATASET);
        when(mockRegistry.accessPoints()).thenReturn(List.of(ghost));

        // When
        cut.backupDataset(UNKNOWN_DATASET, resultNode);

        // Then
        assertEquals(UNKNOWN_DATASET_DOES_NOT_EXIST,
                     resultNode.path("datasets").path(0).path(REASON).asText(), GOT + resultNode);
    }

    @Test
    public void givenResumeFailsAfterProbe_whenRestoreDatasets_thenReportedAsResumeFailureWithoutRollbackPoint()
            throws Exception {
        // Given
        // the projector pauses fine, but resuming it again throws
        FusekiProjector projector = mock(FusekiProjector.class);
        when(projector.isAtPausePoint()).thenReturn(true);
        doThrow(new IllegalStateException("resume broke")).when(projector).requestResume();
        registerDrivers(DAP_NAME, mockDriverFor(projector));
        List<String> before = backupDirEntries();

        // When
        cut.restoreDatasets("1", resultNode);

        // Then
        assertFalse(resultNode.path(SUCCESS).asBoolean(true));
        String reason = resultNode.path(DATASET_NAME).path(REASON).asText();
        assertTrue(reason.startsWith("Pre-restore check: Failed to resume Kafka ingest"),
                   "A resume failure must not be reported as a pause failure, got: " + reason);
        assertTrue(reason.contains("resume broke"), "Reason should carry the cause, got: " + reason);
        assertFalse(resultNode.has(ROLLBACK_POINT_BACKUP_ID));
        assertEquals(0, DatasetBackupService_Test.getCallCount(DatasetBackupService_Test.BACKUP_TDB));
        assertEquals(before, backupDirEntries());
        assertEquals(0, DatasetBackupService_Test.getCallCount(DatasetBackupService_Test.RESTORE_TDB));
    }

    @Test
    public void givenManagedDataset_whenProbing_thenDatasetClaimedWithoutBlockingRequests() throws Exception {
        // Given
        // a dataset the maintenance registry manages
        DatasetGraphSwitchable switchable = managedDataset();

        // ... and a projector that, on the probe's pause, records what the maintenance registry allows
        List<String> observed = Collections.synchronizedList(new ArrayList<>());
        FusekiProjector projector = mock(FusekiProjector.class);
        when(projector.isAtPausePoint()).thenReturn(true);
        doAnswer(invocation -> {
            if (observed.isEmpty()) {
                Optional<DatasetMaintenanceRegistry.MaintenanceHandle> other =
                        DatasetMaintenanceRegistry.begin(switchable, DAP_NAME,
                                                         DatasetMaintenanceRegistry.MaintenanceOperation.COMPACTION);
                other.ifPresent(DatasetMaintenanceRegistry::end);
                observed.add("other maintenance can start: " + other.isPresent());
                try (DatasetMaintenanceRegistry.RequestAdmission write =
                             DatasetMaintenanceRegistry.admitRequest(switchable, false)) {
                    observed.add("write admitted: " + write.allowed());
                }
            }
            return null;
        }).when(projector).requestPause();
        registerDrivers(DAP_NAME, mockDriverFor(projector));

        try {
            // When
            cut.restoreDatasets("1", resultNode);

            // Then
            assertEquals(List.of("other maintenance can start: false", "write admitted: true"), observed,
                         "The probe must claim the dataset against other maintenance, without rejecting requests");
            assertFalse(DatasetMaintenanceRegistry.isMaintenanceInProgress(switchable),
                        "Every maintenance claim must be released afterwards");
        } finally {
            RestoreMarkerStore.complete(switchable, true, null);
        }
    }

    // -----------------------------------------------------------------------------------
    // Probing datasets in parallel, except where their projectors overlap
    // -----------------------------------------------------------------------------------

    @Test
    public void givenDisjointConnectors_whenGrouping_thenSingleRound() {
        Map<String, Set<String>> connectors = Map.of("a", Set.of("/a"), "b", Set.of("/b"), "c", Set.of("/c"));

        assertEquals(List.of(List.of("a", "b", "c")),
                     DatasetBackupService.groupByDisjointConnectors(List.of("a", "b", "c"), connectors::get));
    }

    @Test
    public void givenOverlappingConnectors_whenGrouping_thenOverlappingDatasetsInDifferentRounds() {
        // a and b share /a/sub; c overlaps nothing so joins the first round; d only overlaps a, so joins b's round
        Map<String, Set<String>> connectors = Map.of("a", Set.of("/a", "/a/sub"),
                                                     "b", Set.of("/a/sub"),
                                                     "c", Set.of("/c"),
                                                     "d", Set.of("/a"));

        assertEquals(List.of(List.of("a", "c"), List.of("b", "d")),
                     DatasetBackupService.groupByDisjointConnectors(List.of("a", "b", "c", "d"), connectors::get));
    }

    @Test
    public void givenUnknownDatasetWithNoConnectors_whenGrouping_thenJoinsFirstRound() {
        Map<String, Set<String>> connectors = Map.of("a", Set.of("/a"), MISSING_DATASET, Set.of());

        assertEquals(List.of(List.of("a", MISSING_DATASET)),
                     DatasetBackupService.groupByDisjointConnectors(List.of("a", MISSING_DATASET), connectors::get));
    }

    @Test
    public void givenTwoDatasetsWithDisjointProjectors_whenRestoreDatasets_thenProbedInParallel() throws Exception {
        // Given -- two datasets, each projector's probe pause waits for the other's: only possible in parallel
        String otherDapName = addSecondDataset(OTHER_NAME);
        CyclicBarrier bothProbing = new CyclicBarrier(2);
        List<String> met = Collections.synchronizedList(new ArrayList<>());
        registerDrivers(DAP_NAME, mockDriverFor(barrierProjector(bothProbing, 1, Duration.ofSeconds(10), met)));
        registerDrivers(otherDapName, mockDriverFor(barrierProjector(bothProbing, 1, Duration.ofSeconds(10), met)));

        // When
        cut.restoreDatasets("1", resultNode);

        // Then
        assertEquals(2, met.size(), "Both probes should have been pausing at the same time, got: " + met);
        assertTrue(resultNode.path(SUCCESS).asBoolean(false), RESTORE_SHOULD_SUCCEED + resultNode);
        assertEquals(2, DatasetBackupService_Test.getCallCount(DatasetBackupService_Test.RESTORE_TDB));
    }

    @Test
    public void givenRequestIdInLoggingContext_whenRestoreDatasets_thenProbeThreadsLogWithIt() throws Exception {
        // Given
        List<String> seen = Collections.synchronizedList(new ArrayList<>());
        FusekiProjector projector = mock(FusekiProjector.class);
        when(projector.isAtPausePoint()).thenReturn(true);
        doAnswer(invocation -> {
            seen.add(Thread.currentThread().getName() + "=" + MDC.get(FMod_RequestIDFilter.REQUEST_ID));
            return null;
        }).when(projector).requestPause();
        registerDrivers(DAP_NAME, mockDriverFor(projector));
        MDC.put(FMod_RequestIDFilter.REQUEST_ID, "req-123");

        try {
            // When
            cut.restoreDatasets("1", resultNode);
        } finally {
            MDC.remove(FMod_RequestIDFilter.REQUEST_ID);
        }

        // Then
        // the probe's pause ran on a probe thread with the request ID, as did the restore proper's own
        assertEquals(2, seen.size(), GOT + seen);
        assertTrue(seen.get(0).startsWith("restore-probe-") && seen.get(0).endsWith("=req-123"), GOT + seen);
        assertTrue(seen.get(1).endsWith("=req-123"), GOT + seen);
    }

    @Test
    public void givenTwoDatasetsSharingAProjector_whenRestoreDatasets_thenNeverProbedAtTheSameTime() throws Exception {
        // Given
        // a second dataset nested under the first, and a projector writing into the nested one, which pausing
        // either dataset pauses
        String nestedDapName = DAP_NAME + "/sub";
        String nestedName = "nested-ds";
        Path nestedTdb = baseDir.resolve("1").resolve(nestedName).resolve("tdb");
        Files.createDirectories(nestedTdb);
        Files.createFile(nestedTdb.resolve(nestedName + BACKUP_FILE_SUFFIX));
        DataAccessPoint nestedDap = new DataAccessPoint(nestedDapName,
                                                        DataService.newBuilder()
                                                                   .dataset(DatasetGraphFactory.createTxnMem())
                                                                   .build());
        when(mockRegistry.get(nestedName)).thenReturn(nestedDap);
        KConnectorDesc connector = mockConnector();
        when(connector.getDatasetName()).thenReturn(nestedDapName);
        FKRegistry.get().register(List.of("nested-topic"), connector);

        // ... whose probe pause waits (briefly) for another probe to pause it too, which must never happen
        CyclicBarrier bothProbing = new CyclicBarrier(2);
        List<String> met = Collections.synchronizedList(new ArrayList<>());
        registerDrivers(nestedDapName, mockDriverFor(barrierProjector(bothProbing, 2, Duration.ofMillis(500), met)));

        try {
            // When
            cut.restoreDatasets("1", resultNode);

            // Then
            assertEquals(List.of(), met, "Datasets sharing a projector must not be probed at the same time");
            // Both still pass their probes, one after the other (the nested dataset's backup file is named after its
            // data access point, so is not staged here; only the probes matter to this test)
            for (String name : List.of(DATASET_NAME, nestedName)) {
                assertFalse(resultNode.path(name).path(REASON).asText().startsWith("Pre-restore check"),
                            "Probe of " + name + " should pass, got: " + resultNode.path(name));
            }
            assertTrue(resultNode.has(ROLLBACK_POINT_BACKUP_ID), GOT + resultNode);
        } finally {
            FKRegistry.get().unregister(List.of("nested-topic"), connector);
        }
    }

    /**
     * Generates a PGP key pair, as {@link #PRIVATE_KEY} and {@link #PUBLIC_KEY}, protected by {@link #PASSKEY}
     *
     * @return Directory holding the keys; delete it once done
     */
    private static Path generateKeys() throws Exception {
        if (Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) == null) {
            Security.addProvider(new BouncyCastleProvider());
        }
        Path keys = Files.createTempDirectory("scg-restore-keys");
        try (OutputStream privateOut = Files.newOutputStream(keys.resolve(PRIVATE_KEY));
             OutputStream publicOut = Files.newOutputStream(keys.resolve(PUBLIC_KEY))) {
            RSAKeyPairGenerator.generateAndExportKeyRing(privateOut, publicOut, "test@example.org",
                                                         PASSKEY.toCharArray(), true);
        }
        return keys;
    }

    /**
     * A real (not test double) backup service that encrypts and decrypts with the keys in the given directory
     */
    private DatasetBackupService encryptedService(Path keys) throws Exception {
        return new DatasetBackupService(mockRegistry,
                                        new KeyPair(keys.resolve(PRIVATE_KEY).toUri().toURL(),
                                                    keys.resolve(PUBLIC_KEY).toUri().toURL(), PASSKEY),
                                        mock(DataSecurityPlugin.class));
    }

    /**
     * Registers a dataset the maintenance registry manages, in place of the default one
     */
    private DatasetGraphSwitchable managedDataset() throws Exception {
        Path container = Files.createDirectories(baseDir.resolve("dsg"));
        Files.createDirectories(container.resolve("Data-0001"));
        DatasetGraphSwitchable switchable =
                new DatasetGraphSwitchable(container, null, DatasetGraphFactory.createTxnMem());
        DataAccessPoint dap = new DataAccessPoint(DAP_NAME, DataService.newBuilder().dataset(switchable).build());
        when(mockRegistry.get(DAP_NAME)).thenReturn(dap);
        when(mockRegistry.accessPoints()).thenReturn(List.of(dap));
        return switchable;
    }

    private static void deleteRecursively(Path dir) throws Exception {
        try (Stream<Path> paths = Files.walk(dir)) {
            paths.sorted(Comparator.reverseOrder()).map(Path::toFile).forEach(java.io.File::delete);
        }
    }

    /**
     * Adds a second dataset, with a backup, alongside the default one
     *
     * @param name Dataset name, as the backup names it
     * @return Its data access point name
     */
    private String addSecondDataset(String name) throws Exception {
        String dapName = "/" + name;
        Path tdb = baseDir.resolve("1").resolve(name).resolve("tdb");
        Files.createDirectories(tdb);
        Files.createFile(tdb.resolve(name + BACKUP_FILE_SUFFIX));
        DataAccessPoint dap = mockRegistry.get(DAP_NAME);
        DataAccessPoint other = new DataAccessPoint(dapName,
                                                    DataService.newBuilder()
                                                               .dataset(DatasetGraphFactory.createTxnMem())
                                                               .build());
        when(mockRegistry.accessPoints()).thenReturn(List.of(dap, other));
        return dapName;
    }

    /**
     * A projector that is always at its pause point, and whose first {@code probes} pause requests (those made by
     * probes, rather than by the restore proper) each wait at the barrier, recording when another probe met them
     * there. Later pause requests do not wait.
     */
    private static FusekiProjector barrierProjector(CyclicBarrier barrier, int probes, Duration wait,
                                                    List<String> met) {
        FusekiProjector projector = mock(FusekiProjector.class);
        when(projector.isAtPausePoint()).thenReturn(true);
        AtomicInteger pauses = new AtomicInteger();
        doAnswer(invocation -> {
            if (pauses.incrementAndGet() <= probes && !barrier.isBroken()) {
                try {
                    barrier.await(wait.toMillis(), TimeUnit.MILLISECONDS);
                    met.add(Thread.currentThread().getName());
                } catch (TimeoutException | BrokenBarrierException e) {
                    // Not met, i.e. not probed at the same time as another dataset
                }
            }
            return null;
        }).when(projector).requestPause();
        return projector;
    }

    // -----------------------------------------------------------------------------------
    // Reflection helpers
    // -----------------------------------------------------------------------------------

    private List<String> backupDirEntries() throws Exception {
        try (var entries = Files.list(baseDir)) {
            return entries.map(p -> p.getFileName().toString()).sorted().toList();
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, List<ProjectorDriver<Bytes, RdfPayload, Event<Bytes, RdfPayload>>>> fksDrivers() {
        try {
            Field f = FKS.class.getDeclaredField("DRIVERS");
            f.setAccessible(true);
            return (Map<String, List<ProjectorDriver<Bytes, RdfPayload, Event<Bytes, RdfPayload>>>>) f.get(null);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("Failed to reflect FKS.DRIVERS — has the field been renamed?", e);
        }
    }

    @SafeVarargs
    private static void registerDrivers(String datasetName,
                                        ProjectorDriver<Bytes, RdfPayload, Event<Bytes, RdfPayload>>... drivers) {
        fksDrivers().put(datasetName, new ArrayList<>(List.of(drivers)));
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static ProjectorDriver<Bytes, RdfPayload, Event<Bytes, RdfPayload>> mockDriverFor(FusekiProjector projector) {
        ProjectorDriver<Bytes, RdfPayload, Event<Bytes, RdfPayload>> driver = mock(ProjectorDriver.class);
        when(driver.getProjector()).thenReturn((Projector) projector);
        return driver;
    }

    private static Duration setPauseTimeoutForTest(Duration newTimeout) throws Exception {
        Field f = DatasetBackupService.class.getDeclaredField("KAFKA_PAUSE_TIMEOUT");
        f.setAccessible(true);
        Duration previous = (Duration) f.get(null);
        f.set(null, newTimeout);
        return previous;
    }

    private static KConnectorDesc mockConnector() {
        KConnectorDesc connector = mock(KConnectorDesc.class);
        when(connector.getTopics()).thenReturn(List.of("test-topic"));
        when(connector.getMaxTransactionDuration()).thenReturn(Duration.ofSeconds(30));
        when(connector.getBatchSizeBytes()).thenReturn(1024L * 1024L);
        when(connector.getHighLagThreshold()).thenReturn(10_000L);
        when(connector.getLowVolumeBatchSizeThreshold()).thenReturn(100);
        when(connector.getBatchSizeTrackingWindow()).thenReturn(10);
        return connector;
    }

    private static void waitFor(java.util.function.BooleanSupplier condition, Duration timeout,
                                String failureMessage) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            LockSupport.parkNanos(Duration.ofMillis(10).toNanos());
        }
        throw new AssertionError(failureMessage + " (within " + timeout + ")");
    }

    /**
     * An event source that is caught up but not exhausted, i.e. every poll blocks for the timeout
     * and then yields nothing.  Models a quiet Kafka topic, the state a dataset is in when a
     * restore is run on a system that has processed everything.
     */
    private static final class QuietEventSource implements EventSource<Bytes, RdfPayload> {

        private volatile boolean closed = false;

        @Override
        public boolean availableImmediately() {
            return false;
        }

        @Override
        public boolean isExhausted() {
            // Caught up is not the same as exhausted, more events may arrive later
            return this.closed;
        }

        @Override
        public void close() {
            this.closed = true;
        }

        @Override
        public boolean isClosed() {
            return this.closed;
        }

        @Override
        public Event<Bytes, RdfPayload> poll(Duration timeout) {
            try {
                Thread.sleep(timeout.toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return null;
        }

        @Override
        public Long remaining() {
            return 0L;
        }

        @Override
        public void processed(Collection<Event<?, ?>> processedEvents) {
            // No-op
        }
    }
}