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

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.telicent.backup.utils.EncryptionUtils;
import io.telicent.core.DatasetIngestPause;
import io.telicent.core.DatasetMaintenanceRegistry;
import io.telicent.core.LabelsMaintenance;
import io.telicent.core.RestoreMarkerStore;
import io.telicent.model.KeyPair;
import io.telicent.smart.cache.security.data.DataSecurityException;
import io.telicent.smart.cache.storage.BackupRestoreCapable;
import io.telicent.smart.cache.storage.BackupConfig;
import io.telicent.smart.cache.storage.BackupStatus;
import io.telicent.smart.cache.storage.RestoreConfig;
import io.telicent.smart.cache.storage.RestoreStatus;
import io.telicent.smart.cache.security.data.plugins.DataSecurityPlugin;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.commons.io.FileUtils;
import org.apache.jena.atlas.lib.DateTimeUtils;

import io.telicent.core.runtime.GraphDatasetHandle;
import io.telicent.core.runtime.GraphDatasetRegistry;
import org.apache.jena.graph.Graph;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFDataMgr;
import org.apache.jena.riot.RDFParser;
import org.apache.jena.riot.system.StreamRDFLib;
import org.apache.jena.shacl.ShaclValidator;
import org.apache.jena.shacl.Shapes;
import org.apache.jena.shacl.ValidationReport;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.sparql.core.DatasetGraphWrapper;
import org.apache.jena.system.Txn;
import org.apache.jena.tdb2.store.DatasetGraphSwitchable;
import org.bouncycastle.openpgp.PGPException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.*;
import java.util.regex.Pattern;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;

import static io.telicent.backup.utils.BackupConstants.*;
import static io.telicent.backup.utils.BackupUtils.*;
import static io.telicent.backup.utils.CompressionUtils.*;
import static io.telicent.backup.utils.JsonFileUtils.OBJECT_MAPPER;
import static io.telicent.backup.utils.JsonFileUtils.writeObjectNodeToFile;
import static io.telicent.utils.ServletUtils.processResponse;
import static org.apache.jena.riot.Lang.NQUADS;

public class DatasetBackupService {

    private static final Pattern BACKUP_ID_PATTERN = Pattern.compile("^[A-Za-z0-9._-]+$");

    private static boolean isValidBackupId(String backupId) {
        if (backupId == null || backupId.isBlank()) {
            return false;
        }
        if (backupId.contains("/") || backupId.contains("\\") || backupId.contains("..")) {
            return false;
        }
        return BACKUP_ID_PATTERN.matcher(backupId).matches();
    }

    public static final Logger LOG = LoggerFactory.getLogger(DatasetBackupService.class);

    private static final String BACKUP_SUFFIX = "_backup";

    // JSON keys of the backup/restore response contract
    private static final String SUCCESS = "success";
    private static final String REASON = "reason";
    private static final String ERROR = "error";
    private static final String BACKUP_ID = "backup-id";
    private static final String BACKUP_SUCCESS = "backup-success";
    private static final String DATASETS = "datasets";
    private static final String DATASET_NAME = "dataset-name";
    private static final String DESCRIPTION = "description";
    private static final String START_TIME = "start-time";
    private static final String END_TIME = "end-time";
    private static final String VALIDATION_PATH_UNSUITABLE = "Validation path unsuitable: ";

    private final ReentrantLock lock;

    private final GraphDatasetRegistry dapRegistry;

    private final EncryptionUtils encryptionUtils;

    private final KeyPair keyPair;

    private final DataSecurityPlugin dataSecurityPlugin;

    /**
     * Name of the restore module that replaces the triple store
     */
    static final String MODULE_TDB = "tdb";

    /**
     * Name of the restore module that replaces the security labels store
     */
    static final String MODULE_LABELS = "labels";

    /*
     * Registered backup and restore consumers, applied in registration order.
     *
     * The order is part of the contract, not an accident of hashing: it decides which stores have already been
     * replaced when a restore is interrupted, so it must be the same on every run.  Each map is therefore a
     * LinkedHashMap (insertion ordered) wrapped by Collections.synchronizedMap; re-registering an existing key replaces
     * its consumer but keeps its original position.
     *
     * A synchronizedMap does not lock iteration, so applyBackUpMethods/applyRestoreMethods never iterate these maps
     * directly: they loop over List.copyOf(map.entrySet()).  That copy is atomic without an explicit lock, because
     * List.copyOf copies through the entry set's toArray(), which a synchronized map's views run under the map's own
     * lock.  A long running backup or restore therefore never holds the lock, and registering a module meanwhile cannot
     * break the loop.
     *
     * With SCG's service list (SmartCacheGraph.modules()) the resulting order is:
     *   1. "kafka"  - registered by GraphIngestionService in its prepare() phase
     *   2. "tdb"    - registered by the DatasetBackupService constructor, called from BackupEndpoints
     *   3. "labels" - registered straight after "tdb" by the same constructor
     * "tdb" deliberately comes before "labels": the labels store is replaced irreversibly, so it is only touched once
     * the triple store restore has succeeded and the restore's write transaction is known to still be held (see
     * applyRestoreMethods).
     */
    static final Map<String, TriConsumer<GraphDatasetHandle, String, ObjectNode>> backupConsumerMap =
            Collections.synchronizedMap(new LinkedHashMap<>());
    static final Map<String, TriConsumer<GraphDatasetHandle, String, ObjectNode>> restoreConsumerMap =
            Collections.synchronizedMap(new LinkedHashMap<>());

    public DatasetBackupService(GraphDatasetRegistry dapRegistry, KeyPair keyPair, DataSecurityPlugin dataSecurityPlugin) throws IOException, PGPException {
        LOG.info("Backup encryption is enabled.");
        this.keyPair = keyPair;
        this.encryptionUtils = new EncryptionUtils(keyPair.privateKeyUrl().openStream(), keyPair.passphrase());
        this.dapRegistry = dapRegistry;
        this.dataSecurityPlugin = dataSecurityPlugin;
        registerMethods(MODULE_TDB, this::backupTDB, this::restoreTDB);
        registerMethods(MODULE_LABELS, this::backupLabelStore, this::restoreLabelStore);
        lock = new ReentrantLock();
    }

    public DatasetBackupService(GraphDatasetRegistry dapRegistry, DataSecurityPlugin dataSecurityPlugin) {
        LOG.warn("Backup encryption is not enabled.");
        this.keyPair = null;
        this.encryptionUtils = null;
        this.dapRegistry = dapRegistry;
        this.dataSecurityPlugin = dataSecurityPlugin;
        registerMethods(MODULE_TDB, this::backupTDB, this::restoreTDB);
        registerMethods(MODULE_LABELS, this::backupLabelStore, this::restoreLabelStore);
        lock = new ReentrantLock();
    }

    /**
     * Ensures that only one operation is processed at a time
     *
     * @param request  incoming request
     * @param response outgoing response
     * @param backup   flag indicating backup or restore
     */
    public void process(HttpServletRequest request, HttpServletResponse response, boolean backup) {
        final BackupOperationResponse operationResponse = execute(() -> captureRequest(request), backup, false);
        response.setStatus(operationResponse.statusCode());
        processResponse(response, operationResponse.body());
    }

