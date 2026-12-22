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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.telicent.smart.cache.sources.kafka.KafkaEventSource;
import org.apache.jena.fuseki.kafka.FKRegistry;
import org.apache.jena.fuseki.kafka.FKS;
import org.apache.jena.fuseki.server.DataAccessPoint;
import org.apache.jena.fuseki.server.DataService;
import org.apache.jena.fuseki.server.Endpoint;
import org.apache.jena.kafka.KConnectorDesc;
import org.apache.jena.kafka.common.FusekiOffsetStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static io.telicent.backup.utils.JsonFileUtils.OBJECT_MAPPER;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

public class TestFusekiKafkaSCG {

    FMod_FusekiKafkaSCG cut = new FMod_FusekiKafkaSCG();

    private final List<Map.Entry<List<String>, KConnectorDesc>> registrations = new ArrayList<>();

    /**
     * Registers a connector with Fuseki Kafka's registry, as Fuseki Kafka does when it starts a connector
     */
    private void register(KConnectorDesc connector, String... topics) {
        List<String> topicList = topics.length > 0 ? List.of(topics) : List.of("topic-" + registrations.size());
        FKRegistry.get().register(topicList, connector);
        registrations.add(Map.entry(topicList, connector));
    }

    /**
     * These tests register connectors without starting them, so Fuseki Kafka has no drivers for them; treat every
     * connector as running unless a test says otherwise
     */
    @BeforeEach
    public void treatConnectorsAsRunning() {
        FMod_FusekiKafkaSCG.ACTIVE_DRIVER.set(name -> true);
        FMod_FusekiKafkaSCG.prepareOffsetReset = (connector, offsets) -> timeout ->
                FKS.restoreOffsetForDataset(connector.getDatasetName(), offsets);
    }

    @AfterEach
    public void unregisterConnectors() {
        FMod_FusekiKafkaSCG.ACTIVE_DRIVER.set(FMod_FusekiKafkaSCG::hasActiveDriver);
        FMod_FusekiKafkaSCG.prepareOffsetReset = FMod_FusekiKafkaSCG.COMPLETION_AWARE_RESET;
        registrations.forEach(r -> FKRegistry.get().unregister(r.getKey(), r.getValue()));
        registrations.clear();
    }

    /** Writes a valid saved Kafka state for a connector, as a backup would hold it */
    private static void writeState(Path dir, String fileName, String datasetName) throws IOException {
        File stateFile = new File(dir.toString(), fileName);
        assertTrue(stateFile.createNewFile());
        stateFile.deleteOnExit();
        FusekiOffsetStore store = FusekiOffsetStore.builder()
                                                   .stateFile(stateFile)
                                                   .datasetName(datasetName)
                                                   .consumerGroup("group")
                                                   .build();
        store.saveOffset(KafkaEventSource.externalOffsetStoreKey("knowledge-lab-v2", 0, "group"), 2227);
        store.close();
    }

    @Test
    public void test_restoreKafka_connectorWithoutRunningDriver_failsBeforeAnyReset() throws IOException {
        // given: two connectors with valid saved state, but only the first has a running driver
        Path tempDir = Files.createTempDirectory("test_restore_no_driver");
        tempDir.toFile().deleteOnExit();
        writeState(tempDir, "matchingdataset.json", "/matchingdataset");
        writeState(tempDir, "matchingdataset_upload.json", "/matchingdataset");
        KConnectorDesc running = mock(KConnectorDesc.class);
        when(running.getDatasetName()).thenReturn("/matchingdataset");
        when(running.getConsumerGroupId()).thenReturn("group");
        KConnectorDesc stopped = mock(KConnectorDesc.class);
        when(stopped.getDatasetName()).thenReturn("/matchingdataset/upload");
        when(stopped.getConsumerGroupId()).thenReturn("group");
        register(running);
        register(stopped);
        FMod_FusekiKafkaSCG.ACTIVE_DRIVER.set("/matchingdataset"::equals);

        DataAccessPoint mockDataAccessPoint = mock(DataAccessPoint.class);
        DataService mockDataService = mock(DataService.class);
        when(mockDataAccessPoint.getDataService()).thenReturn(mockDataService);
        Endpoint mockEndpoint = mock(Endpoint.class);
        when(mockEndpoint.getName()).thenReturn("upload");
        when(mockDataService.getEndpoints()).thenReturn(List.of(mockEndpoint));
        when(mockDataAccessPoint.getName()).thenReturn("/matchingdataset");

        try (MockedStatic<FKS> fks = mockStatic(FKS.class)) {
            // when
            ObjectNode node = OBJECT_MAPPER.createObjectNode();
            cut.restoreKafka(mockDataAccessPoint, tempDir.toString(), node);

            // then: nothing was reset, not even the connector that is running, and the module failed
            fks.verify(() -> FKS.restoreOffsetForDataset(any(), any()), never());
            assertFalse(node.path("success").asBoolean(true), node.toString());
            assertTrue(node.path("reason").asText().contains("no running driver"), node.toString());
        }
    }

