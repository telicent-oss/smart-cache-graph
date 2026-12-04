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
import io.telicent.LibTestsSCG;
import io.telicent.smart.cache.configuration.Configurator;
import io.telicent.smart.cache.configuration.sources.PropertiesSource;
import io.telicent.smart.caches.configuration.auth.AuthConstants;
import io.telicent.core.runtime.GraphServer;
import org.apache.jena.http.HttpEnv;
import org.apache.jena.sparql.core.DatasetGraphFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import static io.telicent.backup.utils.JsonFileUtils.OBJECT_MAPPER;
import static io.telicent.smart.cache.distribution.lifecycle.config.DistributionLifecycleConfiguration.DISTRIBUTION_LIFECYCLE_STATE_FILE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TestDistributionLifecycleReadinessServlet {

    private static final String DATASET_NAME = "/ds";
    private GraphServer server;

    @AfterEach
    void cleanup() {
        DistributionLifecycleReadiness.getInstance().reset();
        Configurator.reset();
        if (server != null) {
            server.stop();
        }
    }

    @Test
    void readinessEndpoint_whenFilteringDisabled_returns200() throws IOException, InterruptedException {
        startServer(new Properties());

        HttpResponse<String> response = getReady();
        JsonNode body = OBJECT_MAPPER.readTree(response.body());

        assertEquals(200, response.statusCode());
        assertTrue(body.get("healthy").booleanValue());
        assertEquals("DISABLED", body.path("config").path("state").textValue());
        assertEquals("Distribution lifecycle filtering is disabled.", body.path("reasons").get(0).textValue());
    }

    @Test
    void readinessEndpoint_whenLifecycleStateUnavailable_returns503() throws IOException, InterruptedException {
        Properties properties = new Properties();
        properties.setProperty(DistributionLifecycleService.ROUTE_TO_NAMED_GRAPHS, "true");
        properties.setProperty(DISTRIBUTION_LIFECYCLE_STATE_FILE,
                               "/no/such/path/to/missing-readiness-state.json");
        startServer(properties);

        HttpResponse<String> response = getReady();
        JsonNode body = OBJECT_MAPPER.readTree(response.body());

        assertEquals(503, response.statusCode());
        assertEquals("EXTERNAL_ONLY", body.path("config").path("state").textValue());
        assertTrue(body.path("reasons").get(0).textValue().contains("still unavailable"));
    }

    @Test
    void readinessEndpoint_whenLifecycleStateAvailable_returns200() throws IOException, InterruptedException {
        Path stateFile = Files.createTempFile("scg-readiness-servlet-", ".json");
        Files.writeString(stateFile, """
                {
                  "application": "scg-test",
                  "distributions": {
                    "urn:distribution:one": "Active"
                  }
                }
                """, StandardCharsets.UTF_8);

        Properties properties = new Properties();
        properties.setProperty(DistributionLifecycleService.ROUTE_TO_NAMED_GRAPHS, "true");
        properties.setProperty(DISTRIBUTION_LIFECYCLE_STATE_FILE, stateFile.toString());
        startServer(properties);

        HttpResponse<String> response = getReady();
        JsonNode body = OBJECT_MAPPER.readTree(response.body());

        assertEquals(200, response.statusCode());
        assertTrue(body.get("healthy").booleanValue());
        assertEquals("READY", body.path("config").path("state").textValue());
        assertEquals("Distribution lifecycle state is usable.", body.path("reasons").get(0).textValue());
    }

    private void startServer(Properties properties) {
        properties.put(AuthConstants.ENV_JWKS_URL, AuthConstants.AUTH_DISABLED);
        Configurator.setSingleSource(new PropertiesSource(properties));
        LibTestsSCG.disableInitialCompaction();
        server = SmartCacheGraph.serverBuilder()
                                .port(0)
                                .add(DATASET_NAME, DatasetGraphFactory.createTxnMem())
                                .build()
                                .start();
    }

    private HttpResponse<String> getReady() throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder()
                                         .uri(URI.create(server.getBaseUri() + "/" + "$/ready"))
                                         .GET()
                                         .build();
        return HttpEnv.getDftHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
    }
}
