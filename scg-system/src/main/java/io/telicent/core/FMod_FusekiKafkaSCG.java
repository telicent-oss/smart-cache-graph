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

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.telicent.backup.services.DatasetBackupService;
import io.telicent.smart.cache.configuration.Configurator;
import io.telicent.smart.cache.payloads.RdfPayload;
import io.telicent.smart.cache.projectors.Sink;
import io.telicent.smart.cache.distribution.lifecycle.config.DistributionLifecycleConfiguration;
import io.telicent.smart.cache.distribution.lifecycle.store.DistributionLifecycleStateStore;
import io.telicent.smart.cache.security.data.labels.DatasetGraphLabelled;
import io.telicent.smart.cache.security.data.plugins.DataSecurityPlugin;
import io.telicent.smart.cache.security.data.plugins.DataSecurityPluginLoader;
import io.telicent.smart.cache.sources.Event;
import org.apache.commons.lang3.StringUtils;
import org.apache.jena.atlas.io.IOX;
import org.apache.jena.fuseki.kafka.FKRegistry;
import org.apache.jena.fuseki.kafka.FKS;
import org.apache.jena.fuseki.kafka.FMod_FusekiKafka;
import org.apache.jena.fuseki.main.FusekiServer;
import org.apache.jena.fuseki.server.DataAccessPoint;
import org.apache.jena.fuseki.server.DataService;
import org.apache.jena.fuseki.server.Endpoint;
import org.apache.jena.kafka.KConnectorDesc;
import org.apache.jena.kafka.SysJenaKafka;
import org.apache.jena.kafka.common.FusekiOffsetStore;
import org.apache.jena.kafka.common.FusekiSink;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.kafka.common.utils.Bytes;

import java.io.File;
import java.time.Duration;
import java.util.function.BiFunction;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Predicate;

import static io.telicent.backup.services.DatasetBackupService.sanitiseName;
import static io.telicent.backup.utils.JsonFileUtils.OBJECT_MAPPER;
import static io.telicent.otel.FMod_OpenTelemetry.fixupName;
import static io.telicent.smart.cache.distribution.lifecycle.config.DistributionLifecycleConfiguration.DISTRIBUTION_LIFECYCLE_STATE_FILE;
import static org.apache.jena.kafka.FusekiKafka.LOG;

/**
 * Extension of {@link FMod_FusekiKafka} that directly applies a Kafka message batch.
 */
public class FMod_FusekiKafkaSCG extends FMod_FusekiKafka {

    // JSON response key
    private static final String SUCCESS = "success";

    private final FMod_DistributionLifecycle distributionLifecycle;
    @SuppressWarnings("java:S3077")
    private volatile DistributionLifecycleStateStore ingestStateStore;
    private ExternalDistributionLifecycleStateStore externalStateStore;
    private boolean lifecycleGated;
    private volatile boolean stopped;

    public FMod_FusekiKafkaSCG() {
        this(new FMod_DistributionLifecycle());
    }

    /**
     * Creates the module
     *
     * @param distributionLifecycle The distribution lifecycle module registered with the same server.  When lifecycle
     *                              tracking is enabled Kafka ingest waits for this module's tracker to catch up.
     */
    public FMod_FusekiKafkaSCG(FMod_DistributionLifecycle distributionLifecycle) {
        this.distributionLifecycle = Objects.requireNonNull(distributionLifecycle);
    }

    @Override
    public void prepare(FusekiServer.Builder builder, Set<String> names, Model configModel) {
        super.prepare(builder, names, configModel);
        DatasetBackupService.registerMethods("kafka", this::backupKafka, this::restoreKafka);
    }

    @Override
    public void serverBeforeStarting(FusekiServer server) {
        this.lifecycleGated = isLifecycleGated();
        if (!this.lifecycleGated) {
            super.serverBeforeStarting(server);
        }
        // Otherwise connectors are started in serverAfterStarting(), once HTTP is up and the lifecycle tracker, started
        // by FMod_DistributionLifecycle's own serverBeforeStarting(), has caught up.
    }

    /**
     * Starts lifecycle-gated Kafka connectors.
     * <p>
     * Fuseki calls this on the same thread as {@link #serverBeforeStarting(FusekiServer)}, so the parent's per-thread
     * connector list is still available.  Jetty is already serving HTTP, so readiness reports progress while we wait.
     * Waiting blocks {@link FusekiServer#start()} until the tracker has caught up, but never holds a dataset
     * transaction.
     * </p>
     */
    @Override
    public void serverAfterStarting(FusekiServer server) {
        if (!this.lifecycleGated) {
            return;
        }
        try {
            if (!this.distributionLifecycle.startupInitiated()) {
                throw new IllegalStateException(
                        "Lifecycle gated Kafka ingest requires the FMod_DistributionLifecycle instance given to this "
                        + "module to be registered with the same server");
            }
            try {
                this.ingestStateStore = this.distributionLifecycle.awaitIngestStateStore();
            } catch (IllegalStateException e) {
                if (!this.stopped) {
                    // Leave HTTP running but the service unready, so the cause is visible rather than crash looping
                    this.distributionLifecycle.ingestStartupFailed(e);
                    LOG.error("Kafka ingest will not start because distribution lifecycle state is unavailable", e);
                }
                return;
            }
            if (!this.stopped) {
                startKafkaConnectors(server);
            }
        } catch (RuntimeException e) {
            // Misconfiguration, e.g. duplicate consumer groups, must still fail startup
            server.stop();
            throw e;
        }
    }

