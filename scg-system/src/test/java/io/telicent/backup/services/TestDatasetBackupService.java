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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.telicent.backup.utils.BackupUtils;
import io.telicent.core.DatasetMaintenanceRegistry;
import io.telicent.core.LabelsMaintenanceTestSupport;
import io.telicent.jena.abac.ABAC;
import io.telicent.jena.abac.core.DatasetGraphABAC;
import io.telicent.jena.abac.labels.LabelsStore;
import io.telicent.jena.abac.labels.LabelsStoreMem;
import io.telicent.smart.cache.security.data.DataSecurityException;
import io.telicent.smart.cache.security.data.plugins.DataSecurityPlugin;
import io.telicent.smart.cache.storage.BackupConfig;
import io.telicent.smart.cache.storage.BackupStatus;
import io.telicent.smart.cache.storage.RestoreConfig;
import io.telicent.smart.cache.storage.RestoreStatus;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.jena.fuseki.server.DataAccessPoint;
import org.apache.jena.fuseki.server.DataAccessPointRegistry;
import org.apache.jena.fuseki.server.DataService;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.sparql.core.DatasetGraphFactory;
import org.apache.jena.tdb2.store.DatasetGraphSwitchable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static io.telicent.backup.services.DatasetBackupService_Test.*;
import static io.telicent.backup.utils.JsonFileUtils.OBJECT_MAPPER;
import static java.util.Collections.emptyList;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

public class TestDatasetBackupService {

    public final DataAccessPointRegistry mockRegistry = mock(DataAccessPointRegistry.class);
    private final DatasetBackupService cut = new DatasetBackupService_Test(mockRegistry);
    private final ObjectNode RESULT_NODE = OBJECT_MAPPER.createObjectNode();
    private Path baseDir;

    @BeforeEach
    public void setup() throws Exception {
        DatasetBackupService_Test.clear();

        baseDir = Files.createTempDirectory("test-temp-folder");
        baseDir.toFile().deleteOnExit();

        BackupUtils.dirBackups = baseDir.toString();
        RESULT_NODE.removeAll();
    }

    @AfterEach
    public void cleanup() throws Exception {
        Files.walk(baseDir)
                .filter(p -> !p.equals(baseDir))
                .sorted(Comparator.reverseOrder())
                .map(Path::toFile)
                .forEach(File::delete);
    }

    /*
     * DELETE TESTS
     */
    @Test
    @DisplayName("Delete backup does nothing when the ID does not exist")
    public void test_delete_when_ID_does_not_exist() {
        // given
        String missingID = "not-there";

        // when
        ObjectNode result = cut.deleteBackup(missingID);

        // then
        assertEquals(0, DatasetBackupService_Test.getCallCount(DELETE_BACKUP_DIR));
        assertTrue(result.has("success"));
        assertFalse(result.get("success").asBoolean());
        assertTrue(result.has("reason"));
        assertTrue(result.get("reason").asText().contains("Backup path unsuitable"));
    }

    @Test
    @DisplayName("Delete backup works when the ID does exist")
    public void test_delete_when_ID_does_exist() {
        // given
        Path parent = baseDir.getParent();
        BackupUtils.dirBackups = parent.toAbsolutePath().toString();
        String existingID = baseDir.getFileName().toString();

        // when
        ObjectNode result = cut.deleteBackup(existingID);

        // then
        assertEquals(4, DatasetBackupService_Test.getCallCount(DELETE_BACKUP_DIR));
        assertTrue(result.has("success"));
        assertTrue(result.get("success").asBoolean());
    }

    @Test
    @DisplayName("Delete backup recognises and removes an encryption-only (.zip.enc) backup")
    public void test_delete_encryptedOnlyBackup() throws IOException {
        // given - a completed encrypted backup can survive as nothing but <id>.zip.enc
        final DataSecurityPlugin mockPlugin = mock(DataSecurityPlugin.class);
        final DatasetBackupService realService = new DatasetBackupService(mockRegistry, mockPlugin);
        final String id = "31";
        final Path encFile = baseDir.resolve(id + ".zip.enc");
        Files.createFile(encFile);

        // when
        final ObjectNode result = realService.deleteBackup(id);

        // then - it must be treated as a valid backup and the encrypted file physically removed
        assertTrue(result.has("success"));
        assertTrue(result.get("success").asBoolean());
        assertFalse(Files.exists(encFile), "Encrypted backup file should have been deleted");
    }

    @Test
    @DisplayName("Delete backup removes the encrypted artifact of a full encrypted backup")
    public void test_delete_fullEncryptedBackup_removesEncFile() throws IOException {
        // given - a full encrypted backup on disk: <id>.zip.enc plus its metadata <id>_info.json
        final DataSecurityPlugin mockPlugin = mock(DataSecurityPlugin.class);
        final DatasetBackupService realService = new DatasetBackupService(mockRegistry, mockPlugin);
        final String id = "31";
        final Path encFile = baseDir.resolve(id + ".zip.enc");
        final Path infoFile = baseDir.resolve(id + "_info.json");
        Files.createFile(encFile);
        Files.createFile(infoFile);

        // when
        final ObjectNode result = realService.deleteBackup(id);

        // then - the encrypted artifact must not be left behind (previously it was leaked)
        assertTrue(result.has("success"));
        assertTrue(result.get("success").asBoolean());
        assertFalse(Files.exists(encFile), "Encrypted backup file should have been deleted");
        assertFalse(Files.exists(infoFile), "Backup metadata file should have been deleted");
    }

    /*
     * LIST BACKUP TESTS
     */

    @Test
    @DisplayName("List displays empty json when directory is empty")
    public void test_listBackups_emptyDir() {
        // given
        // when
        ObjectNode result = cut.listBackups();

        // then
        assertEquals("{}", result.toString());
    }

    @Test
    @DisplayName("List backups when directory contains details")
    public void test_listBackups_contents() throws IOException {
        // given
        Path parent = baseDir.getParent();
        BackupUtils.dirBackups = parent.toAbsolutePath().toString();
        try {
            Files.createFile(Path.of(BackupUtils.dirBackups + "/1_info.json"));
        } catch (FileAlreadyExistsException e) {
            // ignore
        }

        // when
        ObjectNode result = cut.listBackups();

        // then
        assertNotEquals("{}", result.toString());
    }

    @Test
    @DisplayName("List datasets returns sanitised dataset names")
    public void test_listDatasets_contents() {
        // given
        DataAccessPoint first = new DataAccessPoint("/ds-one", DataService.newBuilder().dataset(DatasetGraphFactory.createTxnMem()).build());
        DataAccessPoint second = new DataAccessPoint("ds-two/", DataService.newBuilder().dataset(DatasetGraphFactory.createTxnMem()).build());
        when(mockRegistry.accessPoints()).thenReturn(List.of(first, second));

        // when
        ArrayNode result = cut.listDatasets();

        // then
        assertEquals(List.of("ds-one", "ds-two"), OBJECT_MAPPER.convertValue(result, List.class));
    }

    @Test
    @DisplayName("Return the details for a backup of an empty database")
    public void test_backupDetails_emptyDir() throws IOException {
        // given
        Path parent = baseDir.getParent();
        BackupUtils.dirBackups = parent.toAbsolutePath().toString();

        String datasetName = "dataset-name";
        DatasetGraphABAC dsgABAC = ABAC.authzDataset(DatasetGraphFactory.createTxnMem(),
                null,
                mock(LabelsStore.class),
                null,
                null);

        DataAccessPoint dap = new DataAccessPoint(datasetName, DataService.newBuilder().dataset(dsgABAC).build());
        when(mockRegistry.accessPoints()).thenReturn(List.of(dap));

        ObjectNode backupResult = OBJECT_MAPPER.createObjectNode();
        cut.backupDataset(datasetName, backupResult);


        Pattern numericZipPattern = Pattern.compile("^(\\d+)\\.zip$", Pattern.CASE_INSENSITIVE);
        Optional<Integer> maxId = Files.list(parent)
                .filter(Files::isRegularFile)
                .map(Path::getFileName)
                .map(Path::toString)
                .filter(name -> numericZipPattern.matcher(name).matches())
                .map(name -> Integer.parseInt(name.replace(".zip", "")))
                .max(Comparator.naturalOrder());

        if (maxId.isPresent()) {
            int backupId = maxId.get() + 1;

            // when
            ObjectNode result = cut.getDetails(Integer.toString(backupId));

            // then
            String[] existingFields = {"backup-id", "details-path"};
            for (String field : existingFields) {
                assertTrue(result.has(field));
            }
            String[] missingFields = {"zip-size-in-bytes", "zip-size-in-bytes", "start-time", "end-time", "backup-duration-in-ms", "backup-duration-in-ms"};
            for (String field : missingFields) {
                assertFalse(result.has(field), field);
            }
        }
        else {
            String files = Files.list(parent)
                    .map(Path::toString)
                    .collect(Collectors.joining(", "));
            fail("No backups at " + parent + ": " + files);
        }

    }

    @Test
    @DisplayName("Return the details for a backup of a non-empty database")
    public void test_backupDetails_contents() {
        // given
        Path parent = baseDir.getParent();
        BackupUtils.dirBackups = parent.toAbsolutePath().toString();

        String datasetName = "dataset-name";
        DatasetGraphABAC dsgABAC = ABAC.authzDataset(DatasetGraphFactory.createTxnMem(),
                null,
                mock(LabelsStore.class),
                null,
                null);

        DataAccessPoint dap = new DataAccessPoint("dataset-name", DataService.newBuilder().dataset(dsgABAC).build());
        when(mockRegistry.accessPoints()).thenReturn(List.of(dap));
        ObjectNode backupResponse = OBJECT_MAPPER.createObjectNode();
        cut.backupDataset(datasetName, backupResponse);
        String backupId = String.valueOf(backupResponse.get("backup-id"));

        // when
        ObjectNode result = cut.getDetails(backupId);

        // then
        String[] requiredFields = {"backup-id", "details-path", "zip-size", "zip-size-in-bytes", "start-time", "end-time", "backup-duration-in-ms", "backup-duration-in-ms"};
        for (String field : requiredFields) {
            assertTrue(result.has(field));
        }
    }

    /*
     * BACK UP TESTS
     */

    @Test
    @DisplayName("Calling backup with a missing dataset name")
    public void test_backup_missing_DatasetName() {
        // given
        String datasetName = "datasetName";
        DataAccessPoint dap = new DataAccessPoint("different-name", DataService.newBuilder().build());
        when(mockRegistry.accessPoints()).thenReturn(List.of(dap));

        // when
        ObjectNode result = OBJECT_MAPPER.createObjectNode();
        cut.backupDataset(datasetName, result);

        // then
        assertTrue(result.has("backup-id"));
        assertEquals(1, result.get("backup-id").asInt());
        assertTrue(result.has("datasets"));
        assertTrue(result.get("datasets").isArray());
        assertEquals(0, result.get("datasets").size());
        assertEquals(0, DatasetBackupService_Test.getCallCount(BACKUP_TDB));
        assertEquals(0, DatasetBackupService_Test.getCallCount(BACKUP_LABELS));
    }

    @Test
    @DisplayName("Call backup with an empty registry of endpoints")
    public void test_backup_emptyRegistry() {
        // given
        String datasetName = "datasetName";
        when(mockRegistry.accessPoints()).thenReturn(emptyList());

        // when
        ObjectNode result = OBJECT_MAPPER.createObjectNode();
        cut.backupDataset(datasetName, result);

        // then
        assertTrue(result.has("backup-id"));
        assertEquals(1, result.get("backup-id").asInt());
        assertTrue(result.has("datasets"));
        assertTrue(result.get("datasets").isArray());
        assertEquals(0, result.get("datasets").size());
        assertEquals(0, DatasetBackupService_Test.getCallCount(BACKUP_TDB));
        assertEquals(0, DatasetBackupService_Test.getCallCount(BACKUP_LABELS));
    }

    @Test
    @DisplayName("Backup rejects a managed dataset when another maintenance operation is already active")
    public void test_backup_rejects_when_managed_dataset_under_maintenance() throws Exception {
        // given
        String datasetName = "dataset-name";
        DatasetGraphSwitchable managedDataset = createPersistentSwitchableDataset();
        DataAccessPoint dap = new DataAccessPoint(datasetName, DataService.newBuilder().dataset(managedDataset).build());
        when(mockRegistry.accessPoints()).thenReturn(List.of(dap));
        Optional<DatasetMaintenanceRegistry.MaintenanceHandle> maintenance =
                DatasetMaintenanceRegistry.begin(managedDataset, datasetName,
                                                 DatasetMaintenanceRegistry.MaintenanceOperation.RESTORE);
        assertTrue(maintenance.isPresent());

        try {
            // when
            ObjectNode result = OBJECT_MAPPER.createObjectNode();
            cut.backupDataset(datasetName, result);

            // then
            assertTrue(result.has("datasets"));
            assertEquals(1, result.get("datasets").size());
            JsonNode dataset = result.get("datasets").get(0);
            assertEquals(datasetName, dataset.get("dataset-name").asText());
            assertTrue(dataset.has("success"));
            assertFalse(dataset.get("success").asBoolean());
            assertTrue(dataset.get("reason").asText().contains("Another maintenance operation is already in progress"));
            assertEquals(0, DatasetBackupService_Test.getCallCount(BACKUP_TDB));
            assertEquals(0, DatasetBackupService_Test.getCallCount(BACKUP_LABELS));
        } finally {
            DatasetMaintenanceRegistry.end(maintenance.get());
        }
    }


    @Test
    @DisplayName("Happy path call of backup with ABAC and RocksDB labels entries")
    public void test_backup_happyPath_abac_rocksDB_labels() {
        // given
        String datasetName = "dataset-name";
        DatasetGraphABAC dsgABAC = ABAC.authzDataset(DatasetGraphFactory.createTxnMem(),
                null,
                mock(LabelsStore.class),
                null,
                null);

        DataAccessPoint dap = new DataAccessPoint("dataset-name", DataService.newBuilder().dataset(dsgABAC).build());
        DataAccessPoint dap2 = new DataAccessPoint("dataset-ignore", DataService.newBuilder().dataset(dsgABAC).build());
        when(mockRegistry.accessPoints()).thenReturn(List.of(dap, dap2));

        // when
        ObjectNode result = OBJECT_MAPPER.createObjectNode();
        cut.backupDataset(datasetName, result);

        // then
        assertTrue(result.has("backup-id"));
        assertEquals(1, result.get("backup-id").asInt());
        assertTrue(result.has("datasets"));
        assertTrue(result.get("datasets").isArray());
        assertEquals(1, result.get("datasets").size());
        ArrayNode datasets = (ArrayNode) result.get("datasets");
        JsonNode dataset = datasets.get(0);
        assertTrue(dataset.has("dataset-name"));
        assertTrue(dataset.get("dataset-name").isTextual());
        assertEquals(datasetName, dataset.get("dataset-name").asText());

        assertTrue(dataset.has("tdb"));
        JsonNode tdbNode = dataset.get("tdb");
        assertTrue(tdbNode.has("success"));
        assertTrue(tdbNode.get("success").asBoolean());

        assertTrue(dataset.has("labels"));
        JsonNode labelsNode = dataset.get("labels");
        assertTrue(labelsNode.has("success"));
        assertTrue(labelsNode.get("success").asBoolean());

        assertEquals(1, DatasetBackupService_Test.getCallCount(BACKUP_TDB));
        assertEquals(1, DatasetBackupService_Test.getCallCount(BACKUP_LABELS));
    }

    @Test
    @DisplayName("Happy path call of backup with ABAC and RocksDB labels entries with multiple entries already (will be ID 3)")
    public void test_backup_happyPath_abac_rocksDB_labels_multi() throws IOException {
        // given

        // This only needs to be a zip file (no contents required)
        File altZip = new File(baseDir + "/backup.zip");
        assertTrue(altZip.createNewFile());
        altZip.deleteOnExit();

        // This only needs to be a directory (no contents required)
        File altDir = new File(baseDir + "/2");
        assertTrue(altDir.mkdir());
        altDir.deleteOnExit();

        String datasetName = "dataset-name";
        DatasetGraphABAC dsgABAC = ABAC.authzDataset(DatasetGraphFactory.createTxnMem(),
                null,
                mock(LabelsStore.class),
                null,
                null);

        DataAccessPoint dap = new DataAccessPoint("dataset-name", DataService.newBuilder().dataset(dsgABAC).build());
        DataAccessPoint dap2 = new DataAccessPoint("dataset-ignore", DataService.newBuilder().dataset(dsgABAC).build());
        when(mockRegistry.accessPoints()).thenReturn(List.of(dap, dap2));

        // when
        ObjectNode result = OBJECT_MAPPER.createObjectNode();
        cut.backupDataset(datasetName, result);

        // then
        assertTrue(result.has("backup-id"));
        assertEquals(3, result.get("backup-id").asInt());
        assertTrue(result.has("datasets"));
        assertTrue(result.get("datasets").isArray());
        assertEquals(1, result.get("datasets").size());
        ArrayNode datasets = (ArrayNode) result.get("datasets");
        JsonNode dataset = datasets.get(0);
        assertTrue(dataset.has("dataset-name"));
        assertTrue(dataset.get("dataset-name").isTextual());
        assertEquals(datasetName, dataset.get("dataset-name").asText());

        assertTrue(dataset.has("tdb"));
        JsonNode tdbNode = dataset.get("tdb");
        assertTrue(tdbNode.has("success"));
        assertTrue(tdbNode.get("success").asBoolean());

        assertTrue(dataset.has("labels"));
        JsonNode labelsNode = dataset.get("labels");
        assertTrue(labelsNode.has("success"));
        assertTrue(labelsNode.get("success").asBoolean());

        assertEquals(1, DatasetBackupService_Test.getCallCount(BACKUP_TDB));
        assertEquals(1, DatasetBackupService_Test.getCallCount(BACKUP_LABELS));
    }

