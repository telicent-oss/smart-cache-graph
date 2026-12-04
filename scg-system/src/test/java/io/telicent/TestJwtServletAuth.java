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

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jws;
import io.telicent.core.CompactionService;
import io.telicent.core.VersionInfoEndpoints;
import io.telicent.core.RequestIdService;
import io.telicent.backup.BackupEndpoints;
import io.telicent.core.auth.GraphAuthentication;
import io.telicent.core.SmartCacheGraph;
import io.telicent.jena.abac.core.Attributes;
import io.telicent.servlet.auth.jwt.PathExclusion;
import io.telicent.servlet.auth.jwt.verification.JwtVerifier;
import io.telicent.servlet.auth.jwt.verifier.aws.AwsConstants;
import io.telicent.smart.cache.configuration.Configurator;
import io.telicent.smart.cache.configuration.sources.PropertiesSource;
import io.telicent.smart.caches.configuration.auth.AuthConstants;
import org.apache.jena.atlas.web.HttpException;
import io.telicent.core.runtime.GraphServer;
import org.apache.jena.fuseki.main.FusekiMain;
import java.util.List;
import org.apache.jena.http.HttpEnv;
import org.apache.jena.http.HttpLib;
import org.apache.jena.rdf.model.Model;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Properties;

import static graphql.Assert.assertNotEmpty;
import static io.telicent.servlet.auth.jwt.JwtServletConstants.ATTRIBUTE_JWT_VERIFIER;
import static io.telicent.servlet.auth.jwt.JwtServletConstants.ATTRIBUTE_PATH_EXCLUSIONS;
import static org.apache.jena.graph.Graph.emptyGraph;
import static org.apache.jena.http.HttpLib.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

public class TestJwtServletAuth {

    @AfterEach
    void clear() {
        Configurator.reset();
    }

    @Test
    public void test_name() {
        // given
        GraphAuthentication jwtServletAuth = new GraphAuthentication();
        // when
        String name = jwtServletAuth.name();
        // then
        assertNotNull(name);
    }

    @Test
    public void test_prepare_disabledAuth() {
        // given
        disableAuth();
        GraphAuthentication jwtServletAuth = new GraphAuthentication();

        GraphServer.Builder mockBuilder = mock(GraphServer.Builder.class);
        Model mockConfig = mock(Model.class);

        // when
        jwtServletAuth.prepare(mock(), null, mockConfig);

        // then
        verifyNoInteractions(mockBuilder, mockConfig);
    }

    @Test
    public void test_prepare_noVerifier() {
        GraphAuthentication jwtServletAuth = new GraphAuthentication();

        GraphServer.Builder mockBuilder = mock(GraphServer.Builder.class);
        Model mockConfig = mock(Model.class);

        // when
        Throwable actualException = null;
        try {
            jwtServletAuth.prepare(mock(), null, mockConfig);
        } catch (Exception e) {
            actualException = e;
        }

        // then
        verifyNoInteractions(mockBuilder, mockConfig);
        assertInstanceOf(RuntimeException.class, actualException);
    }

    @Test
    @SuppressWarnings("unchecked")
    public void test_prepare_happyPath() {
        // given
        List<PathExclusion> expectedList = List.of(
                new PathExclusion("/$/ping"),
                new PathExclusion("/$/ready"),
                new PathExclusion("/version-info"),
                new PathExclusion("/$/metrics"),
                new PathExclusion("/$/stats")
        );
        GraphAuthentication jwtServletAuth = new GraphAuthentication();
        GraphServer.Builder builder = SmartCacheGraph.serverBuilder().setServletAttribute(ATTRIBUTE_JWT_VERIFIER, new TestJwtVerifier());
        // when
        jwtServletAuth.prepare(builder, null, null);
        // then
        Object actualExclusions = builder.getServletAttribute(ATTRIBUTE_PATH_EXCLUSIONS);
        assertNotNull(actualExclusions);
        List<PathExclusion> actualList = (List<PathExclusion>) actualExclusions;
        assertNotEmpty(actualList);
        assertExclusionListsEqual(expectedList, actualList);
    }

