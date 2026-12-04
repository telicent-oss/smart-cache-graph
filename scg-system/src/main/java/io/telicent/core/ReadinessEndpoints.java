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
import io.telicent.servlet.auth.jwt.JwtServletConstants;
import com.fasterxml.jackson.core.JsonProcessingException;
import io.telicent.core.runtime.GraphProbe;
import org.apache.jena.atlas.lib.Version;
import org.apache.jena.atlas.logging.FmtLog;
import io.telicent.core.runtime.GraphLog;
import io.telicent.core.runtime.KafkaRuntime;
import io.telicent.core.runtime.GraphServer;
import io.telicent.core.runtime.GraphLifecycle;
import org.apache.jena.rdf.model.Model;

import java.nio.charset.StandardCharsets;
import java.util.Set;

import static io.telicent.backup.utils.JsonFileUtils.OBJECT_MAPPER;

/**
 * Modules that provides a proper health checking readiness probe for Smart Cache Graph
 */
public class ReadinessEndpoints implements GraphLifecycle {

    private static final String VERSION =
            Version.versionForClass(ReadinessEndpoints.class).orElse("<development>");

    @Override
    public String name() {
        return "Readiness Probe";
    }

    @Override
    public void prepare(GraphServer.Builder serverBuilder, Set<String> datasetNames, Model configModel) {
        FmtLog.info(GraphLog.configLog, "Telicent Readiness Probe Module (%s)", VERSION);
        // Answered outside the worker pool, so Kubernetes' readiness and liveness probes aren't queued behind slow queries
        serverBuilder.addProbe("/$/ready",
                               () -> readiness(serverBuilder.getServletAttribute(JwtServletConstants.ATTRIBUTE_JWT_VERIFIER)));
    }

    /**
     * Evaluates readiness from in-memory state only, so it is safe to run on the server's I/O thread
     *
     * @param jwtVerifier The configured JWT verifier, or {@code null} if authentication is disabled
     * @return Probe response: 200 if healthy, otherwise 503, with the standard health check JSON
     */
    static GraphProbe.Response readiness(Object jwtVerifier) {
        // Obtain the information used to inform the readiness health check response
        DistributionLifecycleReadiness.Snapshot readiness = DistributionLifecycleReadiness.getInstance().snapshot();
        int failedKafkaThreads = KafkaRuntime.failed();
        int runningKafkaThreads = KafkaRuntime.running();
        int launchedKafkaThreads = KafkaRuntime.launched();
        boolean healthy = readiness.ready() && failedKafkaThreads == 0;

        // Build a response in the format of our standardised Health Check response
        ObjectNode json = OBJECT_MAPPER.createObjectNode();
        json.put("healthy", healthy);
        ArrayNode reasons = json.putArray("reasons");
        reasons.add(readiness.reason());
        if (failedKafkaThreads > 0) {
            reasons.add(String.format("%d Kafka polling threads have failed (%d launched, %d running, %d failed)",
                                      failedKafkaThreads, launchedKafkaThreads, runningKafkaThreads,
                                      failedKafkaThreads));
        }

        ObjectNode config = json.putObject("config");
        config.put("filteringEnabled", readiness.filteringEnabled());
        config.put("trackerEnabled", readiness.trackerEnabled());
        config.put("state", readiness.state().name());
        config.put("launchedKafkaPollThreads", launchedKafkaThreads);
        config.put("failedKafkaPollThreads", failedKafkaThreads);
        config.put("runningKafkaPollThreads", runningKafkaThreads);
        config.put("authentication", jwtVerifier != null ? jwtVerifier.toString() : "disabled");

        byte[] body;
        try {
            body = OBJECT_MAPPER.writerWithDefaultPrettyPrinter().writeValueAsBytes(json);
        } catch (JsonProcessingException e) {
            return new GraphProbe.Response(500, "text/plain;charset=utf-8",
                                           "Failed to serialise readiness".getBytes(StandardCharsets.UTF_8));
        }
        return new GraphProbe.Response(healthy ? 200 : 503, "application/json;charset=utf-8", body);
    }
}