    @Test
    @DisplayName("Happy path backup all datasets with ABAC and RocksDB labels when no ID is specified")
    public void test_backup_happyPath_abac_rocksDB_labels_noID() {
        // given
        String datasetName = "dataset-name";
        String datasetName2 = "dataset-include";
        DatasetGraphABAC dsgABAC = ABAC.authzDataset(DatasetGraphFactory.createTxnMem(),
                null,
                mock(LabelsStore.class),
                null,
                null);

        DataAccessPoint dap = new DataAccessPoint("dataset-name", DataService.newBuilder().dataset(dsgABAC).build());
        DataAccessPoint dap2 = new DataAccessPoint("dataset-include", DataService.newBuilder().dataset(dsgABAC).build());
        when(mockRegistry.accessPoints()).thenReturn(List.of(dap, dap2));

        // when
        ObjectNode result = OBJECT_MAPPER.createObjectNode();
        cut.backupDataset(null, result);

        // then
        assertTrue(result.has("backup-id"));
        assertEquals(1, result.get("backup-id").asInt());
        assertTrue(result.has("datasets"));
        assertTrue(result.get("datasets").isArray());
        assertEquals(2, result.get("datasets").size());
        ArrayNode datasets = (ArrayNode) result.get("datasets");

        JsonNode dataset = datasets.get(0);
        assertTrue(dataset.has("dataset-name"));
        assertTrue(dataset.get("dataset-name").isTextual());
        assertEquals(datasetName, dataset.get("dataset-name").asText());

        assertTrue(dataset.has("tdb"));
        JsonNode tdbNode = dataset.get("tdb");
        assertTrue(tdbNode.has("success"));
        assertTrue(tdbNode.get("success").asBoolean());

        assertTrue(dataset.has("labels"));
        JsonNode labelsNode = dataset.get("labels");
        assertTrue(labelsNode.has("success"));
        assertTrue(labelsNode.get("success").asBoolean());

        dataset = datasets.get(1);
        assertTrue(dataset.has("dataset-name"));
        assertTrue(dataset.get("dataset-name").isTextual());
        assertEquals(datasetName2, dataset.get("dataset-name").asText());

        assertTrue(dataset.has("tdb"));
        tdbNode = dataset.get("tdb");
        assertTrue(tdbNode.has("success"));
        assertTrue(tdbNode.get("success").asBoolean());

        assertTrue(dataset.has("labels"));
        labelsNode = dataset.get("labels");
        assertTrue(labelsNode.has("success"));
        assertTrue(labelsNode.get("success").asBoolean());

        assertEquals(2, DatasetBackupService_Test.getCallCount(BACKUP_TDB));
        assertEquals(2, DatasetBackupService_Test.getCallCount(BACKUP_LABELS));
    }

    @Test
    @DisplayName("Happy path backup with TDB only (no ABAC or Labels)")
    public void test_backup_happyPath_tdb_only() {
        // given
        String datasetName = "dataset-name";
        DataAccessPoint dap = new DataAccessPoint("dataset-name", DataService.newBuilder().build());
        when(mockRegistry.accessPoints()).thenReturn(List.of(dap));

        // when
        ObjectNode result = OBJECT_MAPPER.createObjectNode();
        cut.backupDataset(datasetName, result);

        // then
        assertTrue(result.has("backup-id"));
        assertEquals(1, result.get("backup-id").asInt());
        assertTrue(result.has("datasets"));
        assertTrue(result.get("datasets").isArray());
        assertEquals(1, result.get("datasets").size());
        ArrayNode datasets = (ArrayNode) result.get("datasets");
        JsonNode dataset = datasets.get(0);
        assertTrue(dataset.has("dataset-name"));
        assertTrue(dataset.get("dataset-name").isTextual());
        assertEquals(datasetName, dataset.get("dataset-name").asText());

        assertTrue(dataset.has("tdb"));
        JsonNode tdbNode = dataset.get("tdb");
        assertTrue(tdbNode.has("success"));
        assertTrue(tdbNode.get("success").asBoolean());

        assertTrue(dataset.has("labels"));
        JsonNode labelsNode = dataset.get("labels");
        assertTrue(labelsNode.has("success"));
        assertTrue(labelsNode.get("success").asBoolean());

        assertEquals(1, DatasetBackupService_Test.getCallCount(BACKUP_TDB));
        assertEquals(1, DatasetBackupService_Test.getCallCount(BACKUP_LABELS));
    }

    @Test
    @DisplayName("Happy path backup with ABAC but not RocksDB labels")
    public void test_backup_happyPath_abac_not_rocksDB() {
        // given
        String datasetName = "dataset-name";
        DatasetGraphABAC dsgABAC = ABAC.authzDataset(DatasetGraphFactory.createTxnMem(),
                null,
                null,
                null,
                null);

        DataAccessPoint dap = new DataAccessPoint("dataset-name", DataService.newBuilder().dataset(dsgABAC).build());
        when(mockRegistry.accessPoints()).thenReturn(List.of(dap));

        // when
        ObjectNode result = OBJECT_MAPPER.createObjectNode();
        cut.backupDataset(datasetName, result);

        // then
        assertTrue(result.has("backup-id"));
        assertEquals(1, result.get("backup-id").asInt());
        assertTrue(result.has("datasets"));
        assertTrue(result.get("datasets").isArray());
        assertEquals(1, result.get("datasets").size());
        ArrayNode datasets = (ArrayNode) result.get("datasets");
        JsonNode dataset = datasets.get(0);
        assertTrue(dataset.has("dataset-name"));
        assertTrue(dataset.get("dataset-name").isTextual());
        assertEquals(datasetName, dataset.get("dataset-name").asText());
        assertTrue(dataset.get("dataset-name").isTextual());

        assertTrue(dataset.has("tdb"));
        JsonNode tdbNode = dataset.get("tdb");
        assertTrue(tdbNode.has("success"));
        assertTrue(tdbNode.get("success").asBoolean());

        assertTrue(dataset.has("labels"));
        JsonNode labelsNode = dataset.get("labels");
        assertTrue(labelsNode.has("success"));
        assertTrue(labelsNode.get("success").asBoolean());

        assertEquals(1, DatasetBackupService_Test.getCallCount(BACKUP_TDB));
        assertEquals(1, DatasetBackupService_Test.getCallCount(BACKUP_LABELS));
    }

    @Test
    @DisplayName("Backup when TDB encounters an exception")
    public void test_backup_happyPath_tdb_exception() {
        // given
        String datasetName = "dataset-name";
        DataAccessPoint dap = new DataAccessPoint("dataset-name", DataService.newBuilder().build());
        when(mockRegistry.accessPoints()).thenReturn(List.of(dap));

        DatasetBackupService_Test.setupExceptionForMethod(BACKUP_TDB, "Test Jena Failure");

        // when
        ObjectNode result = OBJECT_MAPPER.createObjectNode();
        cut.backupDataset(datasetName, result);

        // then
        assertTrue(result.has("backup-id"));
        assertEquals(1, result.get("backup-id").asInt());
        assertTrue(result.has("datasets"));
        assertTrue(result.get("datasets").isArray());
        assertEquals(1, result.get("datasets").size());
        ArrayNode datasets = (ArrayNode) result.get("datasets");
        JsonNode dataset = datasets.get(0);
        assertTrue(dataset.has("dataset-name"));
        assertTrue(dataset.get("dataset-name").isTextual());
        assertEquals(datasetName, dataset.get("dataset-name").asText());

        assertTrue(dataset.has("tdb"));
        JsonNode tdbNode = dataset.get("tdb");
        assertTrue(tdbNode.has("success"));
        assertFalse(tdbNode.get("success").asBoolean());

        assertTrue(dataset.has("labels"));
        JsonNode labelsNode = dataset.get("labels");
        assertTrue(labelsNode.has("success"));
        assertTrue(labelsNode.get("success").asBoolean());

        assertEquals(1, DatasetBackupService_Test.getCallCount(BACKUP_TDB));
        assertEquals(1, DatasetBackupService_Test.getCallCount(BACKUP_LABELS));
    }


    @Test
    @DisplayName("Backup with ABAC and RocksDB labels when both TDB and Labels encounter exceptions")
    public void test_backup_abac_rocksDB_exceptions() {
        // given
        String datasetName = "dataset-name";
        DatasetGraphABAC dsgABAC = ABAC.authzDataset(DatasetGraphFactory.createTxnMem(),
                null,
                mock(LabelsStore.class),
                null,
                null);
        DataAccessPoint dap = new DataAccessPoint("dataset-name", DataService.newBuilder().dataset(dsgABAC).build());
        when(mockRegistry.accessPoints()).thenReturn(List.of(dap));

        DatasetBackupService_Test.setupExceptionForMethod(BACKUP_TDB, "Test Jena Failure");
        DatasetBackupService_Test.setupExceptionForMethod(BACKUP_LABELS, "Test Rocks DB Failure");

        // when
        ObjectNode result = OBJECT_MAPPER.createObjectNode();
        cut.backupDataset(datasetName, result);

        // then
        assertTrue(result.has("backup-id"));
        assertEquals(1, result.get("backup-id").asInt());
        assertTrue(result.has("datasets"));
        assertTrue(result.get("datasets").isArray());
        assertEquals(1, result.get("datasets").size());
        ArrayNode datasets = (ArrayNode) result.get("datasets");
        JsonNode dataset = datasets.get(0);
        assertTrue(dataset.has("dataset-name"));
        assertTrue(dataset.get("dataset-name").isTextual());
        assertEquals(datasetName, dataset.get("dataset-name").asText());

        assertTrue(dataset.has("tdb"));
        JsonNode tdbNode = dataset.get("tdb");
        assertTrue(tdbNode.has("success"));
        assertFalse(tdbNode.get("success").asBoolean());

        assertTrue(dataset.has("labels"));
        JsonNode labelsNode = dataset.get("labels");
        assertTrue(labelsNode.has("success"));
        assertFalse(labelsNode.get("success").asBoolean());

        assertEquals(1, DatasetBackupService_Test.getCallCount(BACKUP_TDB));
        assertEquals(1, DatasetBackupService_Test.getCallCount(BACKUP_LABELS));
    }

    @Test
    @DisplayName("Restore TDB when the directory is wrong/missing")
    public void test_restoreTDB_wrongDir() {
        // given
        String missingPath = "/does_not_exist";
        DataAccessPoint mockDataAccessPoint = mock(DataAccessPoint.class);
        when(mockDataAccessPoint.getName()).thenReturn("test");

        // when
        cut.restoreTDB(mockDataAccessPoint, missingPath, RESULT_NODE);

        // then
        assertTrue(RESULT_NODE.has("success"));
        assertFalse(RESULT_NODE.get("success").asBoolean());
        assertTrue(RESULT_NODE.has("reason"));
        assertTrue(RESULT_NODE.get("reason").isTextual());
        assertTrue(RESULT_NODE.get("reason").asText().startsWith("Restore file not found:"));
    }

    @Test
    @DisplayName("Happy path for executing backup of Label Store")
    public void test_executeBackupLabelStore_happyPath() {
        // given
        final var mockPlugin = mock(DataSecurityPlugin.class);
        final var capability = mock(LabelsMaintenanceTestSupport.MaintainableLabelsStore.class);
        when(capability.backup(any(BackupConfig.class))).thenReturn(BackupStatus.builder().success(true).build());
        LabelsMaintenanceTestSupport.withLabelsStore(mockPlugin, null, capability);
        final var datasetBackupService = new DatasetBackupService(null, mockPlugin);
        final var mockDataAccessPoint = mock(DataAccessPoint.class);
        final var mockDataService = mock(DataService.class);
        when(mockDataAccessPoint.getDataService()).thenReturn(mockDataService);
        when(mockDataService.getDataset()).thenReturn(DatasetGraphFactory.createTxnMem());
        // when
        datasetBackupService.backupLabelStore(mockDataAccessPoint, "doesn't matter", RESULT_NODE);
        // then
        assertTrue(RESULT_NODE.has("success"));
        assertTrue(RESULT_NODE.get("success").asBoolean());
    }

    @Test
    @DisplayName("Happy path for executing restore of Label Store")
    public void test_executeRestoreLabelStore_happyPath() {
        // given
        final var mockPlugin = mock(DataSecurityPlugin.class);
        final var capability = mock(LabelsMaintenanceTestSupport.MaintainableLabelsStore.class);
        when(capability.restore(any(RestoreConfig.class))).thenReturn(RestoreStatus.builder().success(true).build());
        LabelsMaintenanceTestSupport.withLabelsStore(mockPlugin, null, capability);
        final var datasetBackupService = new DatasetBackupService(null, mockPlugin);
        final var mockDataAccessPoint = mock(DataAccessPoint.class);
        final var mockDataService = mock(DataService.class);
        when(mockDataAccessPoint.getDataService()).thenReturn(mockDataService);
        when(mockDataService.getDataset()).thenReturn(DatasetGraphFactory.createTxnMem());
        // when
        datasetBackupService.restoreLabelStore(mockDataAccessPoint, "doesn't matter", RESULT_NODE);
        // then
        assertTrue(RESULT_NODE.has("success"));
        assertTrue(RESULT_NODE.get("success").asBoolean());
    }

    /*
     * RESTORE TESTS
     */

    @Test
    @DisplayName("Restore datasets when the directory is wrong/missing")
    public void test_restoreDatasets_wrongDir() throws Exception {
        // given
        String missingID = "does_not_exist";
        // when
        ObjectNode result = OBJECT_MAPPER.createObjectNode();
        cut.restoreDatasets(missingID, result);
        // then
        assertTrue(result.has("restorePath"));
        assertTrue(result.has("success"));
        assertFalse(result.get("success").asBoolean());
        assertTrue(result.has("reason"));
        assertTrue(result.get("reason").isTextual());
        assertTrue(result.get("reason").asText().contains("Restore path unsuitable"));
        assertTrue(result.has("backup-success"));
        assertEquals("false", result.get("backup-success").asText());
        assertEquals(0, DatasetBackupService_Test.getCallCount(RESTORE_TDB));
        assertEquals(0, DatasetBackupService_Test.getCallCount(RESTORE_LABELS));
    }

    @Test
    @DisplayName("Restore datasets when there are no backups in the directory")
    public void test_restoreDatasets_NoBackups() throws Exception {
        // given
        String emptyID = "empty_dir";
        File newDir = new File(baseDir.toString() + "/" + emptyID);
        assertTrue(newDir.mkdir());
        newDir.deleteOnExit();
        // when
        ObjectNode result = OBJECT_MAPPER.createObjectNode();
        cut.restoreDatasets(emptyID, result);
        // then
        assertTrue(result.has("restorePath"));
        assertTrue(result.has("success"));
        assertFalse(result.get("success").asBoolean());
        assertTrue(result.has("reason"));
        assertTrue(result.get("reason").isTextual());
        assertTrue(result.get("reason").asText().contains("Restore path unsuitable"));
        assertTrue(result.has("backup-success"));
        assertEquals("false", result.get("backup-success").asText());
        assertEquals(0, DatasetBackupService_Test.getCallCount(RESTORE_TDB));
        assertEquals(0, DatasetBackupService_Test.getCallCount(RESTORE_LABELS));
    }