    @Override
    public void serverStopped(FusekiServer server) {
        this.stopped = true;
        try {
            super.serverStopped(server);
        } finally {
            closeExternalStateStore();
        }
    }

    private synchronized ExternalDistributionLifecycleStateStore externalStateStore(Path path, String application) {
        if (this.stopped) {
            throw new IllegalStateException("Kafka module is stopped");
        }
        if (this.externalStateStore == null) {
            this.externalStateStore = new ExternalDistributionLifecycleStateStore(path, application);
        }
        return this.externalStateStore;
    }

    private synchronized void closeExternalStateStore() {
        if (this.externalStateStore != null) {
            this.externalStateStore.close();
            this.externalStateStore = null;
        }
    }

    private static boolean isLifecycleGated() {
        return Configurator.get(FMod_DistributionLifecycle.ROUTE_TO_NAMED_GRAPHS, Boolean::parseBoolean, false)
               && DistributionLifecycleConfiguration.isEnabled();
    }

    @Override
    protected Function<DatasetGraph, Sink<Event<Bytes, RdfPayload>>> getSinkBuilder() {
        final boolean routeToNamedGraphs = Configurator.get(FMod_DistributionLifecycle.ROUTE_TO_NAMED_GRAPHS, Boolean::parseBoolean, false);
        final String lifecycleStateFileName = Configurator.get(DISTRIBUTION_LIFECYCLE_STATE_FILE);
        final DistributionLifecycleStateStore stateStore;
        if (!routeToNamedGraphs) {
            stateStore = null;
        } else if (DistributionLifecycleConfiguration.isEnabled()) {
            stateStore = Objects.requireNonNull(this.ingestStateStore,
                                               "Lifecycle tracker must be ready before building Kafka sinks");
        } else {
            stateStore = StringUtils.isNotBlank(lifecycleStateFileName)
                         ? externalStateStore(Path.of(lifecycleStateFileName),
                                 Configurator.get(FMod_DistributionLifecycle.DISTRIBUTION_LIFECYCLE_APP_ID)) : null;
        }
        return dsg -> {
            final DataSecurityPlugin dataSecurityPlugin = DataSecurityPluginLoader.load();
            final Optional<DatasetGraphLabelled> labelled = dataSecurityPlugin.prepareLabelledDataset(dsg);
            Sink<Event<Bytes, RdfPayload>> sink = labelled.isPresent()
                    ? new SmartCacheGraphSink(labelled.get(), routeToNamedGraphs)
                    : FusekiSink.builder().dataset(dsg).build();
            if (stateStore == null) {
                return sink;
            }
            return DistributionLifecycleConfiguration.<Bytes, RdfPayload>acceptanceSinkBuilder(stateStore)
                                                     .destination(sink).build();
        };
    }

    @Override
    protected String logMessage() {
        return String.format("Fuseki-Kafka Connector Module SCG (%s)", SysJenaKafka.VERSION);
    }

    public void backupKafka(DataAccessPoint dataAccessPoint, String path, ObjectNode resultNode) {
        String dataset = dataAccessPoint.getName();
        List<KConnectorDesc> kafkaConnectionList = obtainKafkaConnection(dataset, dataAccessPoint.getDataService());
        ArrayNode nodeList = OBJECT_MAPPER.createArrayNode();
        for (KConnectorDesc conn : kafkaConnectionList) {
            nodeList.add(backupKafkaConnection(conn, path));
        }
        resultNode.set(dataset, nodeList);
    }