    @Test
    public void test_hasActiveDriver_readsFusekiKafkasDrivers() {
        // Fails closed (throws) if Fuseki Kafka's driver map can no longer be read, e.g. after a library upgrade
        assertFalse(FMod_FusekiKafkaSCG.hasActiveDriver("/no-connector-for-this-dataset"));
    }

    @Test
    public void test_backupKafka_emptyConnectors() {
        // given
        String dataset = "missing dataset";
        DataAccessPoint mockDataAccessPoint = mock(DataAccessPoint.class);
        DataService mockDataService = mock(DataService.class);
        when(mockDataAccessPoint.getDataService()).thenReturn(mockDataService);
        when(mockDataService.getEndpoints()).thenReturn(List.of());
        when(mockDataAccessPoint.getName()).thenReturn(dataset);

        // when
        ObjectNode node = OBJECT_MAPPER.createObjectNode();
        cut.backupKafka(mockDataAccessPoint, "path doesn't matter", node);

        // then
        assertFalse(node.isEmpty());
        assertTrue(node.has(dataset));
        assertTrue(node.get(dataset).isEmpty());
    }

    @Test
    public void test_backupKafka_noMatches() {
        // given
        String dataset = "missing dataset";
        DataAccessPoint mockDataAccessPoint = mock(DataAccessPoint.class);
        DataService mockDataService = mock(DataService.class);
        when(mockDataAccessPoint.getDataService()).thenReturn(mockDataService);
        Endpoint mockEndpoint = mock(Endpoint.class);
        when(mockEndpoint.getName()).thenReturn("cantmatch");
        Endpoint mockEndpoint2 = mock(Endpoint.class);
        when(mockEndpoint2.getName()).thenReturn("wontmatch");
        when(mockDataService.getEndpoints()).thenReturn(List.of(mockEndpoint, mockEndpoint2));
        when(mockDataAccessPoint.getName()).thenReturn(dataset);

        // when
        ObjectNode node = OBJECT_MAPPER.createObjectNode();
        cut.backupKafka(mockDataAccessPoint, "path doesn't matter", node);

        // then
        assertFalse(node.isEmpty());
        assertTrue(node.has(dataset));
        assertTrue(node.get(dataset).isEmpty());
    }