    @Test
    @DisplayName("Restore datasets when no matching dataset is found")
    public void test_restoreDatasets_NoMatch() throws Exception {
        // given
        String restoreID = "1";
        File newDir = new File(baseDir.toString() + "/" + restoreID);
        assertTrue(newDir.mkdir());
        newDir.deleteOnExit();

        String datasetName = "dataset";
        File newDataset = new File(newDir + "/" + datasetName);
        assertTrue(newDataset.mkdir());
        newDataset.deleteOnExit();

        when(mockRegistry.get(anyString())).thenReturn(null);
        when(mockRegistry.accessPoints()).thenReturn(emptyList());

        // when
        ObjectNode result = OBJECT_MAPPER.createObjectNode();
        cut.restoreDatasets(restoreID, result);

        // then
        assertTrue(result.has("restorePath"));
        assertTrue(result.has("success"));
        assertFalse(result.get("success").asBoolean());
        assertTrue(result.has(datasetName));
        JsonNode dataset = result.get("dataset");
        assertTrue(dataset.has("success"));
        assertFalse(dataset.get("success").asBoolean());
        assertTrue(dataset.get("reason").asText().contains("does not exist"));
        assertTrue(result.has("backup-success"));
        assertEquals("false", result.get("backup-success").asText());
        assertEquals(0, DatasetBackupService_Test.getCallCount(RESTORE_TDB));
        assertEquals(0, DatasetBackupService_Test.getCallCount(RESTORE_LABELS));
    }

    @Test
    @DisplayName("Restore datasets with ABAC and RocksDB labels (happy path)")
    public void test_restoreDatasets_abac_rocksDB() throws Exception {
        // given
        String restoreID = "1";
        File newDir = new File(baseDir.toString() + "/" + restoreID);
        assertTrue(newDir.mkdir());
        newDir.deleteOnExit();

        String datasetName = "ds";
        File newDataset = new File(newDir + "/" + datasetName);
        assertTrue(newDataset.mkdir());
        newDataset.deleteOnExit();

        File tdbDir = new File(newDataset + "/tdb/");
        assertTrue(tdbDir.mkdir());
        tdbDir.deleteOnExit();

        File tdbFile = new File(newDataset + "/tdb/" + datasetName + "_backup.nq.gz");
        assertTrue(tdbFile.createNewFile());
        tdbFile.deleteOnExit();

        File labelsDir = new File(newDataset + "/labels/");
        assertTrue(labelsDir.mkdir());
        labelsDir.deleteOnExit();

        LabelsStore mockRocksDbLabelStore = mock(LabelsStore.class);
        when(mockRocksDbLabelStore.getTransactional()).thenReturn(DatasetGraphFactory.createTxnMem());


        DatasetGraphABAC dsgABAC = ABAC.authzDataset(DatasetGraphFactory.createTxnMem(),
                null,
                mockRocksDbLabelStore,
                null,
                null);
        DataAccessPoint dap = new DataAccessPoint(datasetName, DataService.newBuilder().dataset(dsgABAC).build());

        when(mockRegistry.get(datasetName)).thenReturn(dap);
        when(mockRegistry.accessPoints()).thenReturn(List.of(dap));

        // when
        ObjectNode result = OBJECT_MAPPER.createObjectNode();
        cut.restoreDatasets(restoreID, result);

        // then
        assertTrue(result.has("restorePath"));
        assertTrue(result.has("success"));
        assertTrue(result.get("success").asBoolean());
        assertTrue(result.has(datasetName));

        JsonNode dataset = result.get(datasetName);
        assertTrue(dataset.has("dataset-name"));
        assertEquals(datasetName, dataset.get("dataset-name").asText());

        assertTrue(dataset.has("tdb"));
        JsonNode tdb = dataset.get("tdb");
        assertTrue(tdb.has("success"));
        assertTrue(tdb.get("success").asBoolean());

        assertTrue(dataset.has("labels"));
        JsonNode labels = dataset.get("labels");
        assertTrue(labels.has("success"));
        assertTrue(labels.get("success").asBoolean());

        assertTrue(result.has("backup-success"));
        JsonNode backupSuccess = result.get("backup-success");
        assertTrue(backupSuccess.has(datasetName));
        JsonNode backupSuccessDatasetName = backupSuccess.get(datasetName);
        assertTrue(backupSuccessDatasetName.has("tdb-success"));
        assertEquals("true", backupSuccessDatasetName.get("tdb-success").asText());
        assertTrue(backupSuccessDatasetName.has("labels-success"));
        assertEquals("true", backupSuccessDatasetName.get("labels-success").asText());

        assertEquals(1, DatasetBackupService_Test.getCallCount(RESTORE_TDB));
        assertEquals(1, DatasetBackupService_Test.getCallCount(RESTORE_LABELS));
    }

    @Test
    @DisplayName("Restore datasets with ABAC and RocksDB labels without passing the backupID to the restore method")
    public void test_restoreDatasets_abac_rocksDB_no_arg() throws Exception {
        // given
        String restoreID = "1";
        File newDir = new File(baseDir.toString() + "/" + restoreID);
        assertTrue(newDir.mkdir());
        newDir.deleteOnExit();

        String datasetName = "dataset-name";
        File newDataset = new File(newDir + "/" + datasetName);
        assertTrue(newDataset.mkdir());
        newDataset.deleteOnExit();

        File tdbDir = new File(newDataset + "/tdb/");
        assertTrue(tdbDir.mkdir());
        tdbDir.deleteOnExit();

        File tdbFile = new File(newDataset + "/tdb/" + datasetName + "_backup.nq.gz");
        assertTrue(tdbFile.createNewFile());
        tdbFile.deleteOnExit();

        File labelsDir = new File(newDataset + "/labels/");
        assertTrue(labelsDir.mkdir());
        labelsDir.deleteOnExit();

        LabelsStore mockRocksDbLabelStore = mock(LabelsStore.class);
        when(mockRocksDbLabelStore.getTransactional()).thenReturn(DatasetGraphFactory.createTxnMem());


        DatasetGraphABAC dsgABAC = ABAC.authzDataset(DatasetGraphFactory.createTxnMem(),
                null,
                mockRocksDbLabelStore,
                null,
                null);

        DataAccessPoint dap = new DataAccessPoint("dataset-name", DataService.newBuilder().dataset(dsgABAC).build());
        when(mockRegistry.accessPoints()).thenReturn(List.of(dap));
        when(mockRegistry.get("dataset-name")).thenReturn(dap);

        // when
        ObjectNode result = OBJECT_MAPPER.createObjectNode();
        cut.restoreDatasets("", result);

        // then
        assertTrue(result.has("restorePath"));
        assertTrue(result.has("success"));
        assertTrue(result.get("success").asBoolean());
        assertTrue(result.has(datasetName));
        JsonNode dataset = result.get(datasetName);
        assertTrue(dataset.has("dataset-name"));
        assertEquals(datasetName, dataset.get("dataset-name").asText());

        assertTrue(dataset.has("tdb"));
        JsonNode tdb = dataset.get("tdb");
        assertTrue(tdb.has("success"));
        assertTrue(tdb.get("success").asBoolean());

        assertTrue(dataset.has("labels"));
        JsonNode labels = dataset.get("labels");
        assertTrue(labels.has("success"));
        assertTrue(labels.get("success").asBoolean());

        assertTrue(result.has("backup-success"));
        JsonNode backupSuccess = result.get("backup-success");
        assertTrue(backupSuccess.has(datasetName));
        JsonNode backupSuccessDatasetName = backupSuccess.get(datasetName);
        assertTrue(backupSuccessDatasetName.has("tdb-success"));
        assertEquals("true", backupSuccessDatasetName.get("tdb-success").asText());
        assertTrue(backupSuccessDatasetName.has("labels-success"));
        assertEquals("true", backupSuccessDatasetName.get("labels-success").asText());

        assertEquals(1, DatasetBackupService_Test.getCallCount(RESTORE_TDB));
        assertEquals(1, DatasetBackupService_Test.getCallCount(RESTORE_LABELS));
    }

    @Test
    @DisplayName("Restore datasets with ABAC and RocksDB labels without passing the backupID to the restore method (multiple entries)")
    public void test_backupRestoreDatasets_abac_rocksDB_no_arg_multiple_entries() throws Exception {
        // given
        File altDir = new File(baseDir + "/1");
        assertTrue(altDir.mkdir());
        altDir.deleteOnExit();

        File altZip = new File(baseDir + "/2.zip");
        assertTrue(altZip.createNewFile());
        altZip.deleteOnExit();

        String restoreID = "3";
        File newDir = new File(baseDir + "/" + restoreID);
        assertTrue(newDir.mkdir());
        newDir.deleteOnExit();

        String datasetName = "dataset-name";
        File newDataset = new File(newDir + "/" + datasetName);
        assertTrue(newDataset.mkdir());
        newDataset.deleteOnExit();

        String secondDatasetName = "second-dataset-name";
        File newSecondDataset = new File(newDir + "/" + secondDatasetName);
        assertTrue(newSecondDataset.mkdir());
        newSecondDataset.deleteOnExit();

        File tdbDir = new File(newDataset + "/tdb/");
        assertTrue(tdbDir.mkdir());
        tdbDir.deleteOnExit();

        File secondTdbDir = new File(newSecondDataset + "/tdb/");
        assertTrue(secondTdbDir.mkdir());
        secondTdbDir.deleteOnExit();

        File tdbFile = new File(newDataset + "/tdb/" + datasetName + "_backup.nq.gz");
        assertTrue(tdbFile.createNewFile());
        tdbFile.deleteOnExit();

        File secondTdbFile = new File(newSecondDataset + "/tdb/" + secondDatasetName + "_backup.nq.gz");
        assertTrue(secondTdbFile.createNewFile());
        secondTdbFile.deleteOnExit();

        File labelsDir = new File(newDataset + "/labels/");
        assertTrue(labelsDir.mkdir());
        labelsDir.deleteOnExit();

        File secondLabelsDir = new File(newSecondDataset + "/labels/");
        assertTrue(secondLabelsDir.mkdir());
        secondLabelsDir.deleteOnExit();

        LabelsStore mockRocksDbLabelStore = mock(LabelsStore.class);
        when(mockRocksDbLabelStore.getTransactional()).thenReturn(DatasetGraphFactory.createTxnMem());


        DatasetGraphABAC dsgABAC = ABAC.authzDataset(DatasetGraphFactory.createTxnMem(),
                null,
                mockRocksDbLabelStore,
                null,
                null);

        DataAccessPoint dap = new DataAccessPoint("dataset-name", DataService.newBuilder().dataset(dsgABAC).build());
        DataAccessPoint dap2 = new DataAccessPoint("second-dataset-name", DataService.newBuilder().dataset(dsgABAC).build());

        when(mockRegistry.accessPoints()).thenReturn(List.of(dap, dap2));
        when(mockRegistry.get("dataset-name")).thenReturn(dap);
        when(mockRegistry.get("second-dataset-name")).thenReturn(dap2);

        ObjectNode result = OBJECT_MAPPER.createObjectNode();
        cut.restoreDatasets("", result);

        // then
        assertTrue(result.has("restorePath"));
        assertTrue(result.has("success"));
        assertTrue(result.get("success").asBoolean());
        assertTrue(result.has(datasetName));
        JsonNode dataset = result.get(datasetName);
        assertTrue(dataset.has("dataset-name"));
        assertEquals(datasetName, dataset.get("dataset-name").asText());

        assertTrue(dataset.has("tdb"));
        JsonNode tdb = dataset.get("tdb");
        assertTrue(tdb.has("success"));
        assertTrue(tdb.get("success").asBoolean());

        assertTrue(dataset.has("labels"));
        JsonNode labels = dataset.get("labels");
        assertTrue(labels.has("success"));
        assertTrue(labels.get("success").asBoolean());

        assertTrue(result.has("backup-success"));
        JsonNode backupSuccess = result.get("backup-success");
        assertTrue(backupSuccess.has("dataset-name"));
        JsonNode datasetNameNode = backupSuccess.get("dataset-name");
        assertTrue(datasetNameNode.has("tdb-success"));
        assertEquals("true", datasetNameNode.get("tdb-success").asText());
        assertTrue(datasetNameNode.has("labels-success"));
        assertEquals("true", datasetNameNode.get("labels-success").asText());

        assertEquals(2, DatasetBackupService_Test.getCallCount(RESTORE_TDB));
        assertEquals(2, DatasetBackupService_Test.getCallCount(RESTORE_LABELS));
    }

    @Test
    @DisplayName("Restore datasets with ABAC and RocksDB labels (multiple entries)")
    public void test_restoreDatasets_abac_rocksDB_multiple_entries() throws Exception {
        // given

        // This only needs to be a directory (no contents required)
        File altDir = new File(baseDir + "/1");
        assertTrue(altDir.mkdir());
        altDir.deleteOnExit();

        // This only needs to be a zip file (no contents required)
        File altZip = new File(baseDir + "/2.zip");
        assertTrue(altZip.createNewFile());
        altZip.deleteOnExit();

        String restoreID = "3";
        File newDir = new File(baseDir + "/" + restoreID);
        assertTrue(newDir.mkdir());
        newDir.deleteOnExit();

        String datasetName = "dataset-name";
        File newDataset = new File(newDir + "/" + datasetName);
        assertTrue(newDataset.mkdir());
        newDataset.deleteOnExit();

        File tdbDir = new File(newDataset + "/tdb/");
        assertTrue(tdbDir.mkdir());
        tdbDir.deleteOnExit();

        File tdbFile = new File(newDataset + "/tdb/" + datasetName + "_backup.nq.gz");
        assertTrue(tdbFile.createNewFile());
        tdbFile.deleteOnExit();

        File labelsDir = new File(newDataset + "/labels/");
        assertTrue(labelsDir.mkdir());
        labelsDir.deleteOnExit();

        LabelsStore mockRocksDbLabelStore = mock(LabelsStore.class);
        when(mockRocksDbLabelStore.getTransactional()).thenReturn(DatasetGraphFactory.createTxnMem());


        DatasetGraphABAC dsgABAC = ABAC.authzDataset(DatasetGraphFactory.createTxnMem(),
                null,
                mockRocksDbLabelStore,
                null,
                null);

        DataAccessPoint dap = new DataAccessPoint("dataset-name", DataService.newBuilder().dataset(dsgABAC).build());

        when(mockRegistry.get("dataset-name")).thenReturn(dap);
        when(mockRegistry.accessPoints()).thenReturn(List.of(dap));

        // when
        ObjectNode result = OBJECT_MAPPER.createObjectNode();
        cut.restoreDatasets(restoreID, result);

        // then
        assertTrue(result.has("restorePath"));
        assertTrue(result.has("success"));
        assertTrue(result.get("success").asBoolean());

        assertTrue(result.has(datasetName));
        JsonNode dataset = result.get(datasetName);
        assertTrue(dataset.has("dataset-name"));
        assertEquals(datasetName, dataset.get("dataset-name").asText());

        assertTrue(dataset.has("tdb"));
        JsonNode tdb = dataset.get("tdb");
        assertTrue(tdb.has("success"));
        assertTrue(tdb.get("success").asBoolean());

        assertTrue(dataset.has("labels"));
        JsonNode labels = dataset.get("labels");
        assertTrue(labels.has("success"));
        assertTrue(labels.get("success").asBoolean());

        assertTrue(result.has("backup-success"));
        JsonNode backupSuccess = result.get("backup-success");
        assertTrue(backupSuccess.has(datasetName));
        JsonNode backupSuccessDatasetName = backupSuccess.get(datasetName);
        assertTrue(backupSuccessDatasetName.has("tdb-success"));
        assertEquals("true", backupSuccessDatasetName.get("tdb-success").asText());
        assertTrue(backupSuccessDatasetName.has("labels-success"));
        assertEquals("true", backupSuccessDatasetName.get("labels-success").asText());

        assertEquals(1, DatasetBackupService_Test.getCallCount(RESTORE_TDB));
        assertEquals(1, DatasetBackupService_Test.getCallCount(RESTORE_LABELS));
    }

