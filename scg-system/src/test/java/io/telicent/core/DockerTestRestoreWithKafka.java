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
package io.telicent.core;

import io.telicent.LibTestsSCG;
import io.telicent.TestSmartCacheGraphIntegration;
import io.telicent.backup.utils.BackupUtils;
import io.telicent.smart.cache.configuration.Configurator;
import io.telicent.smart.cache.sources.TelicentHeaders;
import io.telicent.smart.cache.sources.kafka.BasicKafkaTestCluster;
import io.telicent.smart.cache.sources.kafka.KafkaTestCluster;
import io.telicent.smart.cache.sources.kafka.config.KafkaConfiguration;
import org.apache.jena.atlas.lib.FileOps;
import org.apache.jena.fuseki.main.FusekiServer;
import org.apache.jena.fuseki.system.FusekiLogging;
import org.apache.jena.sparql.exec.http.QueryExecHTTPBuilder;
import org.apache.jena.sparql.exec.http.UpdateExecHTTPBuilder;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

import static io.telicent.TestJwtServletAuth.makeAuthPOSTCallWithPath;
import static io.telicent.backup.utils.JsonFileUtils.OBJECT_MAPPER;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End to end restore of a dataset fed by a real Kafka connector: both the pre-restore check's pause and the restore's
 * own pause must go through against a real projector. Failure paths can't be set up reliably here, so they are covered
 * by {@code TestRestoreWithKafkaPause}.
 */
public class DockerTestRestoreWithKafka {

    private static final String DIR = "target/databases";
    private static final String DATASET_NAME = "ds";
    private static final String SCG_CQRS_CONFIG = "config-cqrs.ttl";
    /** The connector's offset state file, as configured by {@link #SCG_CQRS_CONFIG} */
    private static final String STATE_FILE = "target/cqrs.state";
    private static final String USER = "u1";
    private static final String LABEL = "employee";
    private static final String COUNT_QUERY_TEMPLATE =
            "SELECT * WHERE { <https://example.org/s> <https://example.org/p> \"%s\" }";

    private static KafkaTestCluster KAFKA;
    private static int CONSUMER_ID = 0;

    @TempDir
    Path backupDirectory;
    private String previousBackupDirectory;
    private FusekiServer server;

    @BeforeAll
    static void setupFuseki() throws Exception {
        FileOps.ensureDir(DIR);
        FileOps.clearAll(DIR);
        FusekiLogging.setLogging();
        LibTestsSCG.setupAuthentication();
        LibTestsSCG.disableInitialCompaction();
        LibTestsSCG.enableBackups();
    }

    @AfterAll
    static void teardownKafka() throws Exception {
        try {
            if (KAFKA != null) {
                KAFKA.teardown();
                KAFKA = null;
            }
        } finally {
            LibTestsSCG.teardownAuthentication();
            // Don't leak backups being enabled into test classes run later in the same JVM
            Configurator.reset();
        }
    }

    @BeforeEach
    void setup() throws IOException {
        // A restore also restores the connector's Kafka offsets, taking the HIGHEST offset recorded for each partition
        // across every consumer group in the backed up state file. That file (shared with other tests, and kept
        // between runs) holds offsets from earlier runs against topics that have since been recreated, which would
        // send the consumer past the end of this run's fresh topic. So start from a clean one.
        Files.deleteIfExists(Path.of(STATE_FILE));
        if (KAFKA == null) {
            KAFKA = new BasicKafkaTestCluster();
            KAFKA.setup();
        } else {
            KAFKA.resetTestTopic();
        }
        System.setProperty(KafkaConfiguration.CONSUMER_GROUP, "restore-consumer-" + (++CONSUMER_ID));
        System.setProperty(KafkaConfiguration.BOOTSTRAP_SERVERS, KAFKA.getBootstrapServers());
        previousBackupDirectory = BackupUtils.dirBackups;
        BackupUtils.dirBackups = backupDirectory.toString();
    }

    @AfterEach
    void teardown() {
        try {
            if (server != null) {
                server.stop();
                server = null;
            }
        } finally {
            BackupUtils.dirBackups = previousBackupDirectory;
            System.clearProperty(KafkaConfiguration.BOOTSTRAP_SERVERS);
            System.clearProperty(KafkaConfiguration.CONSUMER_GROUP);
        }
    }