    /**
     * Restores the Kafka offsets of every connector writing to the dataset
     * <p>
     * The module's own {@code success} is true only if every connector's offsets were restored (and so is true when
     * the dataset has no connectors). A TDB2 restore checks it before publishing the restored data, so it must be
     * set: data must not go live with Kafka offsets that were not reset to the backup's.
     * </p>
     */
    public void restoreKafka(DataAccessPoint dataAccessPoint, String path, ObjectNode resultNode) {
        String dataset = dataAccessPoint.getName();
        List<KConnectorDesc> kafkaConnectionList = obtainKafkaConnection(dataset, dataAccessPoint.getDataService());
        ArrayNode nodeList = OBJECT_MAPPER.createArrayNode();
        resultNode.set(dataset, nodeList);
        List<KafkaRestore> prepared = new ArrayList<>();
        String failure = prepareAll(kafkaConnectionList, dataset, path, nodeList, prepared);
        if (failure != null) {
            resultNode.put(SUCCESS, false);
            resultNode.put("reason", failure);
            return;
        }
        final Duration timeout;
        try {
            timeout = resetTimeout();
        } catch (RuntimeException ex) {
            resultNode.put(SUCCESS, false);
            resultNode.put("reason", ex.getMessage());
            return;
        }
        if (!prepared.isEmpty()) {
            // Once a reset begins, neither aborting the RDF transaction nor discarding its new generation undoes it.
            // A later failure (or crash) must quarantine the dataset rather than resume ingest over old data.
            DatasetMaintenanceRegistry.getManagedDataset(dataAccessPoint.getDataService().getDataset())
                    .ifPresent(target -> RestoreMarkerStore.moduleStarted(target, "kafka"));
        }
        for (KafkaRestore restore : prepared) {
            try {
                restore.reset().apply(timeout);
                restore.result().put(SUCCESS, true);
                restore.result().remove("reason");
            } catch (RuntimeException ex) {
                restore.result().put("reason", ex.getMessage());
                resultNode.put(SUCCESS, false);
                resultNode.put("reason", ex.getMessage());
                return;
            }
        }
        resultNode.put(SUCCESS, true);
    }

    /**
     * Reads and validates every connector's saved state before the first irreversible reset, so that a missing or
     * corrupt file for a later connector leaves all earlier connectors at their original offsets
     *
     * @return {@code null} if every connector was prepared, otherwise the first failure
     */
    private String prepareAll(List<KConnectorDesc> connectors, String dataset, String path, ArrayNode nodeList,
                              List<KafkaRestore> prepared) {
        String failure = null;
        for (KConnectorDesc conn : connectors) {
            ObjectNode node = OBJECT_MAPPER.createObjectNode();
            node.put(SUCCESS, false);
            node.put("reason", "Offsets were not applied because Kafka restore did not complete");
            nodeList.add(node);
            try {
                prepared.add(prepareKafkaConnection(conn, dataset, path, node));
            } catch (RuntimeException ex) {
                node.put("reason", ex.getMessage());
                if (failure == null) {
                    failure = ex.getMessage() != null ? ex.getMessage() : "Unable to validate Kafka restore states";
                }
            }
        }
        return failure;
    }

    /** Longest a reset timeout can be, as a deadline is measured in nanoseconds */
    private static final Duration MAX_RESET_TIMEOUT = Duration.ofNanos(Long.MAX_VALUE);

    private static Duration resetTimeout() {
        Duration timeout = Duration.parse(Configurator.get("KAFKA_RESTORE_RESET_TIMEOUT", value -> value, "PT30S"));
        if (timeout.isNegative() || timeout.isZero()) {
            throw new IllegalArgumentException("KAFKA_RESTORE_RESET_TIMEOUT must be positive");
        }
        if (timeout.compareTo(MAX_RESET_TIMEOUT) > 0) {
            throw new IllegalArgumentException("KAFKA_RESTORE_RESET_TIMEOUT must be at most " + MAX_RESET_TIMEOUT);
        }
        return timeout;
    }

    private record KafkaRestore(ObjectNode result, KafkaOffsetRestore.Prepared reset) { }

    /** Test seam; production prepares a completion-aware reset without mutating the source. */
    public static final BiFunction<KConnectorDesc, FusekiOffsetStore, KafkaOffsetRestore.Prepared> COMPLETION_AWARE_RESET =
            (connector, offsets) -> KafkaOffsetRestore.prepare(connector.getDatasetName(), offsets);
    public static BiFunction<KConnectorDesc, FusekiOffsetStore, KafkaOffsetRestore.Prepared> prepareOffsetReset =
            COMPLETION_AWARE_RESET;

    /**
     * Finds the Kafka connectors writing to a dataset, either directly or via one of its endpoints
     * <p>
     * Connectors are looked up in the {@link FKRegistry}, where Fuseki Kafka registers every connector it starts.
     * </p>
     *
     * @param dataset     Dataset name, e.g. {@code /knowledge}
     * @param dataService Dataset's data service
     * @return Connectors, in the order: the dataset itself, then its endpoints
     */
    private List<KConnectorDesc> obtainKafkaConnection(String dataset, DataService dataService) {
        List<String> destinations = new ArrayList<>();
        destinations.add(DataAccessPoint.canonical(dataset));
        for (Endpoint endpoint : dataService.getEndpoints()) {
            destinations.add(DataAccessPoint.canonical(dataset + "/" + endpoint.getName()));
        }

        Collection<KConnectorDesc> registered = FKRegistry.get().getConnectors();
        List<KConnectorDesc> kafkaConnections = new ArrayList<>();
        for (String destination : destinations) {
            for (KConnectorDesc conn : registered) {
                if (destination.equals(DataAccessPoint.canonical(conn.getDatasetName())) && !kafkaConnections.contains(conn)) {
                    kafkaConnections.add(conn);
                }
            }
        }
        return kafkaConnections;
    }