    @Test
    public void test_backupKafka_happyPath() throws IOException {
        // given
        Path tempDir = Files.createTempDirectory("test_backup_dir");
        tempDir.toFile().deleteOnExit();
        File stateFile = new File(tempDir.toString(), "kafka.state");
        assertTrue(stateFile.createNewFile());
        stateFile.deleteOnExit();

        String jsonString = """
                {
                  "dataset" : "/matchingdataset" ,
                  "offsets" : {
                    "test": 18723
                  }
                }
                """;

        try (BufferedWriter writer = new BufferedWriter(new FileWriter(stateFile))) {
            writer.write(jsonString);
        }

        ObjectNode node = OBJECT_MAPPER.createObjectNode();

        String localPath = "/matchingdataset/sendkafka";

        KConnectorDesc mockDesc = mock(KConnectorDesc.class);
        when(mockDesc.getStateFile()).thenReturn(stateFile.getAbsolutePath());
        when(mockDesc.getDatasetName()).thenReturn(localPath);

        register(mockDesc);

        DataAccessPoint mockDataAccessPoint = mock(DataAccessPoint.class);
        DataService mockDataService = mock(DataService.class);
        when(mockDataAccessPoint.getDataService()).thenReturn(mockDataService);
        Endpoint mockEndpoint = mock(Endpoint.class);
        when(mockEndpoint.getName()).thenReturn("sendkafka");
        when(mockDataService.getEndpoints()).thenReturn(List.of(mockEndpoint));
        when(mockDataAccessPoint.getName()).thenReturn("/matchingdataset");

        // when
        cut.backupKafka(mockDataAccessPoint, tempDir.toString(), node);

        // then
        assertFalse(node.isEmpty());
        assertTrue(node.has("/matchingdataset"));
        assertTrue(node.get("/matchingdataset").isArray());
        JsonNode listNode = node.get("/matchingdataset");
        assertEquals(1, listNode.size());
        JsonNode entryNode = listNode.get(0);
        assertTrue(entryNode.has("success"));
        assertTrue(entryNode.get("success").asBoolean());
        assertFalse(entryNode.has("reason"));
        assertTrue(entryNode.has("name"));
        assertTrue(entryNode.get("name").isTextual());
        assertEquals("matchingdataset_sendkafka", entryNode.get("name").asText());
        File copiedFile = new File(tempDir.toString(), "matchingdataset_sendkafka.json");
        assertTrue(copiedFile.exists());

    }

    @Test
    public void test_backupKafka_happyPath_multipleMatch() throws IOException {
        // given
        Path tempDir = Files.createTempDirectory("test_backup_dir");
        tempDir.toFile().deleteOnExit();
        File stateFile = new File(tempDir.toString(), "kafka.state");
        assertTrue(stateFile.createNewFile());
        stateFile.deleteOnExit();

        File stateFile2 = new File(tempDir.toString(), "kafka2.state");
        assertTrue(stateFile2.createNewFile());
        stateFile2.deleteOnExit();


        String jsonString = """
                {
                  "dataset" : "/matchingdataset" ,
                  "offsets" : {
                    "test": 18723
                  }
                }
                """;

        try (BufferedWriter writer = new BufferedWriter(new FileWriter(stateFile))) {
            writer.write(jsonString);
        }

        try (BufferedWriter writer = new BufferedWriter(new FileWriter(stateFile2))) {
            writer.write(jsonString);
        }

        String localPath = "/matchingdataset/upload";
        String localPath2 = "/matchingdataset/different_upload";

        KConnectorDesc mockDesc = mock(KConnectorDesc.class);
        when(mockDesc.getStateFile()).thenReturn(stateFile.getAbsolutePath());
        when(mockDesc.getDatasetName()).thenReturn(localPath);
        KConnectorDesc mockDesc2 = mock(KConnectorDesc.class);
        when(mockDesc2.getStateFile()).thenReturn(stateFile.getAbsolutePath());
        when(mockDesc2.getDatasetName()).thenReturn(localPath2);

        register(mockDesc);
        register(mockDesc2);

        String dataset = "/matchingdataset";
        DataAccessPoint mockDataAccessPoint = mock(DataAccessPoint.class);
        DataService mockDataService = mock(DataService.class);
        when(mockDataAccessPoint.getDataService()).thenReturn(mockDataService);
        Endpoint mockEndpoint = mock(Endpoint.class);
        when(mockEndpoint.getName()).thenReturn("upload");
        Endpoint mockEndpoint2 = mock(Endpoint.class);
        when(mockEndpoint2.getName()).thenReturn("missing");
        Endpoint mockEndpoint3 = mock(Endpoint.class);
        when(mockEndpoint3.getName()).thenReturn("different_upload");
        when(mockDataService.getEndpoints()).thenReturn(List.of(mockEndpoint, mockEndpoint2, mockEndpoint3));
        when(mockDataAccessPoint.getName()).thenReturn(dataset);

        // when
        ObjectNode node = OBJECT_MAPPER.createObjectNode();
        cut.backupKafka(mockDataAccessPoint, tempDir.toString(), node);

        // then
        assertFalse(node.isEmpty());
        assertTrue(node.has(dataset));
        assertFalse(node.get(dataset).isEmpty());
        ArrayNode listNode = node.withArrayProperty(dataset);
        assertEquals(2, listNode.size());
        for (int i = 0; i < listNode.size(); i++) {
            JsonNode entryNode = listNode.get(i);
            assertTrue(entryNode.isObject());
            assertTrue(entryNode.has("success"));
            assertFalse(entryNode.has("reason"));
            assertTrue(entryNode.get("success").asBoolean());
            assertTrue(entryNode.has("name"));
            assertTrue(entryNode.get("name").isTextual());
        }
        File copiedFile = new File(tempDir.toString(), "matchingdataset_upload.json");
        assertTrue(copiedFile.exists());
        File copiedFile2 = new File(tempDir.toString(), "matchingdataset_different_upload.json");
        assertTrue(copiedFile2.exists());
    }

