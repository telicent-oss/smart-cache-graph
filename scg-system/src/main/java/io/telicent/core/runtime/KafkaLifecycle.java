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

package io.telicent.core.runtime;

import static org.apache.jena.kafka.FusekiKafka.LOG;

import java.io.File;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

import io.telicent.smart.cache.payloads.RdfPayload;
import io.telicent.smart.cache.projectors.Sink;
import io.telicent.smart.cache.sources.Event;
import org.apache.commons.lang3.StringUtils;
import org.apache.jena.assembler.Assembler;
import org.apache.jena.atlas.lib.Pair;
import org.apache.jena.atlas.logging.FmtLog;
import org.apache.jena.atlas.logging.Log;
import io.telicent.core.runtime.GraphLog;
import io.telicent.core.runtime.GraphServer;
import io.telicent.core.runtime.GraphLifecycle;
import org.apache.jena.kafka.JenaKafkaException;
import org.apache.jena.kafka.KConnectorDesc;
import org.apache.jena.kafka.KafkaConnectorAssembler;
import org.apache.jena.kafka.SysJenaKafka;
import org.apache.jena.kafka.common.FusekiOffsetStore;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.shared.JenaException;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.sparql.core.assembler.AssemblerUtils;
import org.apache.jena.sparql.util.graph.GraphUtils;
import org.apache.jena.sys.JenaSystem;
import org.apache.kafka.common.utils.Bytes;

/**
 * Connect Kafka to a dataset. Messages on a Kafka topic are HTTP-like: updates (add data), SPARQL Update or RDF patch.
 */
@SuppressWarnings("java:S101")
public class KafkaLifecycle implements GraphLifecycle {

    private static final AtomicBoolean INITIALIZED = new AtomicBoolean(false);

    private static void init() {
        JenaSystem.init();

        boolean b = INITIALIZED.getAndSet(true);
        if (b)
        // Already done.
        {
            return;
        }
        AssemblerUtils.registerAssembler(null, KafkaConnectorAssembler.getType(), new KafkaConnectorAssembler());
    }

    public KafkaLifecycle() {
        // Required public no-arg constructor for GraphLog's service/module loading.
    }

    /** Longest a shutdown waits for the Kafka polling threads, before HTTP is drained. */
    static final java.time.Duration KAFKA_STOP_LIMIT = java.time.Duration.ofSeconds(10);
    /** Whether the polling threads finished when the server stopped; {@code false} means they may still be writing. */
    protected volatile boolean ingestStopped = true;

    // State belongs to this server instance and is safe to hand from configuration to startup.
    private final List<Pair<KConnectorDesc, FusekiOffsetStore>> buildState = new ArrayList<>();

    @Override
    public String name() {
        return "RDF Kafka ingestion";
    }

    protected String logMessage() {
        return String.format("SC Graph-Kafka Connector Module (%s)", SysJenaKafka.VERSION);
    }

    @Override
    public void prepare(GraphServer.Builder builder, Set<String> names, Model configModel) {
        init();
        Log.info(GraphLog.configLog, logMessage());

        if (configModel == null) {
            FmtLog.warn(LOG, "No server configuration. Can't build Kafka connector(s) automatically!");
            return;
        }
        List<Resource> connectors = GraphUtils.findRootsByType(configModel, KafkaConnectorAssembler.getType());
        if (connectors.isEmpty()) {
            FmtLog.warn(LOG, "No Kafka connector(s) found in provided server configuration!");
            return;
        }
        connectors.forEach(this::oneConnector);
    }

    /*package*/ void oneConnector(Resource connector) {
        KConnectorDesc conn;
        try {
            conn = (KConnectorDesc) Assembler.general().open(connector);
        } catch (JenaException ex) {
            throw new JenaKafkaException("Failed to build a connector", ex);
        }
        if (conn == null) {
            throw new JenaKafkaException("Failed to build a connector, check log for more details");
        }

        String datasetName = conn.getDatasetName();
        FusekiOffsetStore offsets = FusekiOffsetStore.builder()
                                                     .datasetName(datasetName)
                                                     .stateFile(new File(conn.getStateFile()))
                                                     .consumerGroup(conn.getConsumerGroupId())
                                                     .build();
        for (Map.Entry<String, Object> offset : offsets.offsets()) {
            if (StringUtils.endsWith(offset.getKey(), conn.getConsumerGroupId())) {
                String[] partition = offset.getKey().split("-", 3);
                FmtLog.info(LOG, "[%s] Initial offset for topic partition %s-%s = %s (%s)",
                            StringUtils.join(conn.getTopics(), ", "), partition[0], partition[1], offset.getValue(),
                            datasetName);
            }
        }
        recordConnector(conn, offsets);
    }

