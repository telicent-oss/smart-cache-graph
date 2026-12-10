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
import io.telicent.core.runtime.GraphServer;
import io.telicent.jena.abac.core.Attributes;
import org.apache.jena.fuseki.system.FusekiLogging;
import org.apache.jena.http.HttpEnv;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.apache.jena.graph.Graph.emptyGraph;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Without a {@code --CORS} file Graph applies Fuseki's default CORS settings, as the Helm chart passes no file.
 */
class TestCORSDefaultsSCG {
    private static final String ORIGIN = "http://ui.example.com";
    private static GraphServer server;

    @BeforeAll
    static void start() throws Exception {
        LibTestsSCG.setupAuthentication();
        FusekiLogging.setLogging();
        Attributes.buildStore(emptyGraph);
        server = SmartCacheGraph.construct("--port=0", "--empty").start();
    }

    @AfterAll
    static void stop() throws Exception {
        if (server != null) {
            server.stop();
        }
        LibTestsSCG.teardownAuthentication();
    }

    private static HttpResponse<String> preflight(String path, String method, String headers) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(server.getBaseUri() + path))
                                 .method("OPTIONS", HttpRequest.BodyPublishers.noBody())
                                 .header("Origin", ORIGIN)
                                 .header("Access-Control-Request-Method", method)
                                 .header("Access-Control-Request-Headers", headers)
                                 .build();
        return HttpEnv.getDftHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void preflightIsAnsweredWithoutAuthentication() throws Exception {
        // A preflight carries no token; if it reached authentication it would get 401
        var response = preflight("/knowledge/query", "POST", "Authorization, Content-Type");
        assertEquals(200, response.statusCode(), response.body());
        var headers = response.headers();
        assertEquals(ORIGIN, headers.firstValue("Access-Control-Allow-Origin").orElse(null));
        assertEquals("GET,POST,DELETE,PUT,HEAD,OPTIONS,PATCH",
                     headers.firstValue("Access-Control-Allow-Methods").orElse(null));
        assertEquals("X-Requested-With,Content-Type,Accept,Origin,Last-Modified,Authorization",
                     headers.firstValue("Access-Control-Allow-Headers").orElse(null));
        assertEquals("true", headers.firstValue("Access-Control-Allow-Credentials").orElse(null));
        assertEquals("1800", headers.firstValue("Access-Control-Max-Age").orElse(null));
    }

    @Test
    void preflightWithPatchIsAllowed() throws Exception {
        var response = preflight("/knowledge/update", "PATCH", "Content-Type");
        assertEquals(200, response.statusCode(), response.body());
        assertEquals(ORIGIN, response.headers().firstValue("Access-Control-Allow-Origin").orElse(null));
    }

    @Test
    void preflightWithUnlistedHeaderGetsNoCorsHeaders() throws Exception {
        // As Fuseki: 200, but without the CORS headers, so the browser refuses the real request
        var response = preflight("/knowledge/query", "POST", "Security-Label");
        assertEquals(200, response.statusCode(), response.body());
        assertTrue(response.headers().firstValue("Access-Control-Allow-Origin").isEmpty());
    }

    @Test
    void actualRequestExposesFusekiHeaders() throws Exception {
        var request = HttpRequest.newBuilder(URI.create(server.getBaseUri() + "/version-info"))
                                 .header("Origin", ORIGIN).GET().build();
        var response = HttpEnv.getDftHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
        assertEquals(ORIGIN, response.headers().firstValue("Access-Control-Allow-Origin").orElse(null));
        assertEquals("Cache-Control,Content-Language,Content-Length,Content-Type,Expires,Last-Modified,Pragma",
                     response.headers().firstValue("Access-Control-Expose-Headers").orElse(null));
    }

    @Test
    void probesGetTheSameCorsHandling() throws Exception {
        // /$/ping is answered outside the servlet filters; it must still behave like the CORS filter, as on Fuseki
        var preflight = preflight("/$/ping", "GET", "Authorization");
        assertEquals(200, preflight.statusCode());
        assertEquals(ORIGIN, preflight.headers().firstValue("Access-Control-Allow-Origin").orElse(null));
        assertEquals("GET,POST,DELETE,PUT,HEAD,OPTIONS,PATCH",
                     preflight.headers().firstValue("Access-Control-Allow-Methods").orElse(null));
        assertEquals("1800", preflight.headers().firstValue("Access-Control-Max-Age").orElse(null));
        assertTrue(preflight("/$/ping", "GET", "Security-Label").headers()
                                                               .firstValue("Access-Control-Allow-Origin").isEmpty());

        var actual = HttpEnv.getDftHttpClient().send(
                HttpRequest.newBuilder(URI.create(server.getBaseUri() + "/$/ping")).header("Origin", ORIGIN).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, actual.statusCode());
        assertEquals(ORIGIN, actual.headers().firstValue("Access-Control-Allow-Origin").orElse(null));
        assertEquals("Cache-Control,Content-Language,Content-Length,Content-Type,Expires,Last-Modified,Pragma",
                     actual.headers().firstValue("Access-Control-Expose-Headers").orElse(null));

        var options = HttpEnv.getDftHttpClient().send(
                HttpRequest.newBuilder(URI.create(server.getBaseUri() + "/$/ready"))
                           .method("OPTIONS", HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, options.statusCode());
        assertTrue(options.headers().firstValue("Allow").orElse("").contains("GET"));
        assertTrue(options.headers().firstValue("Access-Control-Allow-Origin").isEmpty());
    }
}