    @Test
    public void test_restoreKafka_emptyConnectors() {
        // given
        String dataset = "missing dataset";
        DataAccessPoint mockDataAccessPoint = mock(DataAccessPoint.class);
        DataService mockDataService = mock(DataService.class);
        when(mockDataAccessPoint.getDataService()).thenReturn(mockDataService);
        when(mockDataService.getEndpoints()).thenReturn(List.of());
        when(mockDataAccessPoint.getName()).thenReturn(dataset);

        // when
        ObjectNode node = OBJECT_MAPPER.createObjectNode();
        cut.restoreKafka(mockDataAccessPoint, "path doesn't matter", node);

        // then
        assertFalse(node.isEmpty());
        assertTrue(node.has(dataset));
        assertTrue(node.get(dataset).isEmpty());
        assertTrue(node.path("success").asBoolean(false), "No connectors means nothing failed");
    }

    @Test
    public void test_restoreKafka_noMatches() {
        // given
        String dataset = "missing dataset";
        DataAccessPoint mockDataAccessPoint = mock(DataAccessPoint.class);
        DataService mockDataService = mock(DataService.class);
        when(mockDataAccessPoint.getDataService()).thenReturn(mockDataService);
        Endpoint mockEndpoint = mock(Endpoint.class);
        when(mockEndpoint.getName()).thenReturn("wontmatch");
        Endpoint mockEndpoint2 = mock(Endpoint.class);
        when(mockEndpoint2.getName()).thenReturn("cantmatch");
        when(mockDataService.getEndpoints()).thenReturn(List.of(mockEndpoint, mockEndpoint2));
        when(mockDataAccessPoint.getName()).thenReturn(dataset);

        // when
        ObjectNode node = OBJECT_MAPPER.createObjectNode();
        cut.restoreKafka(mockDataAccessPoint, "path doesn't matter", node);

        // then
        assertFalse(node.isEmpty());
        assertTrue(node.has(dataset));
        assertTrue(node.get(dataset).isEmpty());
        assertTrue(node.path("success").asBoolean(false), "No connectors means nothing failed");
    }


    @Test
    public void test_restoreKafka_fileDoesntExist() throws IOException {
        // given
        Path tempDir = Files.createTempDirectory("test_restore_dir");
        tempDir.toFile().deleteOnExit();

        ObjectNode node = OBJECT_MAPPER.createObjectNode();
        KConnectorDesc mockDesc = mock(KConnectorDesc.class);

        String dataset = "/matchingdataset";
        when(mockDesc.getDatasetName()).thenReturn(dataset);

        register(mockDesc);

        DataAccessPoint mockDataAccessPoint = mock(DataAccessPoint.class);
        DataService mockDataService = mock(DataService.class);
        when(mockDataAccessPoint.getDataService()).thenReturn(mockDataService);
        when(mockDataService.getEndpoints()).thenReturn(List.of());
        when(mockDataAccessPoint.getName()).thenReturn(dataset);

        // when
        cut.restoreKafka(mockDataAccessPoint, tempDir.toString(), node);

        // then
        assertFalse(node.isEmpty());
        assertTrue(node.has(dataset));
        JsonNode listNode = node.get(dataset);
        assertFalse(listNode.isEmpty());
        assertTrue(listNode.isArray());
        JsonNode entryNode = listNode.get(0);
        assertTrue(entryNode.has("success"));
        assertFalse(entryNode.get("success").asBoolean());
        assertTrue(entryNode.has("reason"));
        assertTrue(entryNode.get("reason").asText().startsWith("Unable to restore Kafka for dataset"));
        assertFalse(node.path("success").asBoolean(true), "A connector that failed fails the module");
        assertEquals(entryNode.get("reason").asText(), node.path("reason").asText());
    }