    // Keep connector state owned by this service.
    private void recordConnector(KConnectorDesc conn, FusekiOffsetStore offsets) {
        Pair<KConnectorDesc, FusekiOffsetStore> pair = Pair.create(conn, offsets);
        buildState.add(pair);
        KafkaConnectorRegistry.get().register(conn.getTopics(), conn);
    }

    List<Pair<KConnectorDesc, FusekiOffsetStore>> connectors() {
        return Collections.unmodifiableList(buildState);
    }

    /**
     * Add each connector, with the state tracker, to the server configured server.
     */
    @Override
    public void serverBeforeStarting(GraphServer server) {
        // server(GraphServer server) -- after build, before returning to builder caller
        // See also serverAfterStarting which is an even later delayed setup point.
        startKafkaConnectors(server);
    }

    /**
     * Starts the Kafka Connectors
     * <p>
     * This needs to be called once, and only once, by this module.  By default, this gets called from the
     * {@link #serverBeforeStarting(GraphServer)} method.  Note that this only starts the connectors on background
     * threads, it <strong>DOES NOT</strong> guarantee that it is up to date with those topics.
     * </p>
     * <p>
     * Bear in mind that if the producers are writing data to the Kafka topic(s) that SC Graph is consuming are doing so
     * at a rate faster than SC Graph can process those updates, the service can potentially never be up to date.  This is
     * however a well understood trade off in event driven systems that you only get eventual consistency.
     * </p>
     *
     * @param server SC Graph Server
     */
    protected void startKafkaConnectors(GraphServer server) {
        List<Pair<KConnectorDesc, FusekiOffsetStore>> connectors = connectors();
        if (connectors == null) {
            return;
        }
        Set<String> groupIds = new HashSet<>();
        connectors.forEach(pair -> {
            KConnectorDesc conn = pair.getLeft();
            FusekiOffsetStore offsets = pair.getRight();

            // Sanity check - if multiple connectors defined then each MUST have a unique consumer group ID otherwise
            // the KafkaConsumer instances will get stuck in a group rebalance loop
            if (!groupIds.add(conn.getConsumerGroupId())) {
                throw new JenaKafkaException(
                        "When multiple connectors are defined each MUST have a unique " + KafkaConnectorAssembler.pKafkaGroupId + " value set, found multiple connectors with Group ID " + conn.getConsumerGroupId());
            }

            // Start the connector
            FmtLog.info(LOG, "[%s] Starting connector between topic(s) %s on %s and endpoint %s",
                        StringUtils.join(conn.getTopics(), ", "), StringUtils.join(conn.getTopics(), ", "),
                        conn.getBootstrapServers(), conn.getDatasetName());
            KafkaRuntime.addConnectorToServer(conn, server, offsets, getSinkBuilder());
        });
    }

    /**
     * Gets the sink builder function, by default this returns {@code null} which causes
     * {@link KafkaRuntime#addConnectorToServer(KConnectorDesc, GraphServer, FusekiOffsetStore, Function)} to use
     * {@link KafkaRuntime#defaultSinkBuilder()}.
     * <p>
     * If you are extending this module this provides an extension point that allows more control over how events are
     * actually applied to the target dataset.  The default {@link org.apache.jena.kafka.common.FusekiSink} just applies
     * the event directly to the target dataset.  If you need to take additional actions to apply events then you should
     * extend this class and override this method to provide your desired sink builder function.
     * </p>
     *
     * @return Sink builder function, {@code null} by default
     */
    protected Function<DatasetGraph, Sink<Event<Bytes, RdfPayload>>> getSinkBuilder() {
        return null;
    }

    @Override
    public void serverStopped(GraphServer server) {
        try {
            List<Pair<KConnectorDesc, FusekiOffsetStore>> connectors = connectors();
            if (connectors == null) {
                return;
            }
            List<String> datasets = new ArrayList<>();
            connectors.forEach(pair -> {
                KConnectorDesc conn = pair.getLeft();
                KafkaConnectorRegistry.get().unregister(conn.getTopics(), conn);
                datasets.add(conn.getDatasetName());
            });

            // Cancel the poll threads and wait for them, out of the server's shutdown budget. A thread still running
            // at the end (a commit in progress, a DLQ send blocked on unreachable Kafka) may still write, so its
            // datasets must not be closed underneath it.
            this.ingestStopped = KafkaRuntime.resetPollThreads(server.shutdownTimeLeft(KAFKA_STOP_LIMIT));
            if (!this.ingestStopped) {
                server.leaveDatasetsOpen(datasets, "Kafka ingest threads did not stop in time");
            }
        } finally {
            // Release connector state after the owning server stops
            // This generally only is applicable in test/dev environments but good to do anyway
            this.buildState.clear();
        }
    }
}