    @Test
    @DisplayName("Restore datasets when the dataset is not ABAC DSG")
    public void test_restoreDatasets_not_abac_dsg() throws Exception {
        // given
        String restoreID = "1";
        File newDir = new File(baseDir.toString() + "/" + restoreID);
        assertTrue(newDir.mkdir());
        newDir.deleteOnExit();

        String datasetName = "dataset-name";
        File newDataset = new File(newDir + "/" + datasetName);
        assertTrue(newDataset.mkdir());
        newDataset.deleteOnExit();

        File tdbDir = new File(newDataset + "/tdb/");
        assertTrue(tdbDir.mkdir());
        tdbDir.deleteOnExit();

        File tdbFile = new File(newDataset + "/tdb/" + datasetName + "_backup.nq.gz");
        assertTrue(tdbFile.createNewFile());
        tdbFile.deleteOnExit();

        DataAccessPoint dap = new DataAccessPoint("dataset-name", DataService.newBuilder().dataset(DatasetGraphFactory.createTxnMem()).build());

        when(mockRegistry.get("dataset-name")).thenReturn(dap);
        when(mockRegistry.accessPoints()).thenReturn(List.of(dap));

        // when
        ObjectNode result = OBJECT_MAPPER.createObjectNode();
        cut.restoreDatasets(restoreID, result);

        // then
        assertTrue(result.has("restorePath"));
        assertTrue(result.has("success"));
        assertTrue(result.get("success").asBoolean());

        assertTrue(result.has(datasetName));
        JsonNode dataset = result.get(datasetName);
        assertTrue(dataset.has("dataset-name"));
        assertEquals(datasetName, dataset.get("dataset-name").asText());

        assertTrue(dataset.has("tdb"));
        JsonNode tdb = dataset.get("tdb");
        assertTrue(tdb.has("success"));
        assertTrue(tdb.get("success").asBoolean());

        assertTrue(dataset.has("labels"));
        JsonNode labels = dataset.get("labels");
        assertTrue(labels.has("success"));
        assertFalse(labels.get("success").asBoolean());
        assertTrue(labels.has("reason"));
        assertTrue(labels.get("reason").isTextual());
        assertTrue(labels.get("reason").asText().startsWith("Restore path not found:"));

        assertTrue(result.has("backup-success"));
        JsonNode backupSuccess = result.get("backup-success");
        assertTrue(backupSuccess.has(datasetName));
        JsonNode backupSuccessDatasetName = backupSuccess.get(datasetName);
        assertTrue(backupSuccessDatasetName.has("tdb-success"));
        assertEquals("true", backupSuccessDatasetName.get("tdb-success").asText());
        assertTrue(backupSuccessDatasetName.has("labels-success"));
        assertEquals("true", backupSuccessDatasetName.get("labels-success").asText());

        assertEquals(1, DatasetBackupService_Test.getCallCount(RESTORE_TDB));
        assertEquals(0, DatasetBackupService_Test.getCallCount(RESTORE_LABELS));
    }

    @Test
    @DisplayName("Restore datasets without ABAC DSG without passing the backupID to the restore method")
    public void test_restoreDatasets_not_abac_dsg_no_arg() throws Exception {
        // given
        String restoreID = "1";
        File newDir = new File(baseDir.toString() + "/" + restoreID);
        assertTrue(newDir.mkdir());
        newDir.deleteOnExit();

        String datasetName = "dataset-name";
        File newDataset = new File(newDir + "/" + datasetName);
        assertTrue(newDataset.mkdir());
        newDataset.deleteOnExit();

        File tdbDir = new File(newDataset + "/tdb/");
        assertTrue(tdbDir.mkdir());
        tdbDir.deleteOnExit();

        File tdbFile = new File(newDataset + "/tdb/" + datasetName + "_backup.nq.gz");
        assertTrue(tdbFile.createNewFile());
        tdbFile.deleteOnExit();

        DataAccessPoint dap = new DataAccessPoint("dataset-name", DataService.newBuilder().dataset(DatasetGraphFactory.createTxnMem()).build());

        when(mockRegistry.get("dataset-name")).thenReturn(dap);
        when(mockRegistry.accessPoints()).thenReturn(List.of(dap));

        // when
        ObjectNode result = OBJECT_MAPPER.createObjectNode();
        cut.restoreDatasets("", result);

        // then
        assertTrue(result.has("restorePath"));
        assertTrue(result.has("success"));
        assertTrue(result.get("success").asBoolean());

        assertTrue(result.has(datasetName));
        JsonNode dataset = result.get(datasetName);
        assertTrue(dataset.has("dataset-name"));
        assertEquals(datasetName, dataset.get("dataset-name").asText());

        assertTrue(dataset.has("tdb"));
        JsonNode tdb = dataset.get("tdb");
        assertTrue(tdb.has("success"));
        assertTrue(tdb.get("success").asBoolean());

        assertTrue(dataset.has("labels"));
        JsonNode labels = dataset.get("labels");
        assertTrue(labels.has("success"));
        assertFalse(labels.get("success").asBoolean());
        assertTrue(labels.has("reason"));
        assertTrue(labels.get("reason").isTextual());
        assertTrue(labels.get("reason").asText().startsWith("Restore path not found:"));

        assertTrue(result.has("backup-success"));
        JsonNode backupSuccess = result.get("backup-success");
        assertTrue(backupSuccess.has(datasetName));
        JsonNode backupSuccessDatasetName = backupSuccess.get(datasetName);
        assertTrue(backupSuccessDatasetName.has("tdb-success"));
        assertEquals("true", backupSuccessDatasetName.get("tdb-success").asText());
        assertTrue(backupSuccessDatasetName.has("labels-success"));
        assertEquals("true", backupSuccessDatasetName.get("labels-success").asText());

        assertEquals(1, DatasetBackupService_Test.getCallCount(RESTORE_TDB));
        assertEquals(0, DatasetBackupService_Test.getCallCount(RESTORE_LABELS));
    }

    @Test
    @DisplayName("Restore datasets without ABAC DSG without passing the backupID to the restore method (multiple entries)")
    public void test_restoreDatasets_not_abac_dsg_no_arg_multiple_entries() throws Exception {
        // given
        File altDir = new File(baseDir + "/1");
        assertTrue(altDir.mkdir());
        altDir.deleteOnExit();

        File altDir2 = new File(baseDir + "/2");
        assertTrue(altDir2.mkdir());
        altDir2.deleteOnExit();

        File altDir3 = new File(baseDir + "/3");
        assertTrue(altDir3.mkdir());
        altDir3.deleteOnExit();

        String restoreID = "4";
        File newDir = new File(baseDir + "/" + restoreID);
        assertTrue(newDir.mkdir());
        newDir.deleteOnExit();

        String datasetName = "dataset-name";
        File newDataset = new File(newDir + "/" + datasetName);
        assertTrue(newDataset.mkdir());
        newDataset.deleteOnExit();

        File tdbDir = new File(newDataset + "/tdb/");
        assertTrue(tdbDir.mkdir());
        tdbDir.deleteOnExit();

        File tdbFile = new File(newDataset + "/tdb/" + datasetName + "_backup.nq.gz");
        assertTrue(tdbFile.createNewFile());
        tdbFile.deleteOnExit();

        DataAccessPoint dap = new DataAccessPoint("dataset-name", DataService.newBuilder().dataset(DatasetGraphFactory.createTxnMem()).build());

        when(mockRegistry.get("dataset-name")).thenReturn(dap);
        when(mockRegistry.accessPoints()).thenReturn(List.of(dap));

        // when
        ObjectNode result = OBJECT_MAPPER.createObjectNode();
        cut.restoreDatasets("", result);

        // then
        assertTrue(result.has("restorePath"));
        assertTrue(result.has("success"));
        assertTrue(result.get("success").asBoolean());

        assertTrue(result.has(datasetName));
        JsonNode dataset = result.get(datasetName);
        assertTrue(dataset.has("dataset-name"));
        assertEquals(datasetName, dataset.get("dataset-name").asText());

        assertTrue(dataset.has("tdb"));
        JsonNode tdb = dataset.get("tdb");
        assertTrue(tdb.has("success"));
        assertTrue(tdb.get("success").asBoolean());

        assertTrue(dataset.has("labels"));
        JsonNode labels = dataset.get("labels");
        assertTrue(labels.has("success"));
        assertFalse(labels.get("success").asBoolean());
        assertTrue(labels.has("reason"));
        assertTrue(labels.get("reason").isTextual());
        assertTrue(labels.get("reason").asText().startsWith("Restore path not found:"));

        assertTrue(result.has("backup-success"));
        JsonNode backupSuccess = result.get("backup-success");
        assertTrue(backupSuccess.has(datasetName));
        JsonNode backupSuccessDatasetName = backupSuccess.get(datasetName);
        assertTrue(backupSuccessDatasetName.has("tdb-success"));
        assertEquals("true", backupSuccessDatasetName.get("tdb-success").asText());
        assertTrue(backupSuccessDatasetName.has("labels-success"));
        assertEquals("true", backupSuccessDatasetName.get("labels-success").asText());

        assertEquals(1, DatasetBackupService_Test.getCallCount(RESTORE_TDB));
        assertEquals(0, DatasetBackupService_Test.getCallCount(RESTORE_LABELS));
    }

    @Test
    @DisplayName("Restore datasets when an exception occurs during restore process")
    public void test_restoreDatasets_exception() throws Exception {
        // given
        String restoreID = "1";
        File newDir = new File(baseDir.toString() + "/" + restoreID);
        assertTrue(newDir.mkdir());
        newDir.deleteOnExit();

        String datasetName = "dataset-name";
        File newDataset = new File(newDir + "/" + datasetName);
        assertTrue(newDataset.mkdir());
        newDataset.deleteOnExit();

        File tdbDir = new File(newDataset + "/tdb/");
        assertTrue(tdbDir.mkdir());
        tdbDir.deleteOnExit();

        File tdbFile = new File(newDataset + "/tdb/" + datasetName + "_backup.nq.gz");
        assertTrue(tdbFile.createNewFile());
        tdbFile.deleteOnExit();

        File labelsDir = new File(newDataset + "/labels/");
        assertTrue(labelsDir.mkdir());
        labelsDir.deleteOnExit();

        LabelsStore mockRocksDbLabelStore = mock(LabelsStore.class);
        when(mockRocksDbLabelStore.getTransactional()).thenReturn(DatasetGraphFactory.createTxnMem());

        DataAccessPoint dap = new DataAccessPoint("dataset-name", DataService.newBuilder().build());

        when(mockRegistry.get("dataset-name")).thenReturn(dap);
        when(mockRegistry.accessPoints()).thenReturn(List.of(dap));

        DatasetBackupService_Test.setupExceptionForMethod(RESTORE_TDB, "Failure");
        DatasetBackupService_Test.setupExceptionForMethod(RESTORE_LABELS, "Failure");

        // when
        ObjectNode result = OBJECT_MAPPER.createObjectNode();
        cut.restoreDatasets(restoreID, result);

        // then
        assertTrue(result.has("restorePath"));
        assertTrue(result.has("success"));
        assertTrue(result.get("success").asBoolean());

        assertTrue(result.has(datasetName));
        JsonNode dataset = result.get(datasetName);
        assertTrue(dataset.has("dataset-name"));
        assertEquals(datasetName, dataset.get("dataset-name").asText());

        assertTrue(result.has("backup-success"));
        JsonNode backupSuccess = result.get("backup-success");
        assertTrue(backupSuccess.has(datasetName));
        JsonNode backupSuccessDatasetName = backupSuccess.get(datasetName);
        assertTrue(backupSuccessDatasetName.has("tdb-success"));
        assertEquals("true", backupSuccessDatasetName.get("tdb-success").asText());
        assertTrue(backupSuccessDatasetName.has("labels-success"));
        assertEquals("true", backupSuccessDatasetName.get("labels-success").asText());

        // NB - The restore is wrapped in a write transaction on the dataset, and this data access point has no
        //      dataset at all, so it fails before any restore method is reached
        assertEquals(0, DatasetBackupService_Test.getCallCount(RESTORE_TDB));
        assertEquals(0, DatasetBackupService_Test.getCallCount(RESTORE_LABELS));
    }

    @Test
    @DisplayName("Restore datasets when DataAccessPoint is invalid")
    public void test_restoreDatasets_invalidDataAccessPoint() throws Exception {
        // given
        String restoreID = "1";
        File newDir = new File(baseDir.toString() + "/" + restoreID);
        assertTrue(newDir.mkdir());
        newDir.deleteOnExit();

        String datasetName = "dataset-name";
        File newDataset = new File(newDir + "/" + datasetName);
        assertTrue(newDataset.mkdir());
        newDataset.deleteOnExit();

        File tdbDir = new File(newDataset + "/tdb/");
        assertTrue(tdbDir.mkdir());
        tdbDir.deleteOnExit();

        File tdbFile = new File(newDataset + "/tdb/" + datasetName + "_backup.nq.gz");
        assertTrue(tdbFile.createNewFile());
        tdbFile.deleteOnExit();

        File labelsDir = new File(newDataset + "/labels/");
        assertTrue(labelsDir.mkdir());
        labelsDir.deleteOnExit();

        DataAccessPoint mockDAP = mock(DataAccessPoint.class);

        when(mockRegistry.get("dataset-name")).thenReturn(mockDAP);
        when(mockRegistry.accessPoints()).thenReturn(List.of(mockDAP));

        DatasetBackupService_Test.setupExceptionForMethod(RESTORE_TDB, "Failure");
        DatasetBackupService_Test.setupExceptionForMethod(RESTORE_LABELS, "Failure");

        // when
        ObjectNode result = OBJECT_MAPPER.createObjectNode();
        cut.restoreDatasets(restoreID, result);

        // then
        assertTrue(result.has("restorePath"));
        assertTrue(result.has("success"));
        assertFalse(result.get("success").asBoolean());

        assertTrue(result.has(datasetName));
        JsonNode dataset = result.get(datasetName);
        assertTrue(dataset.has("dataset-name"));
        assertEquals(datasetName, dataset.get("dataset-name").asText());

        assertTrue(result.has("backup-success"));
        assertEquals("false", result.get("backup-success").asText());

        assertEquals(0, DatasetBackupService_Test.getCallCount(RESTORE_TDB));
        assertEquals(0, DatasetBackupService_Test.getCallCount(RESTORE_LABELS));
    }

    @Test
    @DisplayName("Restore datasets when DataAccessPoint has no direct match")
    public void test_restoreDatasets_noDataAccessPointMatch() throws Exception {
        // given
        String restoreID = "1";
        File newDir = new File(baseDir.toString() + "/" + restoreID);
        assertTrue(newDir.mkdir());
        newDir.deleteOnExit();

        String datasetName = "dataset-name";
        File newDataset = new File(newDir + "/" + datasetName);
        assertTrue(newDataset.mkdir());
        newDataset.deleteOnExit();

        File tdbDir = new File(newDataset + "/tdb/");
        assertTrue(tdbDir.mkdir());
        tdbDir.deleteOnExit();

        File tdbFile = new File(newDataset + "/tdb/" + datasetName + "_backup.nq.gz");
        assertTrue(tdbFile.createNewFile());
        tdbFile.deleteOnExit();

        File labelsDir = new File(newDataset + "/labels/");
        assertTrue(labelsDir.mkdir());
        labelsDir.deleteOnExit();

        DataAccessPoint mockDAP = mock(DataAccessPoint.class);
        when(mockDAP.getName()).thenReturn("nothingThatMatches");

        when(mockRegistry.get("dataset-name")).thenReturn(null);
        when(mockRegistry.accessPoints()).thenReturn(List.of(mockDAP));


        DatasetBackupService_Test.setupExceptionForMethod(RESTORE_TDB, "Failure");
        DatasetBackupService_Test.setupExceptionForMethod(RESTORE_LABELS, "Failure");

        // when
        ObjectNode result = OBJECT_MAPPER.createObjectNode();
        cut.restoreDatasets(restoreID, result);

        // then
        assertTrue(result.has("restorePath"));
        assertTrue(result.has("success"));
        assertFalse(result.get("success").asBoolean());

        assertTrue(result.has(datasetName));
        JsonNode dataset = result.get(datasetName);
        assertTrue(dataset.has("dataset-name"));
        assertEquals(datasetName, dataset.get("dataset-name").asText());

        assertTrue(result.has("backup-success"));
        assertEquals("false", result.get("backup-success").asText());

        assertEquals(0, DatasetBackupService_Test.getCallCount(RESTORE_TDB));
        assertEquals(0, DatasetBackupService_Test.getCallCount(RESTORE_LABELS));
    }

    @Test
    @DisplayName("Restore rejects a managed dataset when another maintenance operation is already active")
    public void test_restoreDatasets_rejects_when_managed_dataset_under_maintenance() throws Exception {
        // given
        String restoreID = "1";
        String datasetName = "dataset-name";
        File newDir = new File(baseDir.toString() + "/" + restoreID);
        assertTrue(newDir.mkdir());
        newDir.deleteOnExit();

        File newDataset = new File(newDir + "/" + datasetName);
        assertTrue(newDataset.mkdir());
        newDataset.deleteOnExit();

        File tdbDir = new File(newDataset + "/tdb/");
        assertTrue(tdbDir.mkdir());
        tdbDir.deleteOnExit();

        File tdbFile = new File(newDataset + "/tdb/" + datasetName + "_backup.nq.gz");
        assertTrue(tdbFile.createNewFile());
        tdbFile.deleteOnExit();

        DatasetGraphSwitchable managedDataset = createPersistentSwitchableDataset();
        DataAccessPoint dap = new DataAccessPoint(datasetName, DataService.newBuilder().dataset(managedDataset).build());
        when(mockRegistry.get(datasetName)).thenReturn(dap);
        when(mockRegistry.accessPoints()).thenReturn(List.of(dap));
        Optional<DatasetMaintenanceRegistry.MaintenanceHandle> maintenance =
                DatasetMaintenanceRegistry.begin(managedDataset, datasetName,
                                                 DatasetMaintenanceRegistry.MaintenanceOperation.BACKUP);
        assertTrue(maintenance.isPresent());

        try {
            // when
            ObjectNode result = OBJECT_MAPPER.createObjectNode();
            cut.restoreDatasets(restoreID, result);

            // then
            assertTrue(result.has("success"));
            assertFalse(result.get("success").asBoolean());
            assertTrue(result.has(datasetName));
            JsonNode dataset = result.get(datasetName);
            assertEquals(datasetName, dataset.get("dataset-name").asText());
            assertTrue(dataset.has("success"));
            assertFalse(dataset.get("success").asBoolean());
            assertTrue(dataset.get("reason").asText().contains("Another maintenance operation is already in progress"));
            assertTrue(result.has("backup-success"));
            assertEquals("false", result.get("backup-success").asText());
            assertEquals(0, DatasetBackupService_Test.getCallCount(RESTORE_TDB));
            assertEquals(0, DatasetBackupService_Test.getCallCount(RESTORE_LABELS));
        } finally {
            DatasetMaintenanceRegistry.end(maintenance.get());
        }
    }