    @Test
    public void test_restoreKafka_happyPath_legacyStateFile() throws IOException {
        // given
        Path tempDir = Files.createTempDirectory("test_restore_dir2");
        tempDir.toFile().deleteOnExit();

        File stateFile = new File(tempDir.toString(), "matchingdataset_upload.json");
        assertTrue(stateFile.createNewFile());
        stateFile.deleteOnExit();

        String jsonString = """
                {
                  "dataset" : "/matchingdataset" ,
                  "endpoint" : "" ,
                  "topic" : "test" ,
                  "offset" : 18723
                }
                """;

        try (BufferedWriter writer = new BufferedWriter(new FileWriter(stateFile))) {
            writer.write(jsonString);
        }

        ObjectNode node = OBJECT_MAPPER.createObjectNode();
        KConnectorDesc mockDesc = mock(KConnectorDesc.class);
        String localPath = "/matchingdataset/upload";
        when(mockDesc.getDatasetName()).thenReturn(localPath);
        when(mockDesc.getConsumerGroupId()).thenReturn("group");

        register(mockDesc);

        DataAccessPoint mockDataAccessPoint = mock(DataAccessPoint.class);
        DataService mockDataService = mock(DataService.class);
        when(mockDataAccessPoint.getDataService()).thenReturn(mockDataService);
        Endpoint mockEndpoint = mock(Endpoint.class);
        when(mockEndpoint.getName()).thenReturn("upload");
        when(mockDataService.getEndpoints()).thenReturn(List.of(mockEndpoint));
        when(mockDataAccessPoint.getName()).thenReturn("/matchingdataset");

        // when
        cut.restoreKafka(mockDataAccessPoint, tempDir.toString(), node);

        // then
        assertFalse(node.isEmpty());
        assertTrue(node.path("success").asBoolean(false));
        assertTrue(node.has("/matchingdataset"));
        assertTrue(node.get("/matchingdataset").isArray());
        JsonNode listNode = node.get("/matchingdataset");
        assertEquals(1, listNode.size());
        JsonNode entryNode = listNode.get(0);
        assertTrue(entryNode.has("success"));
        assertTrue(entryNode.get("success").asBoolean());
        assertFalse(entryNode.has("reason"));
    }

    @Test
    public void test_restoreKafka_happyPath_2xStateFile() throws IOException {
        // given
        Path tempDir = Files.createTempDirectory("test_restore_dir2");
        tempDir.toFile().deleteOnExit();

        File stateFile = new File(tempDir.toString(), "matchingdataset_upload.json");
        assertTrue(stateFile.createNewFile());
        stateFile.deleteOnExit();

        FusekiOffsetStore store = FusekiOffsetStore.builder()
                                                   .stateFile(stateFile)
                                                   .datasetName("/matchingdataset")
                                                   .consumerGroup("group")
                                                   .build();
        store.saveOffset(KafkaEventSource.externalOffsetStoreKey("test", 0, "group"), 18723);
        store.close();

        ObjectNode node = OBJECT_MAPPER.createObjectNode();
        KConnectorDesc mockDesc = mock(KConnectorDesc.class);
        String localPath = "/matchingdataset/upload";
        when(mockDesc.getDatasetName()).thenReturn(localPath);
        when(mockDesc.getConsumerGroupId()).thenReturn("group");

        register(mockDesc);

        DataAccessPoint mockDataAccessPoint = mock(DataAccessPoint.class);
        DataService mockDataService = mock(DataService.class);
        when(mockDataAccessPoint.getDataService()).thenReturn(mockDataService);
        Endpoint mockEndpoint = mock(Endpoint.class);
        when(mockEndpoint.getName()).thenReturn("upload");
        when(mockDataService.getEndpoints()).thenReturn(List.of(mockEndpoint));
        when(mockDataAccessPoint.getName()).thenReturn("/matchingdataset");

        // when
        cut.restoreKafka(mockDataAccessPoint, tempDir.toString(), node);

        // then
        assertFalse(node.isEmpty());
        assertTrue(node.path("success").asBoolean(false));
        assertTrue(node.has("/matchingdataset"));
        assertTrue(node.get("/matchingdataset").isArray());
        JsonNode listNode = node.get("/matchingdataset");
        assertEquals(1, listNode.size());
        JsonNode entryNode = listNode.get(0);
        assertTrue(entryNode.has("success"));
        assertTrue(entryNode.get("success").asBoolean());
        assertFalse(entryNode.has("reason"));
    }

