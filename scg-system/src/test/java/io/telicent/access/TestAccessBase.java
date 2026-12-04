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

package io.telicent.access;

import io.telicent.LibTestsSCG;
import io.telicent.jena.abac.fuseki.SysFusekiABAC;
import io.telicent.jena.abac.labels.Labels;
import io.telicent.smart.cache.configuration.Configurator;
import io.telicent.core.runtime.GraphServer;
import org.apache.jena.fuseki.system.FusekiLogging;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.testcontainers.shaded.org.apache.commons.io.FileUtils;

import java.io.File;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;

import static io.telicent.LibTestsSCG.tokenHeader;
import static io.telicent.LibTestsSCG.tokenHeaderValue;
import static io.telicent.core.SmartCacheGraph.construct;

public class TestAccessBase {

    private static final Path DIR = Path.of("src/test/files");

    private HttpClient httpClient;

    protected static final String SERVICE_NAME_1 = "ds1";
    protected static final String SERVICE_NAME_2 = "ds2";

    protected GraphServer server;

    @BeforeEach
    void setUp() throws Exception {
        FusekiLogging.setLogging();
        SysFusekiABAC.init();
        LibTestsSCG.setupAuthentication();
        LibTestsSCG.disableInitialCompaction();
        httpClient = HttpClient.newHttpClient();
    }

    @AfterEach
    void clearDown() throws Exception {
        LibTestsSCG.teardownAuthentication();
        if (null != server) {
            server.stop();
        }
        // server.stop() does not close the RocksDB label stores. Close them here otherwise we leak the native
        // handles, which keep holding the OS lock on the labels store and cause "No locks available" failures in
        // other tests that use the same configuration file.
        Labels.rocks.forEach((f, labels) -> {
            try {
                labels.close();
            } catch (Exception e) {
                // Ignore
            }
        });
        Labels.rocks.clear();
        Configurator.reset();
    }

    @AfterAll
    static void afterAll() throws Exception {
        FileUtils.deleteDirectory(new File("target/labels"));
    }

    protected void startServer() {
        final List<String> arguments = List.of("--conf", DIR + "/access-query-test-config.ttl");
        server = construct(arguments.toArray(new String[0])).start();
    }

    /**
     * Calls the upload endpoint passing in two distinct datasets for two different service endpoints
     */
    protected void loadData() {
        LibTestsSCG.uploadFile(server.getBaseUri() + "/" + SERVICE_NAME_1 + "/upload", DIR + "/access-query-data-labelled-ds1.trig");
        LibTestsSCG.uploadFile(server.getBaseUri() + "/" + SERVICE_NAME_2 + "/upload", DIR + "/access-query-data-labelled-ds2.trig");
    }

    protected String callServiceEndpoint(final String requestBody, final String user, final String serviceName, final String endpoint) throws Exception {
        return callServiceEndpoint(requestBody, user, serviceName, endpoint, "");
    }

    protected String callServiceEndpoint(final String requestBody, final String user, final String serviceName, final String endpoint, final String queryParams) throws Exception {
        final String accessQueryUrl = server.getBaseUri() + "/" + serviceName + endpoint + queryParams;
        final String bearerToken = LibTestsSCG.tokenForUser(user, serviceName);
        final HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(accessQueryUrl))
                .header("Content-type", "application/json")
                .header(tokenHeader(), tokenHeaderValue(bearerToken))
                .POST(HttpRequest.BodyPublishers.ofString(requestBody, StandardCharsets.UTF_8))
                .build();
        final HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        return response.body();
    }
}