    @Test
    @DisplayName("Restore datasets with ABAC DSG but not RocksDB")
    public void test_restoreDatasets_abac_dsg_not_rocksdb() throws Exception {
        // given
        String restoreID = "1";
        File newDir = new File(baseDir.toString() + "/" + restoreID);
        assertTrue(newDir.mkdir());
        newDir.deleteOnExit();

        String datasetName = "dataset-name";
        File newDataset = new File(newDir + "/" + datasetName);
        assertTrue(newDataset.mkdir());
        newDataset.deleteOnExit();

        File tdbDir = new File(newDataset + "/tdb/");
        assertTrue(tdbDir.mkdir());
        tdbDir.deleteOnExit();

        File tdbFile = new File(newDataset + "/tdb/" + datasetName + "_backup.nq.gz");
        assertTrue(tdbFile.createNewFile());
        tdbFile.deleteOnExit();

        DatasetGraphABAC dsgABAC = ABAC.authzDataset(DatasetGraphFactory.createTxnMem(),
                null,
                LabelsStoreMem.create(),
                null,
                null);

        DataAccessPoint dap = new DataAccessPoint("dataset-name", DataService.newBuilder().dataset(dsgABAC).build());

        when(mockRegistry.get("dataset-name")).thenReturn(dap);
        when(mockRegistry.accessPoints()).thenReturn(List.of(dap));

        // when
        ObjectNode result = OBJECT_MAPPER.createObjectNode();
        cut.restoreDatasets(restoreID, result);

        // then
        assertTrue(result.has("restorePath"));
        assertTrue(result.has("success"));
        assertTrue(result.get("success").asBoolean());

        assertTrue(result.has(datasetName));
        JsonNode dataset = result.get(datasetName);
        assertTrue(dataset.has("dataset-name"));
        assertEquals(datasetName, dataset.get("dataset-name").asText());

        assertTrue(dataset.has("tdb"));
        JsonNode tdb = dataset.get("tdb");
        assertTrue(tdb.has("success"));
        assertTrue(tdb.get("success").asBoolean());

        assertTrue(dataset.has("labels"));
        JsonNode labels = dataset.get("labels");
        assertTrue(labels.has("success"));
        assertFalse(labels.get("success").asBoolean());
        assertTrue(labels.has("reason"));
        assertTrue(labels.get("reason").isTextual());
        assertTrue(labels.get("reason").asText().startsWith("Restore path not found:"));

        assertTrue(result.has("backup-success"));
        JsonNode backupSuccess = result.get("backup-success");
        assertTrue(backupSuccess.has(datasetName));
        JsonNode backupSuccessDatasetName = backupSuccess.get(datasetName);
        assertTrue(backupSuccessDatasetName.has("tdb-success"));
        assertEquals("true", backupSuccessDatasetName.get("tdb-success").asText());
        assertTrue(backupSuccessDatasetName.has("labels-success"));
        assertEquals("true", backupSuccessDatasetName.get("labels-success").asText());

        assertEquals(1, DatasetBackupService_Test.getCallCount(RESTORE_TDB));
        assertEquals(0, DatasetBackupService_Test.getCallCount(RESTORE_LABELS));
    }

    @Test
    @DisplayName("Restore datasets with ABAC but not RocksDB without passing the backupID to the restore method")
    public void test_restoreDatasets_abac_dsg_not_rocksdb_no_arg() throws Exception {
        // given
        String restoreID = "1";
        File newDir = new File(baseDir.toString() + "/" + restoreID);
        assertTrue(newDir.mkdir());
        newDir.deleteOnExit();

        String datasetName = "dataset-name";
        File newDataset = new File(newDir + "/" + datasetName);
        assertTrue(newDataset.mkdir());
        newDataset.deleteOnExit();

        File tdbDir = new File(newDataset + "/tdb/");
        assertTrue(tdbDir.mkdir());
        tdbDir.deleteOnExit();

        File tdbFile = new File(newDataset + "/tdb/" + datasetName + "_backup.nq.gz");
        assertTrue(tdbFile.createNewFile());
        tdbFile.deleteOnExit();

        DatasetGraphABAC dsgABAC = ABAC.authzDataset(DatasetGraphFactory.createTxnMem(),
                null,
                LabelsStoreMem.create(),
                null,
                null);

        DataAccessPoint dap = new DataAccessPoint("dataset-name", DataService.newBuilder().dataset(dsgABAC).build());

        when(mockRegistry.get("dataset-name")).thenReturn(dap);
        when(mockRegistry.accessPoints()).thenReturn(List.of(dap));

        // when
        ObjectNode result = OBJECT_MAPPER.createObjectNode();
        cut.restoreDatasets("", result);

        // then
        assertTrue(result.has("restorePath"));
        assertTrue(result.has("success"));
        assertTrue(result.get("success").asBoolean());

        assertTrue(result.has(datasetName));
        JsonNode dataset = result.get(datasetName);
        assertTrue(dataset.has("dataset-name"));
        assertEquals(datasetName, dataset.get("dataset-name").asText());

        assertTrue(dataset.has("tdb"));
        JsonNode tdb = dataset.get("tdb");
        assertTrue(tdb.has("success"));
        assertTrue(tdb.get("success").asBoolean());

        assertTrue(dataset.has("labels"));
        JsonNode labels = dataset.get("labels");
        assertTrue(labels.has("success"));
        assertFalse(labels.get("success").asBoolean());
        assertTrue(labels.has("reason"));
        assertTrue(labels.get("reason").isTextual());
        assertTrue(labels.get("reason").asText().startsWith("Restore path not found:"));

        assertTrue(result.has("backup-success"));
        JsonNode backupSuccess = result.get("backup-success");
        assertTrue(backupSuccess.has(datasetName));
        JsonNode backupSuccessDatasetName = backupSuccess.get(datasetName);
        assertTrue(backupSuccessDatasetName.has("tdb-success"));
        assertEquals("true", backupSuccessDatasetName.get("tdb-success").asText());
        assertTrue(backupSuccessDatasetName.has("labels-success"));
        assertEquals("true", backupSuccessDatasetName.get("labels-success").asText());

        assertEquals(1, DatasetBackupService_Test.getCallCount(RESTORE_TDB));
        assertEquals(0, DatasetBackupService_Test.getCallCount(RESTORE_LABELS));
    }

    @Test
    @DisplayName("Restore datasets with ABAC but not RocksDB without passing the backupID to the restore method (multiple entries)")
    public void test_restoreDatasets_abac_dsg_not_rocksdb_no_arg_multiple_entries() throws Exception {
        // given
        File altDir = new File(baseDir + "/1");
        assertTrue(altDir.mkdir());
        altDir.deleteOnExit();

        File altDir2 = new File(baseDir + "/2");
        assertTrue(altDir2.mkdir());
        altDir2.deleteOnExit();

        String restoreID = "3";
        File newDir = new File(baseDir + "/" + restoreID);
        assertTrue(newDir.mkdir());
        newDir.deleteOnExit();

        String datasetName = "dataset-name";
        File newDataset = new File(newDir + "/" + datasetName);
        assertTrue(newDataset.mkdir());
        newDataset.deleteOnExit();

        File tdbDir = new File(newDataset + "/tdb/");
        assertTrue(tdbDir.mkdir());
        tdbDir.deleteOnExit();

        File tdbFile = new File(newDataset + "/tdb/" + datasetName + "_backup.nq.gz");
        assertTrue(tdbFile.createNewFile());
        tdbFile.deleteOnExit();

        DatasetGraphABAC dsgABAC = ABAC.authzDataset(DatasetGraphFactory.createTxnMem(),
                null,
                LabelsStoreMem.create(),
                null,
                null);

        DataAccessPoint dap = new DataAccessPoint("dataset-name", DataService.newBuilder().dataset(dsgABAC).build());

        when(mockRegistry.get("dataset-name")).thenReturn(dap);
        when(mockRegistry.accessPoints()).thenReturn(List.of(dap));

        // when
        ObjectNode result = OBJECT_MAPPER.createObjectNode();
        cut.restoreDatasets("", result);

        // then
        assertTrue(result.has("restorePath"));
        assertTrue(result.has("success"));
        assertTrue(result.get("success").asBoolean());
        assertTrue(result.has(datasetName));
        JsonNode dataset = result.get(datasetName);
        assertTrue(dataset.has("dataset-name"));
        assertEquals(datasetName, dataset.get("dataset-name").asText());

        assertTrue(dataset.has("tdb"));
        JsonNode tdb = dataset.get("tdb");
        assertTrue(tdb.has("success"));
        assertTrue(tdb.get("success").asBoolean());

        assertTrue(dataset.has("labels"));
        JsonNode labels = dataset.get("labels");
        assertTrue(labels.has("success"));
        assertFalse(labels.get("success").asBoolean());
        assertTrue(labels.has("reason"));
        assertTrue(labels.get("reason").isTextual());
        assertTrue(labels.get("reason").asText().startsWith("Restore path not found:"));

        assertTrue(result.has("backup-success"));
        JsonNode backupSuccess = result.get("backup-success");
        assertTrue(backupSuccess.has(datasetName));
        JsonNode backupSuccessDatasetName = backupSuccess.get(datasetName);
        assertTrue(backupSuccessDatasetName.has("tdb-success"));
        assertEquals("true", backupSuccessDatasetName.get("tdb-success").asText());
        assertTrue(backupSuccessDatasetName.has("labels-success"));
        assertEquals("true", backupSuccessDatasetName.get("labels-success").asText());

        assertEquals(1, DatasetBackupService_Test.getCallCount(RESTORE_TDB));
        assertEquals(0, DatasetBackupService_Test.getCallCount(RESTORE_LABELS));
    }

    @Test
    @DisplayName("Restore datasets with ABAC and RocksDB labels when exceptions occur")
    public void test_restoreDatasets_abac_rocksDB_exceptions() throws Exception {
        // given
        String restoreID = "1";
        File newDir = new File(baseDir.toString() + "/" + restoreID);
        assertTrue(newDir.mkdir());
        newDir.deleteOnExit();

        String datasetName = "dataset-name";
        File newDataset = new File(newDir + "/" + datasetName);
        assertTrue(newDataset.mkdir());
        newDataset.deleteOnExit();

        File tdbDir = new File(newDataset + "/tdb/");
        assertTrue(tdbDir.mkdir());
        tdbDir.deleteOnExit();

        File tdbFile = new File(newDataset + "/tdb/" + datasetName + "_backup.nq.gz");
        assertTrue(tdbFile.createNewFile());
        tdbFile.deleteOnExit();

        File labelsDir = new File(newDataset + "/labels/");
        assertTrue(labelsDir.mkdir());
        labelsDir.deleteOnExit();

        LabelsStore mockRocksDbLabelStore = mock(LabelsStore.class);
        when(mockRocksDbLabelStore.getTransactional()).thenReturn(DatasetGraphFactory.createTxnMem());

        DatasetGraphABAC dsgABAC = ABAC.authzDataset(DatasetGraphFactory.createTxnMem(),
                null,
                mockRocksDbLabelStore,
                null,
                null);

        DataAccessPoint dap = new DataAccessPoint("dataset-name", DataService.newBuilder().dataset(dsgABAC).build());

        when(mockRegistry.get("dataset-name")).thenReturn(dap);
        when(mockRegistry.accessPoints()).thenReturn(List.of(dap));

        DatasetBackupService_Test.setupExceptionForMethod(RESTORE_TDB, "Failure");
        DatasetBackupService_Test.setupExceptionForMethod(RESTORE_LABELS, "Failure");

        // when
        ObjectNode result = OBJECT_MAPPER.createObjectNode();
        cut.restoreDatasets(restoreID, result);

        // then
        assertTrue(result.has("restorePath"));
        assertTrue(result.has("success"));
        assertTrue(result.get("success").asBoolean());

        assertTrue(result.has(datasetName));
        JsonNode dataset = result.get(datasetName);
        assertTrue(dataset.has("dataset-name"));
        assertEquals(datasetName, dataset.get("dataset-name").asText());

        assertTrue(dataset.has("tdb"));
        JsonNode tdb = dataset.get("tdb");
        assertTrue(tdb.has("success"));
        assertFalse(tdb.get("success").asBoolean());

        assertTrue(dataset.has("labels"));
        JsonNode labels = dataset.get("labels");
        assertTrue(labels.has("success"));
        assertFalse(labels.get("success").asBoolean());

        assertTrue(result.has("backup-success"));
        JsonNode backupSuccess = result.get("backup-success");
        assertTrue(backupSuccess.has(datasetName));
        JsonNode backupSuccessDatasetName = backupSuccess.get(datasetName);
        assertTrue(backupSuccessDatasetName.has("tdb-success"));
        assertEquals("true", backupSuccessDatasetName.get("tdb-success").asText());
        assertTrue(backupSuccessDatasetName.has("labels-success"));
        assertEquals("true", backupSuccessDatasetName.get("labels-success").asText());

        assertEquals(1, DatasetBackupService_Test.getCallCount(RESTORE_TDB));
        assertEquals(1, DatasetBackupService_Test.getCallCount(RESTORE_LABELS));
    }

    @Test
    @DisplayName("Restore datasets with ABAC and RocksDB labels when no backup files are found")
    public void test_restoreDatasets_abac_rocksDB_noFiles() throws Exception {
        // given
        String restoreID = "1";
        File newDir = new File(baseDir.toString() + "/" + restoreID);
        assertTrue(newDir.mkdir());
        newDir.deleteOnExit();

        String datasetName = "dataset-name";
        File newDataset = new File(newDir + "/" + datasetName);
        assertTrue(newDataset.mkdir());
        newDataset.deleteOnExit();

        LabelsStore mockRocksDbLabelStore = mock(LabelsStore.class);
        when(mockRocksDbLabelStore.getTransactional()).thenReturn(DatasetGraphFactory.createTxnMem());

        DatasetGraphABAC dsgABAC = ABAC.authzDataset(DatasetGraphFactory.createTxnMem(),
                null,
                mockRocksDbLabelStore,
                null,
                null);

        DataAccessPoint dap = new DataAccessPoint("dataset-name", DataService.newBuilder().dataset(dsgABAC).build());

        when(mockRegistry.get("dataset-name")).thenReturn(dap);
        when(mockRegistry.accessPoints()).thenReturn(List.of(dap));

        // when
        ObjectNode result = OBJECT_MAPPER.createObjectNode();
        cut.restoreDatasets(restoreID, result);

        // then
        assertTrue(result.has("restorePath"));
        assertTrue(result.has("success"));
        assertTrue(result.get("success").asBoolean());

        assertTrue(result.has(datasetName));
        JsonNode dataset = result.get(datasetName);
        assertTrue(dataset.has("dataset-name"));
        assertEquals(datasetName, dataset.get("dataset-name").asText());

        assertTrue(dataset.has("tdb"));
        JsonNode tdb = dataset.get("tdb");
        assertTrue(tdb.has("success"));
        assertFalse(tdb.get("success").asBoolean());
        assertTrue(tdb.has("reason"));
        assertTrue(tdb.get("reason").asText().startsWith("Restore path not found:"));

        assertTrue(dataset.has("labels"));
        JsonNode labels = dataset.get("labels");
        assertTrue(labels.has("success"));
        assertFalse(labels.get("success").asBoolean());
        assertTrue(labels.has("reason"));
        assertTrue(labels.get("reason").asText().startsWith("Restore path not found:"));

        assertTrue(result.has("backup-success"));
        JsonNode backupSuccess = result.get("backup-success");
        assertTrue(backupSuccess.has(datasetName));
        JsonNode backupSuccessDatasetName = backupSuccess.get(datasetName);
        assertTrue(backupSuccessDatasetName.has("tdb-success"));
        assertEquals("true", backupSuccessDatasetName.get("tdb-success").asText());
        assertTrue(backupSuccessDatasetName.has("labels-success"));
        assertEquals("true", backupSuccessDatasetName.get("labels-success").asText());

        assertEquals(0, DatasetBackupService_Test.getCallCount(RESTORE_TDB));
        assertEquals(0, DatasetBackupService_Test.getCallCount(RESTORE_LABELS));
    }