    @Test
    public void test_restoreKafka_happyPath_multipleMatches_legacyStateFile() throws IOException {
        // given
        Path tempDir = Files.createTempDirectory("test_restore_dir2");
        tempDir.toFile().deleteOnExit();

        File stateFile = new File(tempDir.toString(), "matchingdataset_upload.json");
        assertTrue(stateFile.createNewFile());
        stateFile.deleteOnExit();

        File stateFile2 = new File(tempDir.toString(), "matchingdataset_different_upload.json");
        assertTrue(stateFile2.createNewFile());
        stateFile2.deleteOnExit();

        String jsonString = """
                {
                  "dataset" : "/matchingdataset" ,
                  "endpoint" : "" ,
                  "topic" : "test" ,
                  "offset" : 18723
                }
                """;

        try (BufferedWriter writer = new BufferedWriter(new FileWriter(stateFile))) {
            writer.write(jsonString);
        }

        try (BufferedWriter writer = new BufferedWriter(new FileWriter(stateFile2))) {
            writer.write(jsonString);
        }

        ObjectNode node = OBJECT_MAPPER.createObjectNode();
        KConnectorDesc mockDesc = mock(KConnectorDesc.class);
        String localPath = "/matchingdataset/upload";
        when(mockDesc.getDatasetName()).thenReturn(localPath);
        when(mockDesc.getConsumerGroupId()).thenReturn("group1");
        KConnectorDesc mockDesc2 = mock(KConnectorDesc.class);
        String localPath2 = "/matchingdataset/different_upload";
        when(mockDesc2.getDatasetName()).thenReturn(localPath2);
        when(mockDesc2.getConsumerGroupId()).thenReturn("group2");

        register(mockDesc);
        register(mockDesc2);

        DataAccessPoint mockDataAccessPoint = mock(DataAccessPoint.class);
        DataService mockDataService = mock(DataService.class);
        when(mockDataAccessPoint.getDataService()).thenReturn(mockDataService);
        Endpoint mockEndpoint = mock(Endpoint.class);
        when(mockEndpoint.getName()).thenReturn("upload");
        Endpoint mockEndpoint2 = mock(Endpoint.class);
        when(mockEndpoint2.getName()).thenReturn("different_upload");
        Endpoint mockEndpoint3 = mock(Endpoint.class);
        when(mockEndpoint3.getName()).thenReturn("no match");
        when(mockDataService.getEndpoints()).thenReturn(List.of(mockEndpoint, mockEndpoint2, mockEndpoint3));
        when(mockDataAccessPoint.getName()).thenReturn("/matchingdataset");

        // when
        cut.restoreKafka(mockDataAccessPoint, tempDir.toString(), node);

        // then
        assertFalse(node.isEmpty());
        assertTrue(node.path("success").asBoolean(false));
        assertTrue(node.has("/matchingdataset"));
        assertTrue(node.get("/matchingdataset").isArray());
        JsonNode listNode = node.get("/matchingdataset");
        assertEquals(2, listNode.size());
        JsonNode entryNode1 = listNode.get(0);
        assertFalse(entryNode1.isNull());
        assertTrue(entryNode1.has("success"));
        assertTrue(entryNode1.get("success").asBoolean());
        assertFalse(entryNode1.has("reason"));
        JsonNode entryNode2 = listNode.get(1);
        assertFalse(entryNode2.isNull());
        assertTrue(entryNode2.has("success"));
        assertTrue(entryNode2.get("success").asBoolean());
        assertFalse(entryNode2.has("reason"));
    }

