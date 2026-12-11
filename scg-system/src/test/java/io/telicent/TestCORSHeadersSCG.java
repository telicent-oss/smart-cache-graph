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

package io.telicent;

import io.telicent.core.SmartCacheGraph;
import io.telicent.jena.abac.core.Attributes;
import org.apache.jena.fuseki.main.FusekiServer;
import org.apache.jena.fuseki.system.FusekiLogging;
import org.apache.jena.http.HttpEnv;
import org.apache.jena.http.HttpLib;
import org.apache.jena.riot.web.HttpNames;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

import static org.apache.jena.graph.Graph.emptyGraph;
import static org.apache.jena.http.HttpLib.execute;
import static org.apache.jena.http.HttpLib.toRequestURI;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class TestCORSHeadersSCG {

    private static final String EXPECTED_ALLOWED_HEADERS = "X-Requested-With,Content-Type,Accept,Origin,Last-Modified,Authorization,Custom-Header";

    private static FusekiServer server;

    @BeforeAll
    static void createAndSetupFusekiServer() throws Exception {
        LibTestsSCG.setupAuthentication();
        FusekiLogging.setLogging();
        Attributes.buildStore(emptyGraph);
        server = SmartCacheGraph.construct("--port=0", "--empty", "--CORS=src/test/files/cors.properties").start();
    }

    @AfterAll
    static void stopServer() throws Exception {
        if (server != null) {
            server.stop();
        }
        LibTestsSCG.teardownAuthentication();
    }

    @Test
    void jena_access_control_allow_headers() {
        // given
        String originalHeaders = "X-Requested-With, Content-Type, Accept, Origin, Last-Modified, Authorization";
        // when
        HttpResponse<InputStream> response = makeOptionsCallWithGivenAllowHeaders(originalHeaders);
        // then
        assertEquals(200, response.statusCode());
        String actualAllowedHeaders = HttpLib.responseHeader(response, HttpNames.hAccessControlAllowHeaders);
        assertEquals(EXPECTED_ALLOWED_HEADERS, actualAllowedHeaders, "Headers in request not as expected");
    }

    @Test
    void scg_access_control_allow_header() {
        // given
        String scgHeaders = "Content-Type, Custom-Header";
        // when
        HttpResponse<InputStream> response = makeOptionsCallWithGivenAllowHeaders(scgHeaders);
        // then
        assertEquals(200, response.statusCode());
        String actualAllowedHeaders = HttpLib.responseHeader(response, HttpNames.hAccessControlAllowHeaders);
        assertEquals(EXPECTED_ALLOWED_HEADERS, actualAllowedHeaders, "Headers in request not as expected");
    }


    @Test
    void invalid_access_control_allow_header() {
        // given
        String scgHeaders = "Content-Type, Rubbish-Header";
        // when
        HttpResponse<InputStream> response = makeOptionsCallWithGivenAllowHeaders(scgHeaders);
        // then
        assertEquals(200, response.statusCode());
        String actualAllowedHeaders = HttpLib.responseHeader(response, HttpNames.hAccessControlAllowHeaders);
        assertNull(actualAllowedHeaders, "No headers expected given invalid request");
    }

    @Test
    void chart_cors_exposes_retry_after_on_actual_responses() throws Exception {
        FusekiServer chartServer = SmartCacheGraph.construct(
                "--port=0", "--empty", "--CORS=../charts/graph/files/cors.properties").start();
        try {
            HttpRequest request = HttpLib.requestBuilderFor(chartServer.serverURL() + "$/ping")
                    .uri(toRequestURI(chartServer.serverURL() + "$/ping"))
                    .header("Origin", "http://localhost:5173")
                    .GET().build();
            HttpResponse<String> response = HttpEnv.getDftHttpClient().send(
                    request, HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode());
            assertEquals("http://localhost:5173",
                    response.headers().firstValue("Access-Control-Allow-Origin").orElseThrow());
            Set<String> exposed = Arrays.stream(response.headers()
                    .firstValue("Access-Control-Expose-Headers").orElseThrow().split(","))
                    .map(String::trim).collect(Collectors.toSet());
            assertEquals(Set.of("Cache-Control", "Content-Language", "Content-Length", "Content-Type",
                    "Expires", "Last-Modified", "Pragma", "Retry-After"), exposed);
        } finally {
            chartServer.stop();
        }
    }

    private HttpResponse<InputStream> makeOptionsCallWithGivenAllowHeaders(String accessControlRequestHeaders) {
        HttpRequest.Builder builder =
                HttpLib.requestBuilderFor(server.serverURL())
                       .uri(toRequestURI(server.serverURL()))
                       .method("OPTIONS", HttpRequest.BodyPublishers.noBody())
                        .headers("Access-Control-Request-Method", "POST",
                        "Access-Control-Request-Headers",accessControlRequestHeaders,
                        "Origin", "http://localhost:5173")
                ;
        return execute(HttpEnv.getDftHttpClient(), builder.build());
    }
}