    @Test
    void givenDatasetFedByKafka_whenRestoreBackup_thenRollbackPointTakenAndDatasetRestored() throws Exception {
        // Given
        // data ingested through Kafka, then backed up
        server = TestSmartCacheGraphIntegration.launchServer(SCG_CQRS_CONFIG);

        // When
        // restoring it, through the endpoint, while the connector is live
        Map<?, ?> restore = backupAndRestore();

        // Then
        // the pre-restore probe pause and the real pause both went through against the real projector, so a
        // rollback point was taken and the dataset restored
        assertEquals(true, restore.get("success"), () -> "Restore should succeed: " + restore);
        assertNotNull(restore.get("rollback-point-backup-id"), () -> "Rollback point expected: " + restore);
        assertTrue(((Map<?, ?>) restore.get("backup-success")).containsKey(DATASET_NAME),
                   () -> "Rollback point should cover " + DATASET_NAME + ": " + restore);
    }

    /**
     * Disabled: restoring Kafka offsets while ingest is paused can kill the projector thread ({@code Projector Driver
     * aborting due to error: null}), silently stopping ingest. It's a timing-dependent bug in {@code KafkaEventSource} /
     * {@code ProjectorDriver}, not in the restore: it also happens without the pre-restore checks, and shows up when
     * this runs after {@code DockerTestDistributionLifecycleMalformedEvent}. Re-enable once that's fixed.
     */
    @Test
    @Disabled("Kafka library bug: restoring offsets while paused can abort the projector, see Javadoc")
    void givenDatasetFedByKafka_whenRestoreBackup_thenIngestResumesAfterwards() throws Exception {
        // Given
        server = TestSmartCacheGraphIntegration.launchServer(SCG_CQRS_CONFIG);
        Map<?, ?> restore = backupAndRestore();
        assertEquals(true, restore.get("success"), () -> "Restore should succeed: " + restore);

        // When
        // new data is sent through Kafka after the restore
        insertViaKafka("after-restore");

        // Then
        // it is applied, i.e. ingest was resumed after both the probe pause and the restore's own pause
        awaitVisible("after-restore");
    }

    /**
     * Ingests some data through Kafka, backs the dataset up, then restores that backup through the endpoint
     *
     * @return Restore response
     */
    private Map<?, ?> backupAndRestore() throws IOException {
        insertViaKafka("before-backup");
        awaitVisible("before-backup");
        Map<?, ?> backup = post("$/backups/create/" + DATASET_NAME);
        Object backupId = backup.get("backup-id");
        assertNotNull(backupId, "Backup should have an id: " + backup);
        return post("$/backups/restore/" + backupId);
    }

    private void insertViaKafka(String value) {
        UpdateExecHTTPBuilder.create()
                             .endpoint(server.datasetURL(DATASET_NAME) + "/update")
                             .update("INSERT DATA { <https://example.org/s> <https://example.org/p> \"" + value
                                     + "\" . }")
                             .httpHeader(LibTestsSCG.tokenHeader(),
                                         LibTestsSCG.tokenHeaderValue(LibTestsSCG.tokenForUser(USER, DATASET_NAME)))
                             .httpHeader(TelicentHeaders.SECURITY_LABEL, LABEL)
                             .execute();
    }

    private void awaitVisible(String value) {
        String token = LibTestsSCG.tokenForUser(USER, DATASET_NAME);
        Awaitility.await()
                  .pollInterval(Duration.ofMillis(500))
                  .atMost(Duration.ofSeconds(20))
                  .until(() -> QueryExecHTTPBuilder.service(server.datasetURL(DATASET_NAME) + "/query")
                                                   .query(String.format(COUNT_QUERY_TEMPLATE, value))
                                                   .httpHeader(LibTestsSCG.tokenHeader(),
                                                               LibTestsSCG.tokenHeaderValue(token))
                                                   .select()
                                                   .rewindable()
                                                   .size() == 1);
    }

    private Map<?, ?> post(String path) throws IOException {
        HttpResponse<InputStream> response = makeAuthPOSTCallWithPath(server, path, "test");
        Map<?, ?> body;
        try (InputStream in = response.body()) {
            body = OBJECT_MAPPER.readValue(in, Map.class);
        }
        assertEquals(200, response.statusCode(), () -> path + " failed: " + body);
        return body;
    }
}