    @Test
    public void test_restoreKafka_happyPath_multipleMatches_2xStateFile() throws IOException {
        // given
        Path tempDir = Files.createTempDirectory("test_restore_dir2");
        tempDir.toFile().deleteOnExit();

        File stateFile = new File(tempDir.toString(), "matchingdataset_upload.json");
        assertTrue(stateFile.createNewFile());
        stateFile.deleteOnExit();

        File stateFile2 = new File(tempDir.toString(), "matchingdataset_different_upload.json");
        assertTrue(stateFile2.createNewFile());
        stateFile2.deleteOnExit();

        FusekiOffsetStore store1 = FusekiOffsetStore.builder().datasetName("/matchingdataset").stateFile(stateFile).consumerGroup("group1").build();
        store1.saveOffset(KafkaEventSource.externalOffsetStoreKey("test", 0, "group1"), 18723);
        store1.close();
        FusekiOffsetStore store2 = FusekiOffsetStore.builder().datasetName("/matchingdataset").stateFile(stateFile2).consumerGroup("group2").build();
        store2.saveOffset(KafkaEventSource.externalOffsetStoreKey("test", 0, "group2"), 18723);
        store2.close();

        ObjectNode node = OBJECT_MAPPER.createObjectNode();
        KConnectorDesc mockDesc = mock(KConnectorDesc.class);
        String localPath = "/matchingdataset/upload";
        when(mockDesc.getDatasetName()).thenReturn(localPath);
        when(mockDesc.getConsumerGroupId()).thenReturn("group1");
        KConnectorDesc mockDesc2 = mock(KConnectorDesc.class);
        String localPath2 = "/matchingdataset/different_upload";
        when(mockDesc2.getDatasetName()).thenReturn(localPath2);
        when(mockDesc2.getConsumerGroupId()).thenReturn("group2");

        register(mockDesc);
        register(mockDesc2);

        DataAccessPoint mockDataAccessPoint = mock(DataAccessPoint.class);
        DataService mockDataService = mock(DataService.class);
        when(mockDataAccessPoint.getDataService()).thenReturn(mockDataService);
        Endpoint mockEndpoint = mock(Endpoint.class);
        when(mockEndpoint.getName()).thenReturn("upload");
        Endpoint mockEndpoint2 = mock(Endpoint.class);
        when(mockEndpoint2.getName()).thenReturn("different_upload");
        Endpoint mockEndpoint3 = mock(Endpoint.class);
        when(mockEndpoint3.getName()).thenReturn("no match");
        when(mockDataService.getEndpoints()).thenReturn(List.of(mockEndpoint, mockEndpoint2, mockEndpoint3));
        when(mockDataAccessPoint.getName()).thenReturn("/matchingdataset");

        // when
        cut.restoreKafka(mockDataAccessPoint, tempDir.toString(), node);

        // then
        assertFalse(node.isEmpty());
        assertTrue(node.path("success").asBoolean(false));
        assertTrue(node.has("/matchingdataset"));
        assertTrue(node.get("/matchingdataset").isArray());
        JsonNode listNode = node.get("/matchingdataset");
        assertEquals(2, listNode.size());
        JsonNode entryNode1 = listNode.get(0);
        assertFalse(entryNode1.isNull());
        assertTrue(entryNode1.has("success"));
        assertTrue(entryNode1.get("success").asBoolean());
        assertFalse(entryNode1.has("reason"));
        JsonNode entryNode2 = listNode.get(1);
        assertFalse(entryNode2.isNull());
        assertTrue(entryNode2.has("success"));
        assertTrue(entryNode2.get("success").asBoolean());
        assertFalse(entryNode2.has("reason"));
    }