    public BackupOperationRequest captureRequest(final HttpServletRequest request) {
        return new BackupOperationRequest(request.getPathInfo(),
                                          request.getRemoteUser(),
                                          request.getParameter(DESCRIPTION),
                                          request.getParameter("backup-name"));
    }

    public BackupOperationResponse execute(final BackupOperationRequest request, final boolean backup,
                                           final boolean waitForLock) {
        return execute(() -> request, backup, waitForLock);
    }

    private BackupOperationResponse execute(final Supplier<BackupOperationRequest> requestSupplier,
                                            final boolean backup,
                                            final boolean waitForLock) {
        final String operation = backup ? "BACKUP" : "RESTORE";
        final ObjectNode resultNode = OBJECT_MAPPER.createObjectNode();
        final long startNanos = System.nanoTime();
        boolean lockAcquired = false;
        String target = "unknown";
        BackupOperationResponse operationResponse = null;
        try {
            if (waitForLock) {
                lock.lockInterruptibly();
                lockAcquired = true;
            } else {
                lockAcquired = lock.tryLock();
            }
            if (!lockAcquired) {
                LOG.warn("[{}] Rejected - another conflicting maintenance operation is already in progress", operation);
                resultNode.put(ERROR, "Another conflicting operation is already in progress. Please try again later.");
                operationResponse = new BackupOperationResponse(HttpServletResponse.SC_CONFLICT, resultNode);
                return operationResponse;
            }

            final BackupOperationRequest request = requestSupplier.get();
            final String id = sanitiseName(request.pathInfo());
            if (!id.isEmpty()) {
                resultNode.put("backup-type", id);
                target = id;
            } else {
                resultNode.put("backup-type", "FULL");
                target = "FULL";
            }
            resultNode.put("date", DateTimeUtils.nowAsString(DATE_FORMAT));
            resultNode.put("user", request.remoteUser());
            if (request.description() != null) {
                resultNode.put(DESCRIPTION, request.description());
            }
            if (request.backupName() != null) {
                resultNode.put("backup-name", request.backupName());
            }
            LOG.info("[{}] >>>> Starting {} operation (target={}, user={})",
                     operation, operation, target, request.remoteUser());
            if (backup) {
                backupDataset(id, resultNode);
            } else {
                restoreDatasets(id, resultNode);
            }
            operationResponse = new BackupOperationResponse(HttpServletResponse.SC_OK, resultNode);
            return operationResponse;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            resultNode.put(ERROR, "Interrupted while waiting to perform backup operation.");
            operationResponse = new BackupOperationResponse(HttpServletResponse.SC_INTERNAL_SERVER_ERROR, resultNode);
            return operationResponse;
        } catch (Exception exception) {
            resultNode.put(ERROR, exception.getMessage());
            operationResponse = new BackupOperationResponse(HttpServletResponse.SC_INTERNAL_SERVER_ERROR, resultNode);
            return operationResponse;
        } finally {
            if (lockAcquired) {
                lock.unlock();
            }
            logOperationOutcome(operation, target, operationResponse, startNanos);
        }
    }

    /**
     * Emit a single, unambiguous log line recording the outcome of a backup/restore operation, including how long it
     * took. This makes it crystal clear in the logs when an operation has finished and whether it succeeded or failed.
     *
     * @param operation the operation name ("BACKUP" or "RESTORE")
     * @param target    the dataset name (or "FULL") the operation was applied to
     * @param response  the operation response (may be {@code null} if the operation aborted before producing one)
     * @param startNanos the {@link System#nanoTime()} value captured when the operation started
     */
    private void logOperationOutcome(final String operation, final String target,
                                     final BackupOperationResponse response, final long startNanos) {
        final String duration = humanReadableDuration(Duration.ofNanos(System.nanoTime() - startNanos));
        if (response == null) {
            LOG.error("[{}] <<<< {} operation for {} ended unexpectedly without a result after {}",
                      operation, operation, target, duration);
            return;
        }
        if (isSuccessful(response)) {
            LOG.info("[{}] <<<< Finished {} operation for {} SUCCESSFULLY in {} (status={})",
                     operation, operation, target, duration, response.statusCode());
        } else {
            final String reason = failureReason(response);
            LOG.error("[{}] <<<< {} operation for {} FAILED after {} (status={}): {}",
                      operation, operation, target, duration, response.statusCode(), reason);
        }
    }