    @Test
    @DisplayName("Restore datasets with ABAC and RocksDB labels when no backup files are found and without passing the backupID to the restore method")
    public void test_restoreDatasets_abac_rocksDB_noFiles_no_arg() throws Exception {
        // given
        String restoreID = "1";
        File newDir = new File(baseDir.toString() + "/" + restoreID);
        assertTrue(newDir.mkdir());
        newDir.deleteOnExit();

        String datasetName = "dataset-name";
        File newDataset = new File(newDir + "/" + datasetName);
        assertTrue(newDataset.mkdir());
        newDataset.deleteOnExit();

        LabelsStore mockRocksDbLabelStore = mock(LabelsStore.class);
        when(mockRocksDbLabelStore.getTransactional()).thenReturn(DatasetGraphFactory.createTxnMem());

        DatasetGraphABAC dsgABAC = ABAC.authzDataset(DatasetGraphFactory.createTxnMem(),
                null,
                mockRocksDbLabelStore,
                null,
                null);
        DataAccessPoint dap = new DataAccessPoint("dataset-name", DataService.newBuilder().dataset(dsgABAC).build());

        when(mockRegistry.get("dataset-name")).thenReturn(dap);
        when(mockRegistry.accessPoints()).thenReturn(List.of(dap));

        // when
        ObjectNode result = OBJECT_MAPPER.createObjectNode();
        cut.restoreDatasets("", result);

        // then
        assertTrue(result.has("restorePath"));
        assertTrue(result.has("success"));
        assertTrue(result.get("success").asBoolean());
        assertTrue(result.has(datasetName));
        JsonNode dataset = result.get(datasetName);
        assertTrue(dataset.has("dataset-name"));
        assertEquals(datasetName, dataset.get("dataset-name").asText());

        assertTrue(dataset.has("tdb"));
        JsonNode tdb = dataset.get("tdb");
        assertTrue(tdb.has("success"));
        assertFalse(tdb.get("success").asBoolean());
        assertTrue(tdb.has("reason"));
        assertTrue(tdb.get("reason").asText().startsWith("Restore path not found:"));

        assertTrue(dataset.has("labels"));
        JsonNode labels = dataset.get("labels");
        assertTrue(labels.has("success"));
        assertFalse(labels.get("success").asBoolean());
        assertTrue(labels.has("reason"));
        assertTrue(labels.get("reason").asText().startsWith("Restore path not found:"));

        assertTrue(result.has("backup-success"));
        JsonNode backupSuccess = result.get("backup-success");
        assertTrue(backupSuccess.has(datasetName));
        JsonNode backupSuccessDatasetName = backupSuccess.get(datasetName);
        assertTrue(backupSuccessDatasetName.has("tdb-success"));
        assertEquals("true", backupSuccessDatasetName.get("tdb-success").asText());
        assertTrue(backupSuccessDatasetName.has("labels-success"));
        assertEquals("true", backupSuccessDatasetName.get("labels-success").asText());

        assertEquals(0, DatasetBackupService_Test.getCallCount(RESTORE_TDB));
        assertEquals(0, DatasetBackupService_Test.getCallCount(RESTORE_LABELS));
    }

    @Test
    @DisplayName("Restore partial dataset with ABAC and RocksDB labels (happy path)")
    public void test_restoreDatasets_abac_rocksDB_partialDataSet() throws Exception {
        // given
        String restoreID = "1";
        File newDir = new File(baseDir.toString() + "/" + restoreID);
        assertTrue(newDir.mkdir());
        newDir.deleteOnExit();

        String datasetName = "dataset-name";
        File newDataset = new File(newDir + "/" + datasetName);
        assertTrue(newDataset.mkdir());
        newDataset.deleteOnExit();

        File tdbDir = new File(newDataset + "/tdb/");
        assertTrue(tdbDir.mkdir());
        tdbDir.deleteOnExit();

        File tdbFile = new File(newDataset + "/tdb/" + datasetName + "_backup.nq.gz");
        assertTrue(tdbFile.createNewFile());
        tdbFile.deleteOnExit();

        File labelsDir = new File(newDataset + "/labels/");
        assertTrue(labelsDir.mkdir());
        labelsDir.deleteOnExit();

        LabelsStore mockRocksDbLabelStore = mock(LabelsStore.class);
        when(mockRocksDbLabelStore.getTransactional()).thenReturn(DatasetGraphFactory.createTxnMem());


        DatasetGraphABAC dsgABAC = ABAC.authzDataset(DatasetGraphFactory.createTxnMem(),
                null,
                mockRocksDbLabelStore,
                null,
                null);

        DataAccessPoint dap = new DataAccessPoint("dataset-name", DataService.newBuilder().dataset(dsgABAC).build());

        when(mockRegistry.get("dataset-name")).thenReturn(dap);
        when(mockRegistry.accessPoints()).thenReturn(List.of(dap));

        // when
        ObjectNode result = OBJECT_MAPPER.createObjectNode();
        cut.restoreDatasets(restoreID + "/" + datasetName, result);

        // then
        assertTrue(result.has("restorePath"));
        assertTrue(result.has("success"));
        assertTrue(result.get("success").asBoolean());
        assertTrue(result.has(datasetName));
        JsonNode dataset = result.get(datasetName);
        assertTrue(dataset.has("dataset-name"));
        assertEquals(datasetName, dataset.get("dataset-name").asText());

        assertTrue(dataset.has("tdb"));
        JsonNode tdb = dataset.get("tdb");
        assertTrue(tdb.has("success"));
        assertTrue(tdb.get("success").asBoolean());

        assertTrue(dataset.has("labels"));
        JsonNode labels = dataset.get("labels");
        assertTrue(labels.has("success"));
        assertTrue(labels.get("success").asBoolean());

        assertTrue(result.has("backup-success"));
        JsonNode backupSuccess = result.get("backup-success");
        assertTrue(backupSuccess.has(datasetName));
        JsonNode backupSuccessDatasetName = backupSuccess.get(datasetName);
        assertTrue(backupSuccessDatasetName.has("tdb-success"));
        assertEquals("true", backupSuccessDatasetName.get("tdb-success").asText());
        assertTrue(backupSuccessDatasetName.has("labels-success"));
        assertEquals("true", backupSuccessDatasetName.get("labels-success").asText());

        assertEquals(1, DatasetBackupService_Test.getCallCount(RESTORE_TDB));
        assertEquals(1, DatasetBackupService_Test.getCallCount(RESTORE_LABELS));
    }

    /**
     * Create the on-disk layout (TDB backup file and labels directory) that a backup of the given
     * dataset produces, within the given backup directory.
     */
    private void createDatasetBackupFiles(File backupDir, String datasetName) throws IOException {
        File datasetDir = new File(backupDir, datasetName);
        assertTrue(datasetDir.mkdir());
        datasetDir.deleteOnExit();

        File tdbDir = new File(datasetDir, "tdb");
        assertTrue(tdbDir.mkdir());
        tdbDir.deleteOnExit();

        File tdbFile = new File(tdbDir, datasetName + "_backup.nq.gz");
        assertTrue(tdbFile.createNewFile());
        tdbFile.deleteOnExit();

        File labelsDir = new File(datasetDir, "labels");
        assertTrue(labelsDir.mkdir());
        labelsDir.deleteOnExit();
    }

    /**
     * An ABAC dataset access point backed by its own DatasetGraph, so that each one is treated as a
     * distinct dataset by the maintenance registry.
     */
    private DataAccessPoint abacDataAccessPoint(String datasetName) {
        LabelsStore mockRocksDbLabelStore = mock(LabelsStore.class);
        when(mockRocksDbLabelStore.getTransactional()).thenReturn(DatasetGraphFactory.createTxnMem());
        DatasetGraphABAC dsgABAC = ABAC.authzDataset(DatasetGraphFactory.createTxnMem(),
                null,
                mockRocksDbLabelStore,
                null,
                null);
        return new DataAccessPoint(datasetName, DataService.newBuilder().dataset(dsgABAC).build());
    }

    @Test
    @DisplayName("Restoring a single dataset only takes a rollback point backup of that dataset")
    public void test_restoreDatasets_partialDataSet_rollbackBackupIsScopedToRequestedDataset() throws Exception {
        // given - a backup holding two datasets, both registered
        String restoreID = "1";
        File backupDir = new File(baseDir.toString() + "/" + restoreID);
        assertTrue(backupDir.mkdir());
        backupDir.deleteOnExit();

        String datasetName = "dataset-name";
        String otherDatasetName = "other-dataset-name";
        createDatasetBackupFiles(backupDir, datasetName);
        createDatasetBackupFiles(backupDir, otherDatasetName);

        DataAccessPoint dap = abacDataAccessPoint(datasetName);
        DataAccessPoint otherDap = abacDataAccessPoint(otherDatasetName);
        when(mockRegistry.get(datasetName)).thenReturn(dap);
        when(mockRegistry.get(otherDatasetName)).thenReturn(otherDap);
        when(mockRegistry.accessPoints()).thenReturn(List.of(dap, otherDap));

        // when - only one of the two datasets is restored
        ObjectNode result = OBJECT_MAPPER.createObjectNode();
        cut.restoreDatasets(restoreID + "/" + datasetName, result);

        // then - the restore itself touched only the requested dataset
        assertTrue(result.has("success"));
        assertTrue(result.get("success").asBoolean());
        assertTrue(result.has(datasetName));
        assertFalse(result.has(otherDatasetName));
        assertEquals(1, DatasetBackupService_Test.getCallCount(RESTORE_TDB));
        assertEquals(1, DatasetBackupService_Test.getCallCount(RESTORE_LABELS));

        // and - the rollback point backup taken beforehand covered only the requested dataset
        assertEquals(1, DatasetBackupService_Test.getCallCount(BACKUP_TDB));
        assertEquals(1, DatasetBackupService_Test.getCallCount(BACKUP_LABELS));

        assertTrue(result.has("backup-success"));
        JsonNode backupSuccess = result.get("backup-success");
        assertEquals(1, backupSuccess.size());
        assertTrue(backupSuccess.has(datasetName));
        assertFalse(backupSuccess.has(otherDatasetName));

        // and - the rollback point backup recorded on disk lists only the requested dataset
        assertTrue(result.has("rollback-point-backup-id"));
        String rollbackBackupID = result.get("rollback-point-backup-id").asText();
        assertNotEquals(restoreID, rollbackBackupID);
        Path rollbackInfo = baseDir.resolve(rollbackBackupID + "_info.json");
        assertTrue(Files.exists(rollbackInfo), "expected rollback point backup metadata at " + rollbackInfo);
        JsonNode rollbackDatasets = OBJECT_MAPPER.readTree(rollbackInfo.toFile()).get("datasets");
        assertNotNull(rollbackDatasets);
        assertEquals(1, rollbackDatasets.size());
        assertEquals(datasetName, rollbackDatasets.get(0).get("dataset-name").asText());
    }

    @Test
    @DisplayName("Restore partial dataset with ABAC and RocksDB labels (happy path - differing case)")
    public void test_restoreDatasets_abac_rocksDB_partialDataSet_differingCase() throws Exception {
        // given
        String restoreID = "7";
        File newDir = new File(baseDir.toString() + "/" + restoreID);
        assertTrue(newDir.mkdir());
        newDir.deleteOnExit();

        String datasetName = "dataset-name";
        File newDataset = new File(newDir + "/" + datasetName);
        assertTrue(newDataset.mkdir());
        newDataset.deleteOnExit();

        File tdbDir = new File(newDataset + "/tdb/");
        assertTrue(tdbDir.mkdir());
        tdbDir.deleteOnExit();

        File tdbFile = new File(newDataset + "/tdb/" + datasetName + "_backup.nq.gz");
        assertTrue(tdbFile.createNewFile());
        tdbFile.deleteOnExit();

        File labelsDir = new File(newDataset + "/labels/");
        assertTrue(labelsDir.mkdir());
        labelsDir.deleteOnExit();

        LabelsStore mockRocksDbLabelStore = mock(LabelsStore.class);
        when(mockRocksDbLabelStore.getTransactional()).thenReturn(DatasetGraphFactory.createTxnMem());


        DatasetGraphABAC dsgABAC = ABAC.authzDataset(DatasetGraphFactory.createTxnMem(),
                null,
                mockRocksDbLabelStore,
                null,
                null);

        DataAccessPoint dap = new DataAccessPoint("dataset-name", DataService.newBuilder().dataset(dsgABAC).build());

        when(mockRegistry.get("DATASET-NAME")).thenReturn(null);
        when(mockRegistry.accessPoints()).thenReturn(List.of(dap));

        // when
        ObjectNode result = OBJECT_MAPPER.createObjectNode();
        cut.restoreDatasets(restoreID + "/" + "DATASET-NAME", result);

        // then
        assertTrue(result.has("restorePath"));
        assertTrue(result.has("success"));
        assertTrue(result.get("success").asBoolean());
        assertTrue(result.has(datasetName));
        JsonNode dataset = result.get(datasetName);
        assertTrue(dataset.has("dataset-name"));
        assertEquals(datasetName, dataset.get("dataset-name").asText());

        assertTrue(dataset.has("tdb"));
        JsonNode tdb = dataset.get("tdb");
        assertTrue(tdb.has("success"));
        assertTrue(tdb.get("success").asBoolean());

        assertTrue(dataset.has("labels"));
        JsonNode labels = dataset.get("labels");
        assertTrue(labels.has("success"));
        assertTrue(labels.get("success").asBoolean());

        assertTrue(result.has("backup-success"));
        JsonNode backupSuccess = result.get("backup-success");
        assertTrue(backupSuccess.has("dataset-name"));
        JsonNode datasetNameNode = backupSuccess.get("dataset-name");
        assertTrue(datasetNameNode.has("tdb-success"));
        assertEquals("true", datasetNameNode.get("tdb-success").asText());
        assertTrue(datasetNameNode.has("labels-success"));
        assertEquals("true", datasetNameNode.get("labels-success").asText());

        assertEquals(1, DatasetBackupService_Test.getCallCount(RESTORE_TDB));
        assertEquals(1, DatasetBackupService_Test.getCallCount(RESTORE_LABELS));
    }

    @Test
    @DisplayName("Restore partial dataset for ABAC and RocksDB labels (wrong name)")
    public void test_restoreDatasets_abac_rocksDB_partialDataSet_wrongName() throws Exception {
        // given
        String restoreID = "1";
        File newDir = new File(baseDir.toString() + "/" + restoreID);
        assertTrue(newDir.mkdir());
        newDir.deleteOnExit();

        String datasetName = "dataset-name";
        File newDataset = new File(newDir + "/" + datasetName);
        assertTrue(newDataset.mkdir());
        newDataset.deleteOnExit();

        File tdbDir = new File(newDataset + "/tdb/");
        assertTrue(tdbDir.mkdir());
        tdbDir.deleteOnExit();

        File tdbFile = new File(newDataset + "/tdb/" + datasetName + "_backup.nq.gz");
        assertTrue(tdbFile.createNewFile());
        tdbFile.deleteOnExit();

        File labelsDir = new File(newDataset + "/labels/");
        assertTrue(labelsDir.mkdir());
        labelsDir.deleteOnExit();

        LabelsStore mockRocksDbLabelStore = mock(LabelsStore.class);
        when(mockRocksDbLabelStore.getTransactional()).thenReturn(DatasetGraphFactory.createTxnMem());

        DatasetGraphABAC dsgABAC = ABAC.authzDataset(DatasetGraphFactory.createTxnMem(),
                null,
                mockRocksDbLabelStore,
                null,
                null);

        DataAccessPoint dap = new DataAccessPoint("dataset-name", DataService.newBuilder().dataset(dsgABAC).build());

        when(mockRegistry.get("dataset-name")).thenReturn(dap);
        when(mockRegistry.accessPoints()).thenReturn(List.of(dap));

        // when
        ObjectNode result = OBJECT_MAPPER.createObjectNode();
        cut.restoreDatasets(restoreID + "/" + "something-else", result);

        // then
        assertTrue(result.has("restorePath"));
        assertTrue(result.has("success"));
        assertFalse(result.get("success").asBoolean());

        assertTrue(result.has("backup-success"));
        assertEquals("false", result.get("backup-success").asText());

        assertTrue(result.has("reason"));
        assertEquals("No matches for dataset.", result.get("reason").asText());
    }

