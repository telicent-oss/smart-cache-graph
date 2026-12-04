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

import static io.telicent.core.CQRS.symKafkaTopic;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

import org.apache.jena.atlas.lib.Pair;
import org.apache.jena.atlas.lib.Version;
import org.apache.jena.atlas.logging.FmtLog;
import io.telicent.core.runtime.GraphLog;
import java.lang.IllegalArgumentException;
import io.telicent.core.runtime.KafkaConnectorRegistry;
import io.telicent.core.runtime.KafkaRuntime;
import io.telicent.core.runtime.GraphServer;
import io.telicent.core.runtime.GraphLifecycle;
import io.telicent.core.runtime.*;
import io.telicent.core.runtime.GraphHandler;
import io.telicent.core.runtime.GraphRequest;
import org.apache.jena.kafka.KConnectorDesc;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.riot.WebContent;
import org.apache.jena.sparql.util.Context;
import org.apache.kafka.clients.producer.Producer;
import org.slf4j.Logger;

/**
 * Add CQRS update (writes patches to Kafka).
 */
public class CqrsEndpoints implements GraphLifecycle {

    public static Logger LOG = CQRS.LOG;

    /**
     * Software version taken from the jar file.
     */
    private static final String VERSION = Version.versionForClass(CqrsEndpoints.class).orElse("<development>");

    private final List<Pair<String, Producer<?, ?>>> producers = new CopyOnWriteArrayList<>();

    @Override
    public String name() {
        return "CQRS";
    }

    @Override
    public void prepare(GraphServer.Builder builder, Set<String> names, Model configModel) {
        FmtLog.info(GraphLog.configLog, "CQRS SC Graph Module (%s)", VERSION);
        // Register "http://telicent.io/cqrs#update".
        // The configured GraphHandler is set during configDataAccessPoint.

        // Also ensure that we register a custom query engine for CQRS updates that ensures union graph mode is used for
        // the query portion of any SPARQL updates
        CQRSQueryEngine.register();
    }

    @Override
    public void configured(GraphServer.Builder serverBuilder, GraphDatasetRegistry dapRegistry, Model configModel) {
        GraphLifecycle.super.configured(serverBuilder, dapRegistry, configModel);
    }

    // S3776: Keep endpoint selection, Kafka topic resolution and producer registration together.
    @SuppressWarnings("java:S3776")
    @Override
    public void configDataAccessPoint(GraphDatasetHandle dap, Model configModel) {
        dap.getDataService().forEachEndpoint(endpoint -> {
            GraphOperation op = endpoint.getOperation();
            // Bind a processor to any CQRS Update operation. Note that plain GraphOperation.Update endpoints
            // are deliberately left alone: only an endpoint already declared as CQRS update is upgraded.
            if (CQRS.Vocab.operationUpdateCQRS.equals(op)) {
                String topicName = getTopicFromContext(endpoint.getContext());
                if (topicName == null) {
                    List<String> topics = KafkaRuntime.findTopics(dap.getName());
                    if (topics.isEmpty()) {
                        LOG.error("No topic name in context nor a registered connector for dataset {}", dap.getName());
                        throw new IllegalArgumentException("No topic name found");
                    }
                    if (topics.size() > 1) {
                        LOG.error("Multiple registered connectors for dataset {}. Set topic name in context to select one.",
                                  dap.getName());
                        throw new IllegalArgumentException("Multiple topic names found");
                    }
                    topicName = topics.getFirst();
                }

                LOG.info("GraphEndpoint {} (operation {}) to topic {}", endpointName(dap, endpoint), op.getName(), topicName);
                if (topicName.isEmpty()) {
                    throw new IllegalArgumentException(
                            "Empty string for topic name for " + symKafkaTopic + " on CQRS update operation");
                }

                KConnectorDesc conn = KafkaConnectorRegistry.get().getConnectorDescriptor(topicName);
                // NB - It's safe to just pass the same set of Consumer Properties to the Producer, it will simply
                //      ignore the properties that are consumer specific
                //      If we don't pass these in as-in any extra configuration a user has provided, e.g. for Kafka
                //      Authentication/Authorization, these won't be propagated and the producer will be stuck in a
                //      failure loop
                GraphHandler cqrsUpdate = CQRS.updateAction(topicName, conn.getKafkaConsumerProps());
                endpoint.setProcessor(cqrsUpdate);

                // Register the created Kafka producer in our ThreadLocal so we can later ensure that we flush and close
                // the producers upon server stop
                if (cqrsUpdate instanceof SPARQL_Update_CQRS cqrsAction) {
                    producers.add(Pair.create(topicName, cqrsAction.getProducer()));
                }
            }
        });
    }

    // S1181: Last-resort isolation records failure and completes cleanup at this background or lifecycle
    // boundary.
    @SuppressWarnings("java:S1181")
    @Override
    public void serverStopped(GraphServer server) {
        // Close the producers within the shared shutdown budget. close(timeout) sends what is buffered and waits for it
        // up to the timeout, then closes regardless; an unbounded flush() could block for as long as the broker is down
        // and use up Kubernetes' termination grace period. HTTP has already drained, and each CQRS request waits for
        // its own send to be acknowledged, so normally nothing is left to send.
        producers.forEach(pair -> {
            String topic = pair.getLeft();
            Producer<?,?> producer = pair.getRight();
            Duration timeLeft = server.shutdownTimeLeft(Duration.ofSeconds(10));
            try {
                LOG.info("Closing Kafka Producer for topic {} (waiting up to {} ms)", topic, timeLeft.toMillis());
                long start = System.nanoTime();
                producer.close(timeLeft);
                if (Duration.ofNanos(System.nanoTime() - start).compareTo(timeLeft) >= 0 && !timeLeft.isZero()) {
                    LOG.warn("Kafka Producer for topic {} did not close within {} ms; any unsent CQRS updates were dropped",
                             topic, timeLeft.toMillis());
                } else {
                    LOG.info("Closed Kafka Producer for topic {} successfully", topic);
                }
            } catch (Throwable e) {
                LOG.warn("Error closing Kafka Producer for topic {}", topic, e);
            }
        });
        producers.clear();
    }

    /** Registers a producer to close at shutdown; for tests */
    void addProducer(String topic, Producer<?, ?> producer) {
        producers.add(Pair.create(topic, producer));
    }

    private String endpointName(GraphDatasetHandle dap, GraphEndpoint endpoint) {
        if (endpoint.isUnnamed()) {
            return dap.getName();
        }
        return dap.getName() + "/" + endpoint.getName();
    }

    private static String getTopicFromContext(Context context) {
        if (context == null) {
            return null;
        }
        return context.get(symKafkaTopic);
    }
}