    /**
     * Determine whether an operation response represents overall success. A response is considered successful only if
     * it returned a 2xx status code, carries no top-level {@code error}, and is not explicitly flagged as unsuccessful.
     *
     * @param response the operation response
     * @return {@code true} if the operation succeeded
     */
    private static boolean isSuccessful(final BackupOperationResponse response) {
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            return false;
        }
        final ObjectNode body = response.body();
        if (body.has(ERROR)) {
            return false;
        }
        if (body.has(SUCCESS) && !body.get(SUCCESS).asBoolean()) {
            return false;
        }
        return !(body.has(BACKUP_SUCCESS) && !body.get(BACKUP_SUCCESS).asBoolean());
    }

    /**
     * Extract a human-friendly failure reason from an operation response for logging purposes.
     *
     * @param response the operation response
     * @return a description of why the operation failed
     */
    private static String failureReason(final BackupOperationResponse response) {
        final ObjectNode body = response.body();
        if (body.has(ERROR)) {
            return body.get(ERROR).asText();
        }
        if (body.has(REASON)) {
            return body.get(REASON).asText();
        }
        return "see operation result for per-dataset details";
    }

    /**
     * Perform a backup of all datasets or a specific dataset if a name is provided.
     *
     * @param datasetName the name of the dataset to back up
     * @param response the node to add metadata of process to
     */
    // S3776: Keep dataset selection, maintenance locking and per-dataset backup outcomes in one pass.
    @SuppressWarnings("java:S3776")
    public void backupDataset(String datasetName, ObjectNode response) {
        ZonedDateTime startTime = ZonedDateTime.now(ZoneId.systemDefault());
        String backupPath = getBackUpDir();
        int backupID = getNextDirectoryNumberAndCreate(backupPath);
        String backupIDPath = backupPath + "/" + backupID;
        response.put(BACKUP_ID, backupID);
        response.put("date", DateTimeUtils.nowAsString(DATE_FORMAT));

        ArrayNode datasetNodes = OBJECT_MAPPER.createArrayNode();
        for (GraphDatasetHandle dataAccessPoint : dapRegistry.accessPoints()) {
            String dataAccessPointName = dataAccessPoint.getName();
            String sanitizedDataAccessPointName = sanitiseName(dataAccessPointName);
            if (requestIsEmpty(datasetName) || sanitizedDataAccessPointName.equalsIgnoreCase(datasetName)) {
                ObjectNode datasetJSON = OBJECT_MAPPER.createObjectNode();
                datasetJSON.put(DATASET_NAME, sanitizedDataAccessPointName);
                if (dataAccessPoint.getDataService() == null) {
                    datasetJSON.put(REASON, sanitizedDataAccessPointName + " does not exist");
                    datasetJSON.put(SUCCESS, false);
                    datasetNodes.add(datasetJSON);
                    continue;
                }
                DatasetGraph dsg = dataAccessPoint.getDataService().getDataset();
                Optional<DatasetMaintenanceRegistry.MaintenanceHandle> maintenance =
                        DatasetMaintenanceRegistry.begin(dsg, dataAccessPointName,
                                                         DatasetMaintenanceRegistry.MaintenanceOperation.BACKUP);
                if (maintenance.isEmpty()) {
                    LOG.warn("[BACKUP] Skipping dataset {} - another maintenance operation is already in progress",
                             sanitizedDataAccessPointName);
                    datasetJSON.put(REASON, "Another maintenance operation is already in progress.");
                    datasetJSON.put(SUCCESS, false);
                } else {
                    LOG.info("[BACKUP] Backing up dataset {} (backup-id {}) to {}",
                             sanitizedDataAccessPointName, backupID, backupIDPath + "/" + sanitizedDataAccessPointName);
                    try {
                        applyBackUpMethods(datasetJSON, dataAccessPoint, backupIDPath + "/" + sanitizedDataAccessPointName);
                    } catch (DataSecurityException e) {
                        throw new RuntimeException(e);
                    } finally {
                        DatasetMaintenanceRegistry.end(maintenance.get());
                    }
                    if (datasetJSON.path(SUCCESS).asBoolean(true)
                            && datasetJSON.path("tdb").path(SUCCESS).asBoolean(true)) {
                        LOG.info("[BACKUP] Finished backing up dataset {} (backup-id {})",
                                 sanitizedDataAccessPointName, backupID);
                    } else {
                        LOG.error("[BACKUP] Failed to fully back up dataset {} (backup-id {}): {}",
                                  sanitizedDataAccessPointName, backupID,
                                  datasetJSON.path("tdb").path(REASON).asText(
                                          datasetJSON.path(REASON).asText("see operation result for details")));
                    }
                }
                datasetNodes.add(datasetJSON);
            }
        }
        response.set(DATASETS, datasetNodes);
        response.put(START_TIME, startTime.toString());
        compressAndStoreBackupMetadata(response, backupIDPath);
    }

    /**
     * For all registered backup Consumers, apply the backup operation
     *
     * @param moduleJSON      JSON to update with details
     * @param dataAccessPoint the details to  which to apply
     * @param backupPath      the path to backup to
     */
    public void applyBackUpMethods(ObjectNode moduleJSON, GraphDatasetHandle dataAccessPoint, String backupPath) throws DataSecurityException {
        // Loop over an atomic copy, never the synchronized map itself: see backupConsumerMap
        for (Map.Entry<String, TriConsumer<GraphDatasetHandle, String, ObjectNode>> entry : List.copyOf(backupConsumerMap.entrySet())) {
            ObjectNode node = OBJECT_MAPPER.createObjectNode();
            String modBackupPath = backupPath + "/" + entry.getKey() + "/";
            node.put("folder", modBackupPath);
            if (!createPathIfNotExists(modBackupPath)) {
                node.put(REASON, "Cannot create backup directory: " + modBackupPath);
                node.put(SUCCESS, false);
            } else {
                try {
                    entry.getValue().accept(dataAccessPoint, modBackupPath, node);
                } catch (RuntimeException e) {
                    node.put(REASON, e.getMessage());
                    node.put(SUCCESS, false);
                }
            }
            moduleJSON.set(entry.getKey(), node);
        }
    }

    /**
     * Wrapping actual back-up call to aid with testings sake.
     *
     * @param dataAccessPoint Dataset to backup
     * @param backupPath      the folder to back up to
     * @param node            JSON Node to store results
     */
    void backupTDB(GraphDatasetHandle dataAccessPoint, String backupPath, ObjectNode node) {
        String backupFile = backupPath + sanitiseName(dataAccessPoint.getName()) + BACKUP_SUFFIX;
        DatasetGraph dsg = dataAccessPoint.getDataService().getDataset();
        executeBackupTDB(dsg, backupFile, node);
    }

    /**
     * Wrapping actual back-up call to aid with testings sake.
     *
     * @param dsg        DatasetGraph to back up
     * @param backupFile the file to back up to
     * @param node       JSON Node to store results
     */
    void executeBackupTDB(DatasetGraph dsg, String backupFile, ObjectNode node) {
        String file=backupFile.endsWith(".nq") ? backupFile+".gz" : backupFile+".nq.gz";
        org.apache.jena.system.Txn.executeRead(dsg, () -> org.apache.jena.atlas.io.IOX.safeWrite(Path.of(file), target -> {
            try (var output=new java.io.BufferedOutputStream(new java.util.zip.GZIPOutputStream(target,8192))) {
                RDFDataMgr.write(output,dsg,NQUADS);
            }
        }));
        node.put(SUCCESS, true);
    }

    /**
     * Back up the label store for the given data access point (DSG)
     *
     * @param dataAccessPoint the data access point
     * @param backupPath      the path to back up to
     * @param node            the object node to write the results of the operation too
     */
    void backupLabelStore(GraphDatasetHandle dataAccessPoint, String backupPath, ObjectNode node) {
        final DatasetGraph dsg = dataAccessPoint.getDataService().getDataset();
        final Optional<BackupRestoreCapable> capability = LabelsMaintenance.backupRestore(dataSecurityPlugin, dsg);
        if (capability.isEmpty()) {
            node.put(REASON, "No security labels backup store is available");
            node.put(SUCCESS, false);
            return;
        }
        try {
            BackupStatus status = capability.get().backup(BackupConfig.builder().backupLocation(backupPath).build());
            node.put(SUCCESS, status.isSuccess());
            status.getErrorMessage().ifPresent(message -> node.put(REASON, message));
        } catch (Exception e) {
            node.put(REASON, e.getMessage());
            node.put(SUCCESS, false);
        }
    }

    /**
     * List all the available back-up files
     *
     * @return Object Node of the results
     */
    public ObjectNode listBackups() {
        return getObjectNodeFromNumberedFiles(getBackUpDir(), JSON_INFO_SUFFIX);
    }

    /**
     * List all configured datasets that are available for backup operations.
     *
     * @return Dataset names using the same sanitised form expected by backup endpoints.
     */
    public ArrayNode listDatasets() {
        ArrayNode datasets = OBJECT_MAPPER.createArrayNode();
        dapRegistry.accessPoints().stream()
                     .map(GraphDatasetHandle::getName)
                     .map(DatasetBackupService::sanitiseName)
                     .filter(name -> !name.isEmpty())
                     .distinct()
                     .sorted()
                     .forEach(datasets::add);
        return datasets;
    }

    /**
     * Restore the system with the files located by the ID
     *
     * @param restoreId the subdirectory to use
     * @param response a node of the results
     */
    // S3776: Keep restore validation, decryption and dataset recovery in order; the path traversal guard is
    // security-sensitive.
    // S6541: Keep restore validation, decryption and dataset recovery in order; the path traversal guard is
    // security-sensitive.
    @SuppressWarnings({"java:S3776", "java:S6541"})
    public void restoreDatasets(String restoreId, ObjectNode response) throws PGPException, IOException {
        String specificDatasetIfAny = "";
        if(restoreId.contains("/")) {
            // obtain specific dataset and strip it out.
            int slashIndex = restoreId.indexOf('/');
            specificDatasetIfAny = restoreId.substring(slashIndex+1);
            restoreId = restoreId.substring(0, slashIndex);
        }

        if (restoreId.isEmpty()) {
            int highestDirNumber = getHighestDirectoryNumber(getBackUpDir());
            restoreId = String.valueOf(highestDirNumber);
        }
        String restorePath = getBackUpDir() + "/" + restoreId;
        response.put("restorePath", restorePath);

        createRollbackPoint(restoreId, specificDatasetIfAny, restorePath, response);

        boolean decompressDir = false;
        if (checkPathExistsAndIsFile(restorePath + ZIP_SUFFIX)) {
            unzipDirectory(restorePath + ZIP_SUFFIX, restorePath);
            decompressDir = true;
        } else if (checkPathExistsAndIsFile(restorePath + ZIP_SUFFIX + ENCRYPTION_SUFFIX)) {
            final Path encZipFilePath = Path.of(restorePath + ZIP_SUFFIX + ENCRYPTION_SUFFIX);
            final Path decryptedZipPath = encryptionUtils.decryptFile(encZipFilePath, Path.of(restorePath + ZIP_SUFFIX));
            LOG.debug("Successfully decrypted file: {} as {}", encZipFilePath, decryptedZipPath);
            unzipDirectory(decryptedZipPath, Path.of(restorePath));
            Files.delete(decryptedZipPath);
            decompressDir = true;
        }
        restoreAvailableDatasets(restorePath, specificDatasetIfAny, response);
        if(DELETE_GENERATED_FILES && decompressDir) {
            cleanupDirectory(restorePath);
        }
    }

    private void createRollbackPoint(String restoreId, String specificDataset, String restorePath, ObjectNode response) {
        if (!checkPathExistsAndIsDir(restorePath) && !checkPathExistsAndIsFile(restorePath + ZIP_SUFFIX)
                && !checkPathExistsAndIsFile(restorePath + ZIP_SUFFIX + ENCRYPTION_SUFFIX)) {
            response.put(BACKUP_SUCCESS, false);
            return;
        }
        ObjectNode result = OBJECT_MAPPER.createObjectNode();
        result.put(DESCRIPTION, "Rollback point backup for restore " + restoreId);
        backupDataset(specificDataset.isEmpty() ? null : specificDataset, result);
        if (result.get(DATASETS) != null && result.get(DATASETS).isArray() && result.get(DATASETS).isEmpty()) {
            response.put(BACKUP_SUCCESS, false);
        } else if (result.has(BACKUP_ID)) {
            response.put("rollback-point-backup-id", result.get(BACKUP_ID).asText());
            LOG.info("Rollback point backup {} created", result.get(BACKUP_ID).asText());
        }
        if (response.get(BACKUP_SUCCESS) == null) {
            getBackupSuccessValues(result, response);
        }
    }

    private void restoreAvailableDatasets(String restorePath, String specificDataset, ObjectNode response) {
        if (!checkPathExistsAndIsDir(restorePath)) {
            response.put(REASON, "Restore path unsuitable: " + restorePath);
            response.put(SUCCESS, false);
            return;
        }
        List<String> datasets = getSubdirectoryNames(restorePath);
        if (datasets.isEmpty()) {
            response.put(REASON, "Restore path unsuitable: " + restorePath);
            response.put(SUCCESS, false);
            return;
        }
        boolean noMatches = true;
        boolean successSoFar = true;
        for (String datasetName : datasets) {
            if (specificDataset.isEmpty() || specificDataset.equalsIgnoreCase(datasetName)) {
                noMatches = false;
                successSoFar = successSoFar && restoreDataset(restorePath, datasetName, response);
            }
        }
        if (noMatches) {
            response.put(REASON, "No matches for dataset.");
            response.put(SUCCESS, false);
        } else {
            response.put(SUCCESS, successSoFar);
        }
    }

    static Duration KAFKA_PAUSE_TIMEOUT = Duration.ofSeconds(30);

    /**
     * How long a restore waits for requests admitted before it started to finish before giving up
     */
    static Duration REQUEST_DRAIN_TIMEOUT = Duration.ofSeconds(30);
    /**
     * Used to pause Kafka ingest while restoring, replaceable for testing
     */
    static DatasetIngestPause ingestPause = new DatasetIngestPause();

    /**
     * Restore the data set with the given files location.
     *
     * @param restorePath the location of the back-up files
     * @param datasetName the dataset to apply the changes too.
     * @param responseNode the results of the operation
     * @return the success of the operation
     */
    boolean restoreDataset(String restorePath, String datasetName, ObjectNode responseNode) {
        ObjectNode response = OBJECT_MAPPER.createObjectNode();
        response.put(DATASET_NAME, datasetName);
        responseNode.set(datasetName, response);
        GraphDatasetHandle dataAccessPoint = getDataAccessPoint(datasetName);
        if (dataAccessPoint == null || dataAccessPoint.getDataService() == null) {
            LOG.error("[RESTORE] Cannot restore dataset {} - it does not exist", datasetName);
            response.put(REASON, datasetName + " does not exist");
            response.put(SUCCESS, false);
            return false;
        }
        // A restore rewinds the dataset's Kafka connectors to the backup's offsets, which is only possible once they are
        // consuming. Before ingest has started (startup compaction, lifecycle catch-up) the rewind would be skipped,
        // and the connectors would later resume from their pre-restore offsets: refuse rather than report success.
        List<String> notRunning = ingestPause.connectorsNotRunning(dataAccessPoint.getName());
        if (!notRunning.isEmpty()) {
            LOG.warn("[RESTORE] Cannot restore dataset {} yet - Kafka connectors {} are not consuming, so their "
                             + "offsets cannot be rewound", datasetName, notRunning);
            response.put(REASON, "Kafka ingest for " + notRunning + " has not started (or has stopped), so its "
                                    + "offsets cannot be rewound to the backup's; retry once ingest is running");
            response.put(SUCCESS, false);
            return false;
        }
        DatasetGraph dsg = dataAccessPoint.getDataService().getDataset();
        Optional<DatasetMaintenanceRegistry.MaintenanceHandle> maintenance =
                DatasetMaintenanceRegistry.begin(dsg, dataAccessPoint.getName(),
                                                 DatasetMaintenanceRegistry.MaintenanceOperation.RESTORE);
        if (maintenance.isEmpty()) {
            LOG.warn("[RESTORE] Skipping dataset {} - another maintenance operation is already in progress",
                     datasetName);
            response.put(REASON, "Another maintenance operation is already in progress.");
            response.put(SUCCESS, false);
            return false;
        }
        final DatasetGraphSwitchable markerTarget = maintenance.get().dataset();
        boolean markerWritten = false;

        LOG.info("[RESTORE] >>>> Starting restore of dataset {} from {}", datasetName, restorePath + "/" + datasetName);
        // Pause Kafka ingest for this dataset before touching the on-disk stores. The connectors writing into the
        // dataset are matched by name, as they may be registered under the dataset or one of its endpoints.
        DatasetIngestPause.Handle ingest = null;
        try {
            LOG.info("[RESTORE] Pausing Kafka ingest for {} before restore", dataAccessPoint.getName());
            ingest = ingestPause.pause(dataAccessPoint.getName(), KAFKA_PAUSE_TIMEOUT);
            if (!ingest.isIngestStopped()) {
                response.put(REASON, "Timed out after " + KAFKA_PAUSE_TIMEOUT
                                        + " waiting for Kafka projectors " + ingest.connectorNames()
                                        + " to reach a safe pause point; aborting restore");
                response.put(SUCCESS, false);
                return false;
            }
            // New requests have been rejected since the maintenance indicator was registered above, but any admitted
            // just before that are still reading the stores this restore is about to close and replace.  Wait for
            // them to finish rather than pulling the data out from underneath them.
            try {
                if (!DatasetMaintenanceRegistry.awaitRequests(maintenance.get(), REQUEST_DRAIN_TIMEOUT)) {
                    response.put(REASON, "Timed out after " + REQUEST_DRAIN_TIMEOUT
                                            + " waiting for in-flight requests on " + dataAccessPoint.getName()
                                            + " to finish; aborting restore");
                    response.put(SUCCESS, false);
                    return false;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                response.put(REASON, "Interrupted while waiting for in-flight requests on "
                                        + dataAccessPoint.getName() + " to finish; aborting restore");
                response.put(SUCCESS, false);
                return false;
            }
            // Record on disk that this dataset is being restored, BEFORE any of its stores are touched. The stores are
            // not all restored by the same mechanism so a service that dies part way through leaves the two out of
            // step. The marker is what says so afterwards.
            RestoreMarkerStore.begin(markerTarget, dataAccessPoint.getName(), backupIdOf(restorePath));
            markerWritten = true;
            // Hold a write transaction for the whole restore so that no update can be applied part way through it,
            // leaving the data and its security labels out of step.  The transaction is deliberately taken on the
            // dataset's *data* rather than on the labelled dataset itself -- see restoreLockTarget() for why.
            Txn.executeWrite(restoreLockTarget(dsg),
                             () -> applyRestoreMethods(response, dataAccessPoint, restorePath + "/" + datasetName));
        } catch (RuntimeException ex) {
            LOG.error("[RESTORE] Error while restoring dataset {}: {}", datasetName, ex.getMessage(), ex);
            response.put(REASON, ex.getMessage());
            response.put(SUCCESS, false);
        } finally {
            // ALWAYS resume Kafka ingest -- even if the restore threw
            try {
                if (ingest != null) {
                    LOG.info("[RESTORE] Resuming Kafka ingest for {} after restore", dataAccessPoint.getName());
                    ingest.close();
                }
            } finally {
                DatasetMaintenanceRegistry.end(maintenance.get());
            }
            final boolean succeeded = restoreSucceeded(response);
            if (markerWritten) {
                // Only a successful restore removes the marker: a restore that got part way and then failed has left
                // the dataset in the state the marker describes, whether the process survived to say so
                RestoreMarkerStore.complete(markerTarget, succeeded, restoreFailureReason(response));
            }
            if (succeeded) {
                LOG.info("[RESTORE] <<<< Finished restoring dataset {} SUCCESSFULLY", datasetName);
            } else {
                LOG.error("[RESTORE] <<<< Restore of dataset {} FAILED: {}", datasetName,
                          restoreFailureReason(response));
            }
        }
        return true;
    }

    /**
     * Determines whether a dataset's restore result represents a successful restore
     *
     * @param response Per-dataset restore result
     * @return True if the restore succeeded
     */
    private static boolean restoreSucceeded(ObjectNode response) {
        return response.path(SUCCESS).asBoolean(true) && response.path("tdb").path(SUCCESS).asBoolean(true);
    }

    /**
     * Extracts why a dataset's restore failed, for logging and for the record left on disk
     *
     * @param response Per-dataset restore result
     * @return A description of the failure
     */
    private static String restoreFailureReason(ObjectNode response) {
        return response.path(REASON)
                       .asText(response.path("tdb").path(REASON).asText("see operation result for details"));
    }

    /**
     * Extracts the backup identifier from the path a restore is reading, which is always the backup directory plus the
     * identifier
     *
     * @param restorePath Path being restored from
     * @return The backup identifier, or an empty string if it cannot be determined
     */
    private static String backupIdOf(String restorePath) {
        final Path fileName = Path.of(restorePath).getFileName();
        return fileName == null ? "" : fileName.toString();
    }

    /**
     * Restore the Triple store for a dataset with the given files.
     *
     * @param dataAccessPoint access to the dataset to recover
     * @param restorePath     the location of the recovery files
     * @param node            the results of the operation.
     */
    void restoreTDB(GraphDatasetHandle dataAccessPoint, String restorePath, ObjectNode node) {
        String tdbRestoreFile = restorePath + "/" + sanitiseName(dataAccessPoint.getName()) + BACKUP_SUFFIX + RDF_BACKUP_SUFFIX;
        node.put("restorePath", tdbRestoreFile);
        if (!checkPathExistsAndIsFile(tdbRestoreFile)) {
            node.put(REASON, "Restore file not found: " + tdbRestoreFile);
            node.put(SUCCESS, false);
        } else {
            try {
                // NB - Must be the same dataset the restore's write transaction was taken on, see
                //      restoreLockTarget(); going through the labelled dataset here would ask the labels store about
                //      a transaction it was deliberately never given
                final DatasetGraph dsg = restoreLockTarget(dataAccessPoint.getDataService().getDataset());
                executeRestoreTDB(dsg, tdbRestoreFile);
                node.put(SUCCESS, true);
            } catch (Exception e) {
                node.put(REASON, e.getMessage());
                node.put(SUCCESS, false);
            }
        }
    }

    /**
     * Finds the dataset graph that a restore should hold its write transaction on
     * <p>
     * A restore needs a write transaction held across <em>all</em> of the registered restore methods, so that no
     * update can be applied part way through and leave the data out of step with its security labels.  It must not,
     * however, hold that transaction on a labelled dataset: such a dataset propagates its transactions into the
     * security labels store, and restoring that store closes and reopens it underneath any transaction still open on
     * it.  For a RocksDB backed labels store that leaves the restoring thread holding a transaction on a database
     * that has already been freed, and the next use of it aborts the JVM.
     * </p>
     * <p>
     * So where the dataset is a wrapper that adds the security labels, the transaction is taken on what it wraps -
     * the data - which gives the same exclusion of concurrent writers without ever reaching the labels store.  The
     * unwrapping is verified rather than assumed: a single level is removed, and only if doing so actually drops the
     * labels store.  Any other arrangement is left alone and simply locked as-is.
     * </p>
     *
     * @param dsg Dataset to restore
     * @return Dataset to hold the restore's write transaction on, which may be {@code dsg} itself
     */
    DatasetGraph restoreLockTarget(DatasetGraph dsg) {
        if (dsg instanceof DatasetGraphWrapper wrapper) {
            final DatasetGraph wrapped = wrapper.getWrapped();
            if (wrapped != null && hasLabelsStore(dsg) && !hasLabelsStore(wrapped)) {
                return wrapped;
            }
        }
        return dsg;
    }

    /**
     * Determines whether the given dataset exposes a security labels store
     *
     * @param dsg Dataset
     * @return True if a labels store is available for the dataset, false otherwise
     */
    private boolean hasLabelsStore(DatasetGraph dsg) {
        return LabelsMaintenance.backupRestore(dataSecurityPlugin, dsg).isPresent();
    }

    /**
     * For all registered restore Consumers, apply the restore operation.
     * <p>
     * This runs inside a write transaction on the dataset's data, so that the whole restore is applied without any
     * update being interleaved with it.  That transaction is <strong>not</strong> held on the security labels store,
     * which must not be restored from inside a transaction on itself; see
     * {@link #registerMethods(String, TriConsumer, TriConsumer)} and {@link #restoreLockTarget(DatasetGraph)}.
     * </p>
     *
     * @param moduleJSON      JSON to update with details
     * @param dataAccessPoint access to the dataset to which to apply
     * @param restorePath     the path to restore from
     */
    public void applyRestoreMethods(ObjectNode moduleJSON, GraphDatasetHandle dataAccessPoint, String restorePath) {
        final DatasetGraphSwitchable markerTarget = markerTarget(dataAccessPoint);
        final DatasetGraph lockTarget = lockTarget(dataAccessPoint);
        // If a TDB restore fails it takes the shared write transaction with it (Txn.exec aborts and ends it), so
        // the triple store rolls back while a later consumer would still replace the labels files irreversibly:
        // the backup's labels over data that is no longer the backup's. Stop at the first one to lose the txn.
        final boolean transactional = lockTarget != null && lockTarget.isInTransaction();
        // Loop over an atomic copy, never the synchronized map itself: see restoreConsumerMap
        for (Map.Entry<String, TriConsumer<GraphDatasetHandle, String, ObjectNode>> entry : List.copyOf(restoreConsumerMap.entrySet())) {
            ObjectNode node = OBJECT_MAPPER.createObjectNode();
            String modRestorePath = restorePath + "/" + entry.getKey() + "/";
            node.put("folder", modRestorePath);
            if (!checkPathExistsAndIsDir(modRestorePath)) {
                node.put(REASON, "Restore path not found: " + modRestorePath);
                node.put(SUCCESS, false);
            } else {
                try {
                    entry.getValue().accept(dataAccessPoint, modRestorePath, node);
                } catch (RuntimeException | DataSecurityException e) {
                    node.put(REASON, e.getMessage());
                    node.put(SUCCESS, false);
                }
            }
            moduleJSON.set(entry.getKey(), node);
            if (node.path(SUCCESS).asBoolean(false)) {
                // Keep the on-disk record of how far the restore got up to date as each store is replaced
                RestoreMarkerStore.moduleRestored(markerTarget, entry.getKey());
            }
            if (transactional && !lockTarget.isInTransaction()) {
                LOG.error("[RESTORE] Abandoning the restore of {} after the {} module: its write transaction was "
                                  + "aborted, so no further store may be touched",
                          dataAccessPoint.getName(), entry.getKey());
                moduleJSON.put(REASON, "Restore abandoned after the " + entry.getKey()
                        + " module aborted the restore's transaction; the remaining stores were left alone");
                moduleJSON.put(SUCCESS, false);
                return;
            }
        }
    }

    /**
     * Finds the dataset whose transaction protects a restore, for checking that the transaction is still there
     *
     * @param dataAccessPoint Access point being restored, may be {@code null}
     * @return Dataset the restore's write transaction is held on, or {@code null} if there is none to check
     */
    private DatasetGraph lockTarget(GraphDatasetHandle dataAccessPoint) {
        if (dataAccessPoint == null || dataAccessPoint.getDataService() == null
                || dataAccessPoint.getDataService().getDataset() == null) {
            return null;
        }
        return restoreLockTarget(dataAccessPoint.getDataService().getDataset());
    }

    /**
     * Finds the dataset that a restore's on-disk marker belongs to, which is the TDB2 dataset underneath whatever
     * wrappers it has, since that is where the dataset's own files live
     *
     * @param dataAccessPoint Access point being restored, may be {@code null}
     * @return Dataset to record the restore against, or {@code null} if this server does not manage its files
     */
    private static DatasetGraphSwitchable markerTarget(GraphDatasetHandle dataAccessPoint) {
        if (dataAccessPoint == null || dataAccessPoint.getDataService() == null) {
            return null;
        }
        return DatasetMaintenanceRegistry.getManagedDataset(dataAccessPoint.getDataService().getDataset())
                                         .orElse(null);
    }

    /**
     * Restore the triple store
     *
     * @param dsg            dataset to recover
     * @param tdbRestoreFile the zipped file with te recovery data
     * @throws IOException if there's an issue.
     */
    void executeRestoreTDB(DatasetGraph dsg, String tdbRestoreFile) throws IOException {
        try (InputStream fis = new FileInputStream(tdbRestoreFile);
             InputStream gis = new GZIPInputStream(fis)) {
            Txn.executeWrite(dsg, () -> {
                dsg.clear();
                RDFParser.create()
                        .source(gis)
                        .labelToNode(dataSecurityPlugin.prepareLabelToNode())
                        .lang(NQUADS)
                        .parse(StreamRDFLib.dataset(dsg));
            });
        }
    }

    /**
     * Restore the underlying label store of the dataset
     *
     * @param dataAccessPoint access to the dataset
     * @param restorePath     the location of the recovery files
     * @param node            the results of the operation
     */
    void restoreLabelStore(GraphDatasetHandle dataAccessPoint, String restorePath, ObjectNode node) {
        final DatasetGraph datasetGraph = dataAccessPoint.getDataService().getDataset();
        final Optional<BackupRestoreCapable> capability = LabelsMaintenance.backupRestore(dataSecurityPlugin, datasetGraph);
        if (capability.isEmpty()) {
            // Nothing is touched in this case, which is the normal one for a deployment without ABAC, so the restore
            // must not be recorded as having started changing anything -- that would withhold every such dataset
            node.put(REASON, "No security labels restore store is available");
            node.put(SUCCESS, false);
            return;
        }
        // Restoring the labels store closes it, replaces its files and reopens it. No transaction covers that, so a
        // failure part way through leaves a store that is neither the old one nor the new one, and the dataset's data
        // may now be described by labels that do not belong to it. Record that this has begun BEFORE it begins, so
        // that a failure -- or the service dying here -- withholds the dataset rather than serving it mislabelled.
        RestoreMarkerStore.moduleStarted(markerTarget(dataAccessPoint), MODULE_LABELS);
        try {
            RestoreStatus status = capability.get().restore(RestoreConfig.builder().backupLocation(restorePath).build());
            node.put(SUCCESS, status.isSuccess());
            status.getErrorMessage().ifPresent(message -> node.put(REASON, message));
        } catch (Exception e) {
            node.put(REASON, e.getMessage());
            node.put(SUCCESS, false);
        }
    }

    /**
     * For the given ID, delete the recovery files
     *
     * @param deleteID the subdirectory containing the recovery files
     * @return an Object Node with the results
     */
    public ObjectNode deleteBackup(String deleteID) {
        ObjectNode response = OBJECT_MAPPER.createObjectNode();
        response.put("delete-id", deleteID);
        response.put("date", DateTimeUtils.nowAsString(DATE_FORMAT));

        if (!isValidBackupId(deleteID)) {
            response.put(REASON, "Invalid backup id");
            response.put(SUCCESS, false);
            return response;
        }

        Path backupRoot = Path.of(getBackUpDir()).toAbsolutePath().normalize();
        Path deletePathResolved = backupRoot.resolve(deleteID).normalize().toAbsolutePath();
        if (!deletePathResolved.startsWith(backupRoot)) {
            response.put(REASON, "Invalid backup path");
            response.put(SUCCESS, false);
            return response;
        }

        String deletePath = deletePathResolved.toString();
        response.put("deletePath", deletePath);
        if (!checkPathExistsAndIsDir(deletePath) &&
                !checkPathExistsAndIsFile(deletePath + JSON_INFO_SUFFIX) &&
                !checkPathExistsAndIsFile(deletePath + ZIP_SUFFIX) &&
                !checkPathExistsAndIsFile(deletePath + ZIP_SUFFIX + ENCRYPTION_SUFFIX)) {
            response.put(REASON, "Backup path unsuitable: " + deletePath);
            response.put(SUCCESS, false);
        } else {
            executeDeleteBackup(deletePath);
            executeDeleteBackup(deletePath + JSON_INFO_SUFFIX);
            executeDeleteBackup(deletePath + ZIP_SUFFIX);
            executeDeleteBackup(deletePath + ZIP_SUFFIX + ENCRYPTION_SUFFIX);
            deleteFilesRegEx(getBackUpDir(), deleteID + WILDCARD_REPORT_SUFFIX);
            response.put(SUCCESS, true);
        }
        return response;
    }

    /**
     * Validate all datasets or a specific dataset if specified
     *
     * @param validateParams   a String array of the request path parameters
     * @param shapeInputStream an Input Stream to the SHACL shape file to be used
     * @param response         the servlet response
     * @return an Object Node with the results
     */
    public ObjectNode validateBackup(final String[] validateParams, final InputStream shapeInputStream, final HttpServletResponse response) throws IOException {
        final Path backupBasePath = Path.of(getBackUpDir()).toAbsolutePath().normalize();
        final Path validatePathObj = backupBasePath.resolve(validateParams[0]).normalize();
        final String validatePath = validatePathObj.toString();
        final Model shapesModel = getShapeModel(shapeInputStream);
        final Graph shapesGraph = shapesModel.getGraph();
        final ObjectNode resultNode = OBJECT_MAPPER.createObjectNode();
        final String datasetName = (validateParams.length > 1) ? "/" + validateParams[1] : "";

        if (!validatePathObj.startsWith(backupBasePath)) {
            response.setStatus(HttpServletResponse.SC_BAD_REQUEST);
            resultNode.put(REASON, VALIDATION_PATH_UNSUITABLE + validatePath);
            resultNode.put(SUCCESS, false);
            return resultNode;
        }

        final Path zippedBackupPathObj = backupBasePath.resolve(validateParams[0] + ZIP_SUFFIX).normalize();
        if (!zippedBackupPathObj.startsWith(backupBasePath)) {
            response.setStatus(HttpServletResponse.SC_BAD_REQUEST);
            resultNode.put(REASON, VALIDATION_PATH_UNSUITABLE + zippedBackupPathObj);
            resultNode.put(SUCCESS, false);
            return resultNode;
        }

        final String zippedBackupPath = zippedBackupPathObj.toString();
        boolean decompressDir = false;
        if (checkPathExistsAndIsFile(zippedBackupPath)) {
            unzipDirectory(zippedBackupPath, validatePath);
            decompressDir = true;
        }
        if (!checkPathExistsAndIsDir(validatePath + datasetName)) {
            response.setStatus(HttpServletResponse.SC_NOT_FOUND);
            resultNode.put(REASON, VALIDATION_PATH_UNSUITABLE + validatePath + datasetName);
            resultNode.put(SUCCESS, false);
        } else {
            final Set<String> datasetDirs = listDirectories(validatePath, validateParams);
            resultNode.put(BACKUP_ID, validateParams[0]);
            resultNode.put("date", DateTimeUtils.nowAsString(DATE_FORMAT));
            resultNode.put("validate-path", validatePath + datasetName);
            final ObjectNode datasetResult = OBJECT_MAPPER.createObjectNode();
            for (String datasetDir : datasetDirs) {
                datasetResult.set(datasetDir, executeValidation(validatePath, datasetDir, shapesGraph));
            }
            resultNode.set("results", datasetResult);
        }
        if (decompressDir) {
            cleanupDirectory(validatePath);
        }
        return resultNode;
    }

    /**
     * Retrieve a SHACL validation report for a specific backup and dataset
     *
     * @param backupId    the back-up identifier
     * @param datasetName the dataset name
     * @return the SHACL validation report as a JSON String
     * @throws IOException If the report cannot be read
     */
    public ObjectNode getReport(final String backupId, final String datasetName, final HttpServletResponse response) throws IOException {
        final ObjectNode resultNode = OBJECT_MAPPER.createObjectNode();
        final String reportPathString = getBackUpDir() + "/" + backupId + "-" + datasetName + REPORT_SUFFIX;

        if (checkPathExistsAndIsFile(reportPathString)) {
            final Model model = RDFDataMgr.loadModel(reportPathString);
            try (final ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
                RDFDataMgr.write(baos, model, Lang.RDFJSON);
                resultNode.put(BACKUP_ID, backupId);
                resultNode.put(DATASET_NAME, datasetName);
                return resultNode.set("result", OBJECT_MAPPER.readValue(baos.toString(StandardCharsets.UTF_8), ObjectNode.class));
            }
        } else {
            response.setStatus(HttpServletResponse.SC_NOT_FOUND);
            resultNode.put(ERROR, "Invalid path or file: " + reportPathString);
            return resultNode;
        }
    }

    /**
     * Display detailed information about a backup
     *
     * @param backupId the back-up identifier
     */
    public ObjectNode getDetails(final String backupId) {
        final ObjectNode resultNode = OBJECT_MAPPER.createObjectNode();
        final String detailsPathString = getBackUpDir() + "/" + backupId;
        resultNode.put(BACKUP_ID, backupId);
        resultNode.put("details-path", detailsPathString);

        if (checkPathExistsAndIsFile(detailsPathString + ZIP_SUFFIX)) {
            try {
                // size
                long sizeInBytes = Files.size(Path.of(detailsPathString + ZIP_SUFFIX));
                resultNode.put("zip-size-in-bytes", sizeInBytes);
                resultNode.put("zip-size", FileUtils.byteCountToDisplaySize(sizeInBytes));

                // kafka state
                Optional<Map<String, Object>> kafkaState = readKafkaStateOffsetZip(detailsPathString + ZIP_SUFFIX);
                kafkaState.ifPresent(offsets -> resultNode.putPOJO("kafka-state", offsets));
                // times
                String jsonPath = getBackUpDir() + "/" + backupId + JSON_INFO_SUFFIX;
                Optional<ZonedDateTime> startTime = readTime(jsonPath, START_TIME);
                Optional<ZonedDateTime> endTime = readTime(jsonPath, END_TIME);
                startTime.ifPresent(time -> resultNode.put(START_TIME, time.toString()));
                endTime.ifPresent(time -> resultNode.put(END_TIME, time.toString()));
                if (startTime.isPresent() && endTime.isPresent()) {
                    Duration duration = Duration.between(startTime.get(), endTime.get());
                    resultNode.put("backup-duration", humanReadableDuration(duration));
                    resultNode.put("backup-duration-in-ms", duration.toMillis() );
                }
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        }
        return resultNode;
    }

    /**
     * Delete everything within the give directory
     *
     * @param deletePath path to delete
     */
    void executeDeleteBackup(String deletePath) {
        deleteDirectoryRecursively(new File(deletePath));
    }

    /**
     * Register both backup/restore methods to apply for the given key.
     * <p>
     * A restore consumer runs with a write transaction already held on the dataset's data, so it need not take one
     * itself in order to exclude concurrent updates.  That transaction is deliberately not held on any store the
     * consumer replaces wholesale: closing and reopening a store beneath a transaction that is still open on it
     * leaves that transaction dangling, which for a native store means a crash rather than an error.  A consumer that
     * replaces its own store must therefore be able to rely on not being called inside a transaction on it.  Backup
     * consumers are called without any transaction.
     * </p>
     *
     * @param key             the name of the module being backed up or restored.
     * @param backupConsumer  method that backs up the modules data
     * @param restoreConsumer method that recovers the module, which must manage its own transactions
     */
    public static void registerMethods(String key, TriConsumer<GraphDatasetHandle, String, ObjectNode> backupConsumer, TriConsumer<GraphDatasetHandle, String, ObjectNode> restoreConsumer) {
        registerMethod(backupConsumerMap, key, backupConsumer);
        registerMethod(restoreConsumerMap, key, restoreConsumer);
    }

    /**
     * Remove a given key from the both backup/restore methods registry.
     *
     * @param key the name of the module being backed up or restored.
     */
    public static void deRegisterMethods(String key) {
        deRegisterMethod(backupConsumerMap, key);
        deRegisterMethod(restoreConsumerMap, key);
    }


    /**
     * Strip out any prefix forward slashes and any other dangerous characters.
     *
     * @param name the dataset name
     * @return a cleaned up version or null if null.
     */
    public static String sanitiseName(String name) {
        if (null == name) {
            return "";
        }
        if (name.startsWith("/"))
            name=name.substring(1);

        if (name.endsWith("/"))
            name = name.substring(0, name.length() - 1);

        return name;
    }

    /**
     * Store a given method in the map by the given key
     *
     * @param map      the mapping of methods to store
     * @param key      the item for which the method is to be applied for
     * @param consumer the method itself
     */
    private static void registerMethod(Map<String, TriConsumer<GraphDatasetHandle, String, ObjectNode>> map, String key, TriConsumer<GraphDatasetHandle, String, ObjectNode> consumer) {
        map.put(key, consumer);
    }

    private static void deRegisterMethod(Map<String, TriConsumer<GraphDatasetHandle, String, ObjectNode>> map, String key) {
        map.remove(key);
    }

    private ObjectNode executeValidation(String validatePath, String datasetDir, Graph shapesGraph) {
        final ObjectNode response = OBJECT_MAPPER.createObjectNode();
        try {
            final Path source = Path.of(validatePath, datasetDir, "tdb", datasetDir + BACKUP_SUFFIX + RDF_BACKUP_SUFFIX);
            final List<Path> tempPaths = new ArrayList<>();

            final Graph dataGraph = RDFDataMgr.loadGraph(source.toString());
            final Shapes shapes = Shapes.parse(shapesGraph);

            final ValidationReport report = ShaclValidator.get().validate(shapes, dataGraph);
            writeValidationReport(report, datasetDir, Path.of(validatePath));
            cleanUp(tempPaths);
            response.put(SUCCESS, true);
        } catch (Exception ex) {
            response.put(REASON, (ex.getMessage() == null) ? ex.getClass().getName() : ex.getMessage());
            response.put(SUCCESS, false);
        }
        return response;
    }

    private Set<String> listDirectories(final String validatePath, String[] validateParams) throws IOException {
        try (Stream<Path> stream = Files.list(Path.of(validatePath))) {
            if (validateParams.length > 1) {
                return stream.filter(Files::isDirectory).map(Path::getFileName).map(Path::toString).filter(n -> n.equals(validateParams[1])).collect(Collectors.toSet());
            } else {
                return stream.filter(Files::isDirectory).map(Path::getFileName).map(Path::toString).collect(Collectors.toSet());
            }
        }
    }

    private Model getShapeModel(final InputStream shapeInputStream) {
        final Model model = ModelFactory.createDefaultModel();
        return model.read(shapeInputStream, null, "TTL");
    }

    private void writeValidationReport(final ValidationReport report, String dataset, Path sourcePath) throws IOException {
        Path reportPath = Path.of(sourcePath + "-" + dataset + REPORT_SUFFIX);
        try (final FileOutputStream fos = new FileOutputStream(reportPath.toString())) {
            RDFDataMgr.write(fos, report.getModel(), Lang.TTL);
        }
    }


    /**
     * Obtain the access point from the registry.
     * We do two passes - a straight check and one
     * using the sanitised name
     *
     * @param datasetName name
     * @return the access point
     */
    private GraphDatasetHandle getDataAccessPoint(String datasetName) {
        GraphDatasetHandle accessPoint = dapRegistry.get(datasetName);
        if (null != accessPoint) {
            return accessPoint;
        }
        for (GraphDatasetHandle accessPointToCheck : dapRegistry.accessPoints()) {
            if (sanitiseName(accessPointToCheck.getName()).equalsIgnoreCase(datasetName)) {
                return accessPointToCheck;
            }
        }
        return null;
    }

    /**
     * Compress the files generated into a single zipped file and write a complimentary metadata file.
     * If encryption is being used then also encrypt the zipped file.
     *
     * @param response JSON object returned to client calls (and used to write metadata)
     * @param dirPath  location of files to compress
     */
    private void compressAndStoreBackupMetadata(ObjectNode response, String dirPath) {
        final Path zipFilePath = zipDirectory(dirPath, dirPath + ZIP_SUFFIX, DELETE_GENERATED_FILES);
        if (encryptionUtils != null) {
            try {
                final Path encZipFilePath = Path.of(dirPath + ZIP_SUFFIX + ENCRYPTION_SUFFIX);
                final Path encZipPath = encryptionUtils.encryptFile(zipFilePath, encZipFilePath, keyPair.publicKeyUrl());
                LOG.debug("Successfully encrypted file: {} as {}", zipFilePath, encZipPath);
                Files.delete(zipFilePath);
            } catch (IOException | PGPException ex) {
                LOG.error("Failed to encrypt backup files", ex);
            }
        }
        ZonedDateTime endTime = ZonedDateTime.now(ZoneId.systemDefault());
        response.put(END_TIME, endTime.toString());
        writeObjectNodeToFile(response, dirPath + JSON_INFO_SUFFIX);
    }

    /**
     * A utility method that takes the duration and represents it in
     * a more easy to grasp format.
     * @param duration the number of milliseconds in question
     * @return a string representation in hours. minutes, seconds and milliseconds
     */
    public static String humanReadableDuration(Duration duration) {
        long hours = duration.toHours();
        long minutes = duration.toMinutes() % 60;
        long seconds = duration.toSeconds() % 60;
        long millis = duration.toMillis() % 1000;

        StringBuilder sb = new StringBuilder();
        if (hours > 0) sb.append(hours).append("h ");
        if (minutes > 0) sb.append(minutes).append("m ");
        if (seconds > 0) sb.append(seconds).append("s ");
        if (millis > 0 || sb.isEmpty()) sb.append(millis).append("ms");

        return sb.toString().trim();
    }


}