    @Test
    public void test_backupKafka_connectorWithMultipleTopics_backedUpOnce() throws IOException {
        // given
        Path tempDir = Files.createTempDirectory("test_backup_dir");
        tempDir.toFile().deleteOnExit();
        File stateFile = new File(tempDir.toString(), "kafka.state");
        assertTrue(stateFile.createNewFile());
        stateFile.deleteOnExit();

        KConnectorDesc mockDesc = mock(KConnectorDesc.class);
        when(mockDesc.getStateFile()).thenReturn(stateFile.getAbsolutePath());
        when(mockDesc.getDatasetName()).thenReturn("/matchingdataset/upload");
        register(mockDesc, "topic-a", "topic-b");

        DataAccessPoint mockDataAccessPoint = mock(DataAccessPoint.class);
        DataService mockDataService = mock(DataService.class);
        when(mockDataAccessPoint.getDataService()).thenReturn(mockDataService);
        Endpoint mockEndpoint = mock(Endpoint.class);
        when(mockEndpoint.getName()).thenReturn("upload");
        when(mockDataService.getEndpoints()).thenReturn(List.of(mockEndpoint));
        when(mockDataAccessPoint.getName()).thenReturn("/matchingdataset");

        // when
        ObjectNode node = OBJECT_MAPPER.createObjectNode();
        cut.backupKafka(mockDataAccessPoint, tempDir.toString(), node);

        // then
        assertEquals(1, node.get("/matchingdataset").size());
    }

    @Test
    public void test_backupKafka_connectorForOtherDataset_notBackedUp() {
        // given
        KConnectorDesc mockDesc = mock(KConnectorDesc.class);
        when(mockDesc.getDatasetName()).thenReturn("/otherdataset/upload");
        register(mockDesc);

        DataAccessPoint mockDataAccessPoint = mock(DataAccessPoint.class);
        DataService mockDataService = mock(DataService.class);
        when(mockDataAccessPoint.getDataService()).thenReturn(mockDataService);
        Endpoint mockEndpoint = mock(Endpoint.class);
        when(mockEndpoint.getName()).thenReturn("upload");
        when(mockDataService.getEndpoints()).thenReturn(List.of(mockEndpoint));
        when(mockDataAccessPoint.getName()).thenReturn("/matchingdataset");

        // when
        ObjectNode node = OBJECT_MAPPER.createObjectNode();
        cut.backupKafka(mockDataAccessPoint, "path doesn't matter", node);

        // then
        assertTrue(node.get("/matchingdataset").isEmpty());
    }

    @Test
    public void test_restoreKafka_restoresOffsetsUnderConnectorDatasetName() throws IOException {
        // given
        Path tempDir = Files.createTempDirectory("test_restore_dir3");
        tempDir.toFile().deleteOnExit();
        File stateFile = new File(tempDir.toString(), "matchingdataset_upload.json");
        assertTrue(stateFile.createNewFile());
        stateFile.deleteOnExit();
        FusekiOffsetStore store = FusekiOffsetStore.builder()
                                                   .stateFile(stateFile)
                                                   .datasetName("/matchingdataset")
                                                   .consumerGroup("group")
                                                   .build();
        store.saveOffset(KafkaEventSource.externalOffsetStoreKey("knowledge-lab-v2", 0, "group"), 2227);
        store.close();

        KConnectorDesc mockDesc = mock(KConnectorDesc.class);
        when(mockDesc.getDatasetName()).thenReturn("/matchingdataset/upload");
        when(mockDesc.getConsumerGroupId()).thenReturn("group");
        register(mockDesc);

        DataAccessPoint mockDataAccessPoint = mock(DataAccessPoint.class);
        DataService mockDataService = mock(DataService.class);
        when(mockDataAccessPoint.getDataService()).thenReturn(mockDataService);
        Endpoint mockEndpoint = mock(Endpoint.class);
        when(mockEndpoint.getName()).thenReturn("upload");
        when(mockDataService.getEndpoints()).thenReturn(List.of(mockEndpoint));
        when(mockDataAccessPoint.getName()).thenReturn("/matchingdataset");

        try (MockedStatic<FKS> fks = mockStatic(FKS.class)) {
            // when
            ObjectNode node = OBJECT_MAPPER.createObjectNode();
            cut.restoreKafka(mockDataAccessPoint, tempDir.toString(), node);

            // then
            fks.verify(() -> FKS.restoreOffsetForDataset(eq("/matchingdataset/upload"), any()), times(1));
            fks.verify(() -> FKS.restoreOffsetForDataset(eq("/matchingdataset"), any()), never());
            assertTrue(node.get("/matchingdataset").get(0).get("success").asBoolean());
        }
    }
}