    private ObjectNode backupKafkaConnection(KConnectorDesc conn, String path) {
        ObjectNode resultNode = OBJECT_MAPPER.createObjectNode();
        String sanitizedDataset = fixupName(sanitiseName(conn.getDatasetName()));
        resultNode.put("name", sanitizedDataset);
        String filename = path + "/" + sanitizedDataset + ".json";
        IOX.copy(conn.getStateFile(), filename);
        resultNode.put("source", conn.getStateFile());
        resultNode.put("destination", filename);
        resultNode.put(SUCCESS, true);
        return resultNode;
    }

    /**
     * Whether Fuseki Kafka has a running driver for a connector, keyed by the connector's dataset name
     * <p>
     * Public only so that tests, which register connectors without starting them, can stand in for running ones.
     * Production code must leave it as {@link #hasActiveDriver(String)}.
     * </p>
     */
    public static final AtomicReference<Predicate<String>> ACTIVE_DRIVER =
            new AtomicReference<>(FMod_FusekiKafkaSCG::hasActiveDriver);

    /**
     * Reports whether {@link FKS#restoreOffsetForDataset(String, FusekiOffsetStore)} would actually reset anything
     * <p>
     * That method only logs a warning and returns when it has no running driver for the name it is given, so calling it
     * cannot by itself tell a restore that its offsets were reset. Fuseki Kafka offers no public way to ask, so this
     * reads the same private driver map it does. If that can no longer be read (Fuseki Kafka changed), this fails
     * rather than assume the offsets will be reset. Better: have Fuseki Kafka throw instead, then drop this check.
     * </p>
     *
     * @param connectorDataset Connector's dataset name, as passed to {@code restoreOffsetForDataset}
     * @return Whether at least one driver is running for it
     * @throws IllegalStateException If Fuseki Kafka's drivers cannot be inspected
     */
    public static boolean hasActiveDriver(String connectorDataset) {
        try {
            return !KafkaOffsetRestore.runningDrivers(connectorDataset).isEmpty();
        } catch (RuntimeException ex) {
            throw new IllegalStateException("Cannot tell whether Kafka connector " + connectorDataset
                    + " is running, so its offsets cannot be restored safely: " + ex.getMessage(), ex);
        }
    }

    private KafkaRestore prepareKafkaConnection(KConnectorDesc conn, String dataset, String path,
                                                ObjectNode resultNode) {
        String sanitizedDataset = fixupName(sanitiseName(conn.getDatasetName()));
        resultNode.put("name", sanitizedDataset);
        String filename = path + "/" + sanitizedDataset + ".json";
        File offsetStoreFile = new File(filename);
        if (offsetStoreFile.length() == 0) {
            String errorMessage = String.format(
                    "Unable to restore Kafka for dataset (%s) as restore file (%s) not suitable.",
                    dataset, filename);
            LOG.warn("Unable to restore Kafka for dataset {} as restore file {} not suitable.", dataset, filename);
            throw new IllegalArgumentException(errorMessage);
        }
        if (!ACTIVE_DRIVER.get().test(conn.getDatasetName())) {
            // Fuseki Kafka would log a warning and reset nothing, and the restore would publish the backup's data
            // with the current offsets: refuse before any connector's offsets are reset
            String errorMessage = String.format(
                    "Unable to restore Kafka for dataset (%s): connector %s has no running driver, so its offsets "
                            + "would not be reset", dataset, conn.getDatasetName());
            LOG.warn(errorMessage);
            throw new IllegalStateException(errorMessage);
        }
        FusekiOffsetStore offsetStore = FusekiOffsetStore.builder()
                                                         .datasetName(dataset)
                                                         .consumerGroup(conn.getConsumerGroupId())
                                                         .stateFile(offsetStoreFile)
                                                         .build();
        // Convert offsets for result appropriately, there could be many offsets depending on the topic(s) and
        // partitions(s)
        ObjectNode offsets = OBJECT_MAPPER.createObjectNode();
        for (Map.Entry<String, Object> offset : offsetStore.offsets()) {
            if (offset.getValue() instanceof Long longOffset) {
                offsets.put(offset.getKey(), longOffset);
            }
        }
        resultNode.set("offsets", offsets);
        return new KafkaRestore(resultNode, prepareOffsetReset.apply(conn, offsetStore));
    }
}