    @Test
    public void test_exclusionLogic() {
        GraphAuthentication jwtServletAuth = new GraphAuthentication();
        CompactionService initialCompaction = new CompactionService ();
        VersionInfoEndpoints versionInfo = new VersionInfoEndpoints();
        Attributes.buildStore(emptyGraph);
        GraphServer server = GraphServer.create().services(List.of(jwtServletAuth, initialCompaction, versionInfo)).configure("--port=0", "--empty")
                .setServletAttribute(ATTRIBUTE_JWT_VERIFIER, new TestJwtVerifier())
                .enablePing(true).enableMetrics(true).enableStats(true)
                                                .build().start();

        // Correct path
        HttpResponse<InputStream> pingResponse = makePOSTCallWithPath(server, "$/ping");
        assertEquals(200, pingResponse.statusCode());

        // Correct path
        HttpResponse<InputStream> metricsResponse = makePOSTCallWithPath(server, "$/metrics");
        assertEquals(200, metricsResponse.statusCode());

        // Correct path
        HttpResponse<InputStream> versionInfoResponse = makeGETCallWithPath(server, "version-info");
        assertEquals(200, versionInfoResponse.statusCode());

        // Only /$/stats itself is excluded
        HttpResponse<InputStream> statsResponse = makeGETCallWithPath(server, "$/stats");
        assertEquals(200, statsResponse.statusCode());

        // Anything under /$/stats needs a token, and the request path is never echoed back
        HttpResponse<InputStream> statsSubResponse = makePOSTCallWithPath(server, "$/stats/unrecognised");
        assertEquals(401, statsSubResponse.statusCode());
        HttpException httpException;

        // Fails - due to Auth not path which is missing
        HttpResponse<InputStream> otherResponse = makePOSTCallWithPath(server, "$/unrecognisedPath");
        assertEquals(401, otherResponse.statusCode());
        httpException = assertThrows(HttpException.class, () -> handleResponseNoBody(otherResponse));
        assertTrue(httpException.getResponse().contains("Unauthorized"));
        server.stop();
    }

    /**
     * Regression test: paths that a raw-URI match would take for an excluded (unauthenticated) path, while the
     * container routes them to a protected servlet, must never reach that servlet without a token
     */
    @Test
    public void test_exclusionLogic_traversalNeverBypassesAuth() {
        GraphServer server = authenticatedServer();
        try {
            List<String> paths = List.of("$/stats/../backups/list", "$/stats/../backups/datasets/list",
                                         "$/stats/%2e%2e/backups/list", "$/stats/%2E%2E/backups/list",
                                         "$/stats/..%2fbackups/list", "$/stats/.%2e/backups/list",
                                         "$/stats//../backups/list", "$/stats/x/../../backups/list",
                                         "$/stats/../compactall", "$/stats/../../ds/access/triples",
                                         "$/ping/../backups/list", "$/ready/../compactall",
                                         "version-info/../backups/list", "$/metrics/..%2fbackups/list",
                                         "$/stats/..;/backups/list", "$/stats/..%5cbackups/list",
                                         "$/stats/%2e/../backups/list", "./backups/list");
            for (String path : paths) {
                for (String method : List.of("GET", "POST")) {
                    HttpResponse<InputStream> response = "GET".equals(method)
                                                         ? makeGETCallWithPath(server, path)
                                                         : makePOSTCallWithPath(server, path);
                    int status = response.statusCode();
                    // 400 from the path filter or 401 from authentication; Grizzly itself rejects a few (e.g. an
                    // encoded backslash, 500) before any filter runs. What matters is that none succeeds.
                    assertTrue(status >= 400, method + " /" + path + " gave " + status + " without a token");
                    assertNotEquals(404, status, method + " /" + path + " reached routing without a token");
                }
            }
            // The protected endpoints themselves still need a token
            assertEquals(401, makeGETCallWithPath(server, "backups/list").statusCode());
            assertEquals(401, makePOSTCallWithPath(server, "$/compactall").statusCode());
        } finally {
            server.stop();
        }
    }

    /**
     * Form bodies are only read (and buffered, up to MAX_REQUEST_BYTES) once the request is authenticated: an
     * oversized form without a token gets 401, not 413
     */
    @Test
    public void test_formBodyNotReadBeforeAuthentication() throws Exception {
        Properties properties = new Properties();
        properties.put("MAX_REQUEST_BYTES", "1024");
        Configurator.addSource(new PropertiesSource(properties));
        GraphServer server = authenticatedServer();
        try {
            String body = "query=" + "x".repeat(8192);
            HttpRequest request = HttpLib.requestBuilderFor(server.getBaseUri() + "/")
                                         .uri(toRequestURI(server.getBaseUri() + "/$/compactall"))
                                         .header("Content-Type", "application/x-www-form-urlencoded")
                                         .POST(HttpRequest.BodyPublishers.ofString(body))
                                         .build();
            HttpResponse<InputStream> response = execute(HttpEnv.getDftHttpClient(), request);
            assertEquals(401, response.statusCode());
        } finally {
            server.stop();
        }
    }