    @Test
    @DisplayName("Restore partial dataset for ABAC and RocksDB labels (wrong name & missing UD)")
    public void test_restoreDatasets_abac_rocksDB_partialDataSet_wrongNameAndID() throws Exception {
        // given
        String restoreID = "1";
        File newDir = new File(baseDir.toString() + "/" + restoreID);
        assertTrue(newDir.mkdir());
        newDir.deleteOnExit();

        String datasetName = "dataset-name";
        File newDataset = new File(newDir + "/" + datasetName);
        assertTrue(newDataset.mkdir());
        newDataset.deleteOnExit();

        File tdbDir = new File(newDataset + "/tdb/");
        assertTrue(tdbDir.mkdir());
        tdbDir.deleteOnExit();

        File tdbFile = new File(newDataset + "/tdb/" + datasetName + "_backup.nq.gz");
        assertTrue(tdbFile.createNewFile());
        tdbFile.deleteOnExit();

        File labelsDir = new File(newDataset + "/labels/");
        assertTrue(labelsDir.mkdir());
        labelsDir.deleteOnExit();

        LabelsStore mockRocksDbLabelStore = mock(LabelsStore.class);
        when(mockRocksDbLabelStore.getTransactional()).thenReturn(DatasetGraphFactory.createTxnMem());

        DatasetGraphABAC dsgABAC = ABAC.authzDataset(DatasetGraphFactory.createTxnMem(),
                null,
                mockRocksDbLabelStore,
                null,
                null);

        DataAccessPoint dap = new DataAccessPoint("dataset-name", DataService.newBuilder().dataset(dsgABAC).build());

        when(mockRegistry.get("dataset-name")).thenReturn(dap);

        // when
        ObjectNode result = OBJECT_MAPPER.createObjectNode();
        cut.restoreDatasets(2 + "/" + "other-name", result);

        // then
        assertTrue(result.has("restorePath"));
        assertTrue(result.has("success"));
        assertFalse(result.get("success").asBoolean());
        assertTrue(result.has("reason"));
        assertTrue(result.get("reason").asText().startsWith("Restore path unsuitable"));

        assertTrue(result.has("backup-success"));
        assertFalse(result.get("backup-success").asBoolean());
    }

    @Test
    @DisplayName("Restore dataset with ABAC and RocksDB labels (happy path) just /")
    public void test_restoreDatasets_abac_rocksDB_DataSet() throws Exception {
        // given
        String restoreID = "1";
        File newDir = new File(baseDir.toString() + "/" + restoreID);
        assertTrue(newDir.mkdir());
        newDir.deleteOnExit();

        String datasetName = "dataset-name";
        File newDataset = new File(newDir + "/" + datasetName);
        assertTrue(newDataset.mkdir());
        newDataset.deleteOnExit();

        File tdbDir = new File(newDataset + "/tdb/");
        assertTrue(tdbDir.mkdir());
        tdbDir.deleteOnExit();

        File tdbFile = new File(newDataset + "/tdb/" + datasetName + "_backup.nq.gz");
        assertTrue(tdbFile.createNewFile());
        tdbFile.deleteOnExit();

        File labelsDir = new File(newDataset + "/labels/");
        assertTrue(labelsDir.mkdir());
        labelsDir.deleteOnExit();

        LabelsStore mockRocksDbLabelStore = mock(LabelsStore.class);
        when(mockRocksDbLabelStore.getTransactional()).thenReturn(DatasetGraphFactory.createTxnMem());

        DatasetGraphABAC dsgABAC = ABAC.authzDataset(DatasetGraphFactory.createTxnMem(),
                null,
                mockRocksDbLabelStore,
                null,
                null);

        DataAccessPoint dap = new DataAccessPoint("dataset-name", DataService.newBuilder().dataset(dsgABAC).build());

        when(mockRegistry.get("dataset-name")).thenReturn(dap);
        when(mockRegistry.accessPoints()).thenReturn(List.of(dap));

        // when
        ObjectNode result = OBJECT_MAPPER.createObjectNode();
        cut.restoreDatasets("/" , result);

        // then
        assertTrue(result.has("restorePath"));
        assertTrue(result.has("success"));
        assertTrue(result.get("success").asBoolean());

        assertTrue(result.has(datasetName));
        JsonNode dataset = result.get(datasetName);
        assertTrue(dataset.has("dataset-name"));
        assertEquals(datasetName, dataset.get("dataset-name").asText());

        assertTrue(dataset.has("tdb"));
        JsonNode tdb = dataset.get("tdb");
        assertTrue(tdb.has("success"));
        assertTrue(tdb.get("success").asBoolean());

        assertTrue(dataset.has("labels"));
        JsonNode labels = dataset.get("labels");
        assertTrue(labels.has("success"));
        assertTrue(labels.get("success").asBoolean());

        assertTrue(result.has("backup-success"));
        JsonNode backupSuccess = result.get("backup-success");
        assertTrue(backupSuccess.has("dataset-name"));
        JsonNode datasetNameNode = backupSuccess.get("dataset-name");
        assertTrue(datasetNameNode.has("tdb-success"));
        assertEquals("true", datasetNameNode.get("tdb-success").asText());
        assertTrue(datasetNameNode.has("labels-success"));
        assertEquals("true", datasetNameNode.get("labels-success").asText());

        assertEquals(1, DatasetBackupService_Test.getCallCount(RESTORE_TDB));
        assertEquals(1, DatasetBackupService_Test.getCallCount(RESTORE_LABELS));
    }

    /*
     * VALIDATE TESTS
     */

    @Test
    @DisplayName("Validate backup when successful for one dataset")
    public void testValidateBackup_success_one_dataset() throws Exception {
        final String datasetName = "dataset-name";
        final String[] validateParams = {"validate", datasetName};
        final File newDir = createTestDirectory(validateParams[0]);

        final File newDataset = createTestDirectory(newDir, datasetName);

        final File tdbDir = createTestDirectory(newDataset, "tdb");

        final URL backupUrl = getClass().getClassLoader().getResource("backup.nq.gz");
        assert backupUrl != null;
        final Path copyPath = Path.of(newDataset.getPath(), tdbDir.getName(), datasetName + "_backup.nq.gz");
        Files.copy(Paths.get(backupUrl.toURI()), copyPath);
        copyPath.toFile().deleteOnExit();

        try (final InputStream inputStream = getShapeInputStream()) {
            final HttpServletResponse mockResponse = mock(HttpServletResponse.class);
            final ObjectNode result = cut.validateBackup(validateParams, inputStream, mockResponse);
            assertTrue(result.has("validate-path"));
            assertTrue(result.has("results"));
            final JsonNode results = result.get("results");
            assertTrue(results.has(datasetName));
            final JsonNode dataset = results.get(datasetName);
            assertTrue(dataset.has("success"));
            assertTrue(dataset.get("success").asBoolean());
        }
    }

    @Test
    @DisplayName("Validate backup when successful for two datasets")
    public void testValidateBackup_success_two_datasets() throws Exception {
        final String[] validateParams = {"validate"};
        final File newDir = createTestDirectory(validateParams[0]);

        final String dataset1Name = "dataset-1-name";
        final File newDataset1 = createTestDirectory(newDir, dataset1Name);

        final String dataset2Name = "dataset-2-name";
        final File newDataset2 = createTestDirectory(newDir, dataset2Name);

        final File tdbDir1 = createTestDirectory(newDataset1, "tdb");
        final File tdbDir2 = createTestDirectory(newDataset2, "tdb");

        final URL backupUrl = getClass().getClassLoader().getResource("backup.nq.gz");
        assert backupUrl != null;
        final Path copyPath1 = Path.of(newDataset1.getPath(), tdbDir1.getName(), dataset1Name + "_backup.nq.gz");
        final Path copyPath2 = Path.of(newDataset2.getPath(), tdbDir2.getName(), dataset2Name + "_backup.nq.gz");

        Files.copy(Paths.get(backupUrl.toURI()), copyPath1);
        copyPath1.toFile().deleteOnExit();

        Files.copy(Paths.get(backupUrl.toURI()), copyPath2);
        copyPath2.toFile().deleteOnExit();

        try (final InputStream inputStream = getShapeInputStream()) {
            final HttpServletResponse mockResponse = mock(HttpServletResponse.class);
            final ObjectNode result = cut.validateBackup(validateParams, inputStream, mockResponse);
            assertTrue(result.has("validate-path"));
            assertTrue(result.has("results"));
            final JsonNode results = result.get("results");
            assertTrue(results.has(dataset1Name));
            final JsonNode dataset1 = results.get(dataset1Name);
            assertTrue(dataset1.has("success"));
            assertTrue(dataset1.get("success").asBoolean());
            assertTrue(results.has(dataset2Name));
            final JsonNode dataset2 = results.get(dataset2Name);
            assertTrue(dataset2.has("success"));
            assertTrue(dataset2.get("success").asBoolean());
        }
    }

    @Test
    @DisplayName("Validate backup fails with an invalid ID")
    public void testValidateBackup_fail_invalid_id() throws Exception {
        try (final InputStream inputStream = getShapeInputStream()) {
            final HttpServletResponse mockResponse = mock(HttpServletResponse.class);
            final ObjectNode result = cut.validateBackup(new String[]{"invalidID"}, inputStream, mockResponse);
            assertTrue(result.has("success"));
            assertFalse(result.get("success").asBoolean());
            assertTrue(result.has("reason"));
            final JsonNode node = result.get("reason");
            assertTrue(node.asText().contains("Validation path unsuitable"));
            verify(mockResponse).setStatus(404);
        }
    }

    @Test
    @DisplayName("Validate backup fails due to unzip error")
    public void testValidateBackup_fail_unzip() throws Exception {
        final String[] validateParams = {"validate"};
        final File newDir = createTestDirectory(validateParams[0]);

        final String datasetName = "dataset-name";
        final File newDataset = createTestDirectory(newDir, datasetName);

        final File tdbDir = createTestDirectory(newDataset, "tdb");

        final File backupFile = new File(newDataset, tdbDir.getName() + "/" + datasetName + "_backup.nq.gz");
        assertTrue(backupFile.createNewFile());
        backupFile.deleteOnExit();

        try (InputStream inputStream = getShapeInputStream()) {
            final HttpServletResponse mockResponse = mock(HttpServletResponse.class);
            final ObjectNode result = cut.validateBackup(validateParams, inputStream, mockResponse);
            assertTrue(result.has("validate-path"));
            assertTrue(result.has("results"));
            final JsonNode results = result.get("results");
            assertTrue(results.has(datasetName));
            final JsonNode dataset = results.get(datasetName);
            assertTrue(dataset.has("success"));
            assertFalse(dataset.get("success").asBoolean());
            assertTrue(dataset.has("reason"));
            final JsonNode node = dataset.get("reason");
            assertTrue(node.asText().contains("Not found:"));
        }
    }

    @Test
    @DisplayName("Validate backup partially fails due to unzip error for one dataset")
    public void testValidateBackup_partial_fail_unzip() throws Exception {
        final String[] validateParams = {"validate"};
        final File newDir = createTestDirectory(validateParams[0]);

        final String dataset1Name = "dataset-1-name";
        final File newDataset1 = createTestDirectory(newDir, dataset1Name);

        final String dataset2Name = "dataset-2-name";
        final File newDataset2 = createTestDirectory(newDir, dataset2Name);

        final File tdbDir1 = createTestDirectory(newDataset1, "tdb");
        final File tdbDir2 = createTestDirectory(newDataset2, "tdb");

        final File backupFile = new File(newDataset1, tdbDir1.getName() + "/" + dataset1Name + "_backup.nq.gz");
        assertTrue(backupFile.createNewFile());
        backupFile.deleteOnExit();

        final URL backupUrl = getClass().getClassLoader().getResource("backup.nq.gz");
        assert backupUrl != null;
        final Path copyPath = Path.of(newDataset2.getPath(), tdbDir2.getName(), dataset2Name + "_backup.nq.gz");

        Files.copy(Paths.get(backupUrl.toURI()), copyPath);
        copyPath.toFile().deleteOnExit();

        try (InputStream inputStream = getShapeInputStream()) {
            final HttpServletResponse mockResponse = mock(HttpServletResponse.class);
            final ObjectNode result = cut.validateBackup(validateParams, inputStream, mockResponse);
            assertTrue(result.has("validate-path"));
            assertTrue(result.has("results"));
            final JsonNode results = result.get("results");
            assertTrue(results.has(dataset1Name));
            final JsonNode dataset1 = results.get(dataset1Name);
            assertTrue(dataset1.has("success"));
            assertFalse(dataset1.get("success").asBoolean());
            assertTrue(dataset1.has("reason"));
            final JsonNode node1 = dataset1.get("reason");
            assertTrue(node1.asText().contains("Not found:"));
            final JsonNode dataset2 = results.get(dataset2Name);
            assertTrue(dataset2.has("success"));
            assertTrue(dataset2.get("success").asBoolean());
        }
    }

    @Test
    @DisplayName("Apply backup methods when no methods are registered (no-op)")
    public void applyBackUpMethods_noMethodsNoOp() throws DataSecurityException {
        // given
        backupConsumerMap.clear();
        // when
        cut.applyBackUpMethods(RESULT_NODE, null, null);
        // then
        assertTrue(RESULT_NODE.isEmpty());
    }

    @Test
    @DisplayName("Apply backup methods when the directory is missing")
    public void applyBackUpMethods_missingDir() {
        try {
            // given
            String missingPath = "/does_not_exist";
            registerMethods("test", this::doNothing, this::doNothing);
            // when
            cut.applyBackUpMethods(RESULT_NODE, null, missingPath);
            // then
            assertFalse(RESULT_NODE.isEmpty());
            assertTrue(RESULT_NODE.has("test"));
            JsonNode testNode = RESULT_NODE.get("test");
            assertTrue(testNode.has("success"));
            assertFalse(testNode.get("success").asBoolean());
        }
        catch (Exception ex) {
            throw new RuntimeException(ex);
        }
        finally {
            deRegisterMethods("test");
        }
    }

    @Test
    @DisplayName("Apply backup methods when an exception occurs during execution")
    public void applyBackupMethods_exception() {
        try {
            // given
            File newDir = new File(baseDir.toString() + "/test");
            assertTrue(newDir.mkdir());
            newDir.deleteOnExit();
            registerMethods("test", this::throwException, this::doNothing);
            // when
            cut.applyBackUpMethods(RESULT_NODE, null, baseDir.toString());
            // then
            assertFalse(RESULT_NODE.isEmpty());
            assertTrue(RESULT_NODE.has("test"));
            JsonNode testNode = RESULT_NODE.get("test");
            assertTrue(testNode.has("success"));
            assertFalse(testNode.get("success").asBoolean());
        }
        catch (Exception ex) {
            throw new RuntimeException(ex);
        }
        finally {
            deRegisterMethods("test");
        }
    }

    @Test
    @DisplayName("Apply backup methods happy path")
    public void applyBackUpMethods_happyPath() {
        try {
            // given
            File newDir = new File(baseDir.toString() + "/test");
            assertTrue(newDir.mkdir());
            newDir.deleteOnExit();
            registerMethods("test", this::doNothing, this::doNothing);
            // when
            cut.applyBackUpMethods(RESULT_NODE, null, baseDir.toString());
            // then
            assertFalse(RESULT_NODE.isEmpty());
            assertTrue(RESULT_NODE.has("test"));
            JsonNode testNode = RESULT_NODE.get("test");
            assertTrue(testNode.has("success"));
            assertTrue(testNode.get("success").asBoolean());
        }
        catch (Exception ex) {
            throw new RuntimeException(ex);
        }
        finally {
            deRegisterMethods("test");
        }
    }

    @Test
    @DisplayName("Apply restore methods when no methods are registered (no-op)")
    public void applyRestoreMethods_noMethodsNoOp() {
        // given
        restoreConsumerMap.clear();
        ObjectNode node = OBJECT_MAPPER.createObjectNode();
        // when
        cut.applyRestoreMethods(node, null, "ignored");
        // then
        assertTrue(node.isEmpty());
    }

    @Test
    @DisplayName("Apply restore methods when the directory is missing")
    public void applyRestoreMethods_missingDir() {
        try {
            // given
            String missingPath = "/does_not_exist";
            registerMethods("test", this::doNothing, this::doNothing);
            // when
            cut.applyRestoreMethods(RESULT_NODE, null, missingPath);
            // then
            assertFalse(RESULT_NODE.isEmpty());
            assertTrue(RESULT_NODE.has("test"));
            JsonNode testNode = RESULT_NODE.get("test");
            assertTrue(testNode.has("success"));
            assertFalse(testNode.get("success").asBoolean());
        }
        catch (Exception ex) {
            throw new RuntimeException(ex);
        }
        finally {
            deRegisterMethods("test");
        }
    }

    @Test
    @DisplayName("Apply restore methods when an exception occurs during execution")
    public void applyRestoreMethods_exception() {
        try {
            // given
            File newDir = new File(baseDir.toString() + "/test");
            assertTrue(newDir.mkdir());
            newDir.deleteOnExit();
            registerMethods("test", this::doNothing, this::throwException);
            // when
            cut.applyRestoreMethods(RESULT_NODE, null, baseDir.toString());
            // then
            assertFalse(RESULT_NODE.isEmpty());
            assertTrue(RESULT_NODE.has("test"));
            JsonNode testNode = RESULT_NODE.get("test");
            assertTrue(testNode.has("success"));
            assertFalse(testNode.get("success").asBoolean());
        }
        catch (Exception ex) {
            throw new RuntimeException(ex);
        }
        finally {
            deRegisterMethods("test");
        }
    }

    @Test
    @DisplayName("Apply restore methods happy path")
    public void applyRestoreMethods_happyPath() {
        try {
            // given
            File newDir = new File(baseDir.toString() + "/test");
            assertTrue(newDir.mkdir());
            newDir.deleteOnExit();
            registerMethods("test", this::doNothing, this::doNothing);

            // when
            cut.applyRestoreMethods(RESULT_NODE, null, baseDir.toString());
            // then
            assertFalse(RESULT_NODE.isEmpty());
            assertTrue(RESULT_NODE.has("test"));
            JsonNode testNode = RESULT_NODE.get("test");
            assertTrue(testNode.has("success"));
            assertTrue(testNode.get("success").asBoolean());
        }
        catch (Exception ex) {
            throw new RuntimeException(ex);
        }
        finally {
            deRegisterMethods("test");
        }
    }

    @Test
    @DisplayName("Restore label store when the dataset is not ABAC enabled")
    public void test_restoreLabelStore_nonABAC() {
        // given
        DatasetGraph dsgNonABAC = DatasetGraphFactory.createTxnMem();

        DataAccessPoint dap = new DataAccessPoint("dataset-name", DataService.newBuilder().dataset(dsgNonABAC).build());
        when(mockRegistry.accessPoints()).thenReturn(List.of(dap));

        // when
        cut.restoreLabelStore(dap, "ignorefornow", RESULT_NODE);

        // then
        assertTrue(RESULT_NODE.has("success"));
        assertTrue(RESULT_NODE.get("success").asBoolean());
    }


    @Test
    @DisplayName("Restore label store when the label store is not RocksDB")
    public void test_restoreLabelStore_nonRocksDB() {
        // given
        DatasetGraphABAC dsgABAC = ABAC.authzDataset(DatasetGraphFactory.createTxnMem(),
                null,
                null,
                null,
                null);

        DataAccessPoint dap = new DataAccessPoint("dataset-name", DataService.newBuilder().dataset(dsgABAC).build());
        when(mockRegistry.accessPoints()).thenReturn(List.of(dap));

        // when
        cut.restoreLabelStore(dap, "ignorefornow", RESULT_NODE);

        // then
        assertTrue(RESULT_NODE.has("success"));
        assertTrue(RESULT_NODE.get("success").asBoolean());
    }

    @Test
    @DisplayName("Restore label store when the path is wrong/missing")
    public void test_restoreLabelStore_wrongPath() {
        // given
        DatasetGraphABAC dsgABAC = ABAC.authzDataset(DatasetGraphFactory.createTxnMem(),
                null,
                mock(LabelsStore.class),
                null,
                null);

        DataAccessPoint dap = new DataAccessPoint("dataset-name", DataService.newBuilder().dataset(dsgABAC).build());
        when(mockRegistry.accessPoints()).thenReturn(List.of(dap));

        // when
        cut.restoreLabelStore(dap, "/doesnotexist", RESULT_NODE);

        // then
        assertTrue(RESULT_NODE.has("success"));
        assertTrue(RESULT_NODE.get("success").asBoolean());
    }

    @Test
    @DisplayName("Process method handles general failure")
    public void test_process_failure() throws IOException {
        // given
        HttpServletRequest request = mock(HttpServletRequest.class);
        HttpServletResponse response = mock(HttpServletResponse.class);
        ServletOutputStream outputStream = mock(ServletOutputStream.class);
        when(response.getOutputStream()).thenReturn(outputStream);
        when(request.getPathInfo()).thenThrow(new RuntimeException("Some error"));

        // when
        cut.process(request, response, true);
        // then
        verify(response, times(1)).setStatus(500);
    }

    @Test
    @DisplayName("Process method handles multiple concurrent calls")
    public void test_process_multipleCalls() throws InterruptedException, IOException {
        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getRemoteUser()).thenReturn("testUser");
        when(request.getParameter("description")).thenReturn("description of backup");
        HttpServletResponse response = mock(HttpServletResponse.class);
        ServletOutputStream outputStream = mock(ServletOutputStream.class);
        when(response.getOutputStream()).thenReturn(outputStream);
        doAnswer(invocation -> {
            Thread.sleep(50); // Simulate  operation
            return "dataset";
        }).when(request).getPathInfo();

        // Use ExecutorService to run multiple threads
        try (ExecutorService executorService = Executors.newFixedThreadPool(2)) {

            // Submit 5 concurrent tasks simulating individual requests
            for (int i = 0; i < 2; i++) {
                final boolean flag = (i == 0);
                executorService.submit(() -> cut.process(request, response, flag));
            }
            // Wait for threads to complete
            executorService.shutdown();
            assertTrue(executorService.awaitTermination(5, TimeUnit.SECONDS));
        }
        verify(response, times(1)).setStatus(409);
    }

    @Test
    @DisplayName("Process method handles exceptions during path info retrieval")
    public void test_process_exception() throws IOException {
        // given
        HttpServletRequest request = mock(HttpServletRequest.class);
        HttpServletResponse response = mock(HttpServletResponse.class);
        ServletOutputStream outputStream = mock(ServletOutputStream.class);
        when(response.getOutputStream()).thenReturn(outputStream);
        doThrow(new RuntimeException("Test")).when(request).getPathInfo();

        // when
        cut.process(request, response, true);

        // then
        verify(response, times(1)).setStatus(500);
    }

    /*
     * MODULE ORDER TESTS
     */

    // Enough keys, in an order that is neither alphabetical nor (very likely) hash order, that a hash based map
    // would not happen to iterate them as registered
    private static final List<String> ORDERED_MODULES =
            List.of("zeta", "kafka", "tdb", "alpha", "labels", "mu", "beta", "omega", "delta", "gamma", "epsilon");

    // A restore applies the modules in registration order except "labels", which always comes last
    private static final List<String> RESTORE_ORDERED_MODULES =
            List.of("zeta", "kafka", "tdb", "alpha", "mu", "beta", "omega", "delta", "gamma", "epsilon", "labels");

    private TriConsumer<DataAccessPoint, String, ObjectNode> recordingConsumer(String key, List<String> calls) {
        return (dap, path, node) -> {
            calls.add(key);
            node.put("success", true);
        };
    }

    private void registerOrderedModules(List<String> backupCalls, List<String> restoreCalls) throws IOException {
        backupConsumerMap.clear();
        restoreConsumerMap.clear();
        for (String key : ORDERED_MODULES) {
            registerMethods(key, recordingConsumer(key, backupCalls), recordingConsumer(key, restoreCalls));
            Files.createDirectories(baseDir.resolve(key));
        }
    }

    private void deRegisterOrderedModules() {
        ORDERED_MODULES.forEach(DatasetBackupService::deRegisterMethods);
    }

    @Test
    @DisplayName("Backup modules are applied in registration order")
    public void applyBackUpMethods_registrationOrder() throws Exception {
        final List<String> backupCalls = new java.util.ArrayList<>();
        try {
            registerOrderedModules(backupCalls, new java.util.ArrayList<>());

            cut.applyBackUpMethods(RESULT_NODE, null, baseDir.toString());

            assertEquals(ORDERED_MODULES, backupCalls);
            assertEquals(ORDERED_MODULES, iterator2List(RESULT_NODE.fieldNames()));
        } finally {
            deRegisterOrderedModules();
        }
    }

    @Test
    @DisplayName("Restore modules are applied in registration order, except labels, which is applied last")
    public void applyRestoreMethods_registrationOrder() throws Exception {
        final List<String> restoreCalls = new java.util.ArrayList<>();
        try {
            registerOrderedModules(new java.util.ArrayList<>(), restoreCalls);

            cut.applyRestoreMethods(RESULT_NODE, null, baseDir.toString());

            assertEquals(RESTORE_ORDERED_MODULES, restoreCalls);
            assertEquals(RESTORE_ORDERED_MODULES, iterator2List(RESULT_NODE.fieldNames()));
        } finally {
            deRegisterOrderedModules();
        }
    }

    @Test
    @DisplayName("Re-registering a module replaces its consumer but keeps its position")
    public void registerMethods_reRegistrationKeepsPosition() throws Exception {
        final List<String> restoreCalls = new java.util.ArrayList<>();
        try {
            registerOrderedModules(new java.util.ArrayList<>(), new java.util.ArrayList<>());
            for (String key : ORDERED_MODULES) {
                registerMethods(key, this::doNothing, recordingConsumer(key, restoreCalls));
            }

            cut.applyRestoreMethods(RESULT_NODE, null, baseDir.toString());

            assertEquals(RESTORE_ORDERED_MODULES, restoreCalls);
        } finally {
            deRegisterOrderedModules();
        }
    }

    /**
     * Registers the ordered modules, then makes the first one's consumer change the registry while it runs: it
     * registers a new "late" module and removes "omega", which has not run yet.  Iterating the synchronized map
     * directly would then fail with a ConcurrentModificationException on the next module; iterating a copy taken before
     * the loop runs every originally registered module, in order, and leaves "late" for the next backup or restore.
     *
     * @param backup {@code true} to change the registry from a backup consumer, {@code false} from a restore one
     * @param calls  list the recording consumers append their module's name to
     */
    private void registerModulesThatChangeTheRegistry(boolean backup, List<String> calls) throws IOException {
        final String first = ORDERED_MODULES.getFirst();
        if (backup) {
            registerOrderedModules(calls, new java.util.ArrayList<>());
        } else {
            registerOrderedModules(new java.util.ArrayList<>(), calls);
        }
        final TriConsumer<DataAccessPoint, String, ObjectNode> recordFirst = recordingConsumer(first, calls);
        final TriConsumer<DataAccessPoint, String, ObjectNode> changeRegistry = (dap, path, node) -> {
            recordFirst.accept(dap, path, node);
            registerMethods("late", recordingConsumer("late", calls), recordingConsumer("late", calls));
            deRegisterMethods("omega");
        };
        if (backup) {
            registerMethods(first, changeRegistry, this::doNothing);
        } else {
            registerMethods(first, this::doNothing, changeRegistry);
        }
        Files.createDirectories(baseDir.resolve("late"));
    }

    @Test
    @DisplayName("A backup runs the modules registered when it started, even if a module changes the registry")
    public void applyBackUpMethods_registryChangedDuringBackup() throws Exception {
        final List<String> backupCalls = new java.util.ArrayList<>();
        try {
            registerModulesThatChangeTheRegistry(true, backupCalls);

            assertDoesNotThrow(() -> cut.applyBackUpMethods(RESULT_NODE, null, baseDir.toString()));

            assertEquals(ORDERED_MODULES, backupCalls);
            assertTrue(backupConsumerMap.containsKey("late"));
            assertFalse(backupConsumerMap.containsKey("omega"));
        } finally {
            deRegisterOrderedModules();
            deRegisterMethods("late");
        }
    }

    @Test
    @DisplayName("A restore runs the modules registered when it started, even if a module changes the registry")
    public void applyRestoreMethods_registryChangedDuringRestore() throws Exception {
        final List<String> restoreCalls = new java.util.ArrayList<>();
        try {
            registerModulesThatChangeTheRegistry(false, restoreCalls);

            assertDoesNotThrow(() -> cut.applyRestoreMethods(RESULT_NODE, null, baseDir.toString()));

            assertEquals(RESTORE_ORDERED_MODULES, restoreCalls);
            assertTrue(restoreConsumerMap.containsKey("late"));
            assertFalse(restoreConsumerMap.containsKey("omega"));
        } finally {
            deRegisterOrderedModules();
            deRegisterMethods("late");
        }
    }

    @Test
    @DisplayName("The backup service registers the TDB module before the labels module")
    public void constructor_registersTdbBeforeLabels() {
        backupConsumerMap.clear();
        restoreConsumerMap.clear();

        new DatasetBackupService_Test(mockRegistry);

        final List<String> expected = List.of(DatasetBackupService.MODULE_TDB, DatasetBackupService.MODULE_LABELS);
        assertEquals(expected, List.copyOf(backupConsumerMap.keySet()));
        assertEquals(expected, List.copyOf(restoreConsumerMap.keySet()));
    }

    private static List<String> iterator2List(java.util.Iterator<String> it) {
        final List<String> list = new java.util.ArrayList<>();
        it.forEachRemaining(list::add);
        return list;
    }

    public void doNothing(DataAccessPoint dataAccessPoint, String path, ObjectNode resultNode) {
        resultNode.put("success", true);
    }

    public void throwException(DataAccessPoint dataAccessPoint, String path, ObjectNode resultNode) {
        throw new RuntimeException("TEST");
    }


    private InputStream getShapeInputStream() throws Exception {
        final URL shapeUrl = getClass().getClassLoader().getResource("CountryShape.ttl");
        assert shapeUrl != null;
        return shapeUrl.openStream();
    }

    private File createTestDirectory(final String testDirName) {
        final File testDir = new File(baseDir.toString() + "/" + testDirName);
        assertTrue(testDir.mkdir());
        testDir.deleteOnExit();
        return testDir;
    }

    private File createTestDirectory(final File rootDir, final String testDirName) {
        final File newDir = new File(rootDir + "/" + testDirName);
        assertTrue(newDir.mkdir());
        newDir.deleteOnExit();
        return newDir;
    }

    private DatasetGraphSwitchable createPersistentSwitchableDataset() throws IOException {
        Path container = Files.createTempDirectory(baseDir, "managed-dsg");
        Path dataDir = container.resolve("Data-0001");
        Files.createDirectories(dataDir);
        Files.writeString(dataDir.resolve("marker.txt"), "x");
        return new DatasetGraphSwitchable(container, null, DatasetGraphFactory.createTxnMem());
    }

    /*
     * BACKUP ID VALIDATION (added with the CodeQL path-injection hardening)
     */

    @Test
    @DisplayName("Delete backup rejects a null id without touching the filesystem")
    public void test_delete_rejectsNullId() {
        // when
        final ObjectNode result = cut.deleteBackup(null);
        // then
        assertFalse(result.get("success").asBoolean());
        assertEquals("Invalid backup id", result.get("reason").asText());
        assertFalse(result.has("deletePath"));
    }

    @Test
    @DisplayName("Delete backup rejects a blank id")
    public void test_delete_rejectsBlankId() {
        // when
        final ObjectNode result = cut.deleteBackup("   ");
        // then
        assertFalse(result.get("success").asBoolean());
        assertEquals("Invalid backup id", result.get("reason").asText());
    }

    @Test
    @DisplayName("Delete backup rejects an id containing a parent-directory traversal")
    public void test_delete_rejectsTraversalId() {
        // when
        final ObjectNode result = cut.deleteBackup("../etc");
        // then
        assertFalse(result.get("success").asBoolean());
        assertEquals("Invalid backup id", result.get("reason").asText());
        assertFalse(result.has("deletePath"));
    }

    @Test
    @DisplayName("Delete backup rejects an id containing a path separator")
    public void test_delete_rejectsSeparatorInId() {
        // when
        final ObjectNode forward = cut.deleteBackup("a/b");
        final ObjectNode back = cut.deleteBackup("a\\b");
        // then
        assertFalse(forward.get("success").asBoolean());
        assertFalse(back.get("success").asBoolean());
        assertEquals("Invalid backup id", forward.get("reason").asText());
        assertEquals("Invalid backup id", back.get("reason").asText());
    }

    @Test
    @DisplayName("Delete backup rejects an id outside the permitted character set")
    public void test_delete_rejectsUnexpectedCharacters() {
        // when
        final ObjectNode result = cut.deleteBackup("backup id!");
        // then
        assertFalse(result.get("success").asBoolean());
        assertEquals("Invalid backup id", result.get("reason").asText());
    }

    @Test
    @DisplayName("Validate backup refuses a backup id that escapes the backup directory")
    public void test_validate_refusesEscapingId() throws Exception {
        try (final InputStream inputStream = getShapeInputStream()) {
            final HttpServletResponse mockResponse = mock(HttpServletResponse.class);
            // when - resolving this against the backup root lands outside it
            final ObjectNode result =
                    cut.validateBackup(new String[]{"../outside"}, inputStream, mockResponse);
            // then
            assertFalse(result.get("success").asBoolean());
            assertTrue(result.get("reason").asText().contains("Validation path unsuitable"));
            verify(mockResponse).setStatus(HttpServletResponse.SC_BAD_REQUEST);
        }
    }
}