    /**
     * The Request-ID filter runs before authentication, so rejected requests can be correlated with the logs too
     */
    @Test
    public void test_requestIdOnUnauthorizedResponse() {
        GraphServer server = authenticatedServer();
        try {
            HttpResponse<InputStream> response = makeGETCallWithPath(server, "backups/list");
            assertEquals(401, response.statusCode());
            assertTrue(response.headers().firstValue("Request-ID").isPresent(), "No Request-ID on a 401");

        } finally {
            server.stop();
        }
    }

    private static GraphServer authenticatedServer() {
        Attributes.buildStore(emptyGraph);
        return GraphServer.create()
                          .services(List.of(new RequestIdService(), new GraphAuthentication(), new CompactionService(),
                                            new BackupEndpoints(), new VersionInfoEndpoints()))
                          .configure("--port=0", "--empty")
                          .setServletAttribute(ATTRIBUTE_JWT_VERIFIER, new TestJwtVerifier())
                          .enablePing(true).enableMetrics(true).enableStats(true)
                          .build().start();
    }

    private void disableAuth() {
        Properties properties = new Properties();
        properties.put(AuthConstants.ENV_JWKS_URL, AuthConstants.AUTH_DISABLED);
        Configurator.addSource(new PropertiesSource(properties));
    }

    private static class TestJwtVerifier implements JwtVerifier {

        @Override
        public Jws<Claims> verify(String s) {
            return null;
        }
    }

    private static void assertExclusionListsEqual(List<PathExclusion> expected, List<PathExclusion> actual) {
        assertEquals(expected.size(), actual.size());
        for (int i = 0; i < expected.size(); i++) {
            assertEquals(expected.get(i).getPattern(), actual.get(i).getPattern());
        }
    }

    public static HttpResponse<InputStream> makePOSTCallWithPath(GraphServer server, String path) {
        HttpRequest.Builder builder =
                HttpLib.requestBuilderFor(server.getBaseUri() + "/")
                        .uri(toRequestURI(server.getBaseUri() + "/"+ path))
                        .method("POST", HttpRequest.BodyPublishers.noBody());
        return execute(HttpEnv.getDftHttpClient(), builder.build());
    }

    public static HttpResponse<InputStream> makeGETCallWithPath(GraphServer server, String path) {
        HttpRequest.Builder builder =
                HttpLib.requestBuilderFor(server.getBaseUri() + "/")
                        .uri(toRequestURI(server.getBaseUri() + "/" + path))
                        .GET();
        return execute(HttpEnv.getDftHttpClient(), builder.build());
    }

    public static HttpResponse<InputStream> makeAuthPOSTCallWithPath(GraphServer server, String path, String user) {
        return makeAuthCallWithPathForMethod(server, path, user, "POST");
    }

    public static HttpResponse<InputStream> makeAuthGETCallWithPath(GraphServer server, String path, String user) {
        return makeAuthCallWithPathForMethod(server, path, user, "GET");
    }

    public static HttpResponse<InputStream> makeAuthCallWithCustomToken(GraphServer server, String path, String jwt, String method) {
        HttpRequest.Builder builder =
                HttpLib.requestBuilderFor(server.getBaseUri() + "/")
                       .uri(toRequestURI(server.getBaseUri() + "/" + path))
                       .headers(AwsConstants.HEADER_DATA, jwt)
                       .method(method, HttpRequest.BodyPublishers.noBody());
        return execute(HttpEnv.getDftHttpClient(), builder.build());
    }

    public static HttpResponse<InputStream> makeAuthCallWithPathForMethod(GraphServer server, String path, String user, String method) {
        HttpRequest.Builder builder =
                HttpLib.requestBuilderFor(server.getBaseUri() + "/")
                        .uri(toRequestURI(server.getBaseUri() + "/" + path))
                        .headers(AwsConstants.HEADER_DATA, LibTestsSCG.tokenForUser(user))
                        .method(method, HttpRequest.BodyPublishers.noBody());
        return execute(HttpEnv.getDftHttpClient(), builder.build());
    }

}
