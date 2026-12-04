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

import io.jsonwebtoken.Jwts;
import io.telicent.jena.abac.labels.Labels;
import org.apache.commons.lang3.Strings;
import org.apache.jena.atlas.lib.FileOps;
import io.telicent.core.runtime.GraphLog;
import io.telicent.core.runtime.GraphServer;
import org.apache.jena.fuseki.system.FusekiLogging;
import org.apache.jena.http.HttpOp;
import org.apache.jena.sparql.engine.http.QueryExceptionHTTP;
import org.apache.jena.sparql.exec.RowSet;
import org.apache.jena.sparql.exec.RowSetOps;
import org.apache.jena.sparql.exec.http.QueryExecHTTPBuilder;
import org.apache.jena.web.HttpSC;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.List;
import java.util.Map;

import static io.telicent.TestSmartCacheGraphIntegration.launchServer;
import static org.junit.jupiter.api.Assertions.*;

public abstract class AbstractBearerAuthTests {
    protected static final String DIR = "target/databases";
    private static final String QUERY = "SELECT * {?s ?p ?o}";
    protected static GraphServer server;
    protected static String URL;

    protected static void setupFuseki() {
        FileOps.ensureDir(DIR);
        FileOps.clearAll(DIR);
        FusekiLogging.setLogging();
        LibTestsSCG.disableInitialCompaction();
        server = launchServer("config-simple-auth.ttl");
        URL = "http://localhost:" + server.getPort() + "/ds";
    }

    protected static void teardownFuseki() {
        if (null != server) {
            server.stop();
        }

        // NB - Have to close any open labels stores otherwise we can interfere with other tests that use the same
        //      configuration file
        Labels.rocks.forEach((f, labels) -> {
            try {
                labels.close();
            } catch (Exception e) {
                // Ignore
            }
        });
        Labels.rocks.clear();
    }

    @Test
    void givenValidToken_whenMakingARequest_thenSuccess() {
        // given
        String validToken = LibTestsSCG.tokenForUser("u1");
        // when
        RowSet rowSet = QueryExecHTTPBuilder.service(URL)
                                            .query(QUERY)
                                            .httpHeader(LibTestsSCG.tokenHeader(),
                                                        LibTestsSCG.tokenHeaderValue(validToken))
                                            .select();
        // then
        assertNotNull(rowSet);
        assertEquals(0, RowSetOps.count(rowSet));
    }


    /**
     * Regression test: an HTML form post is wrapped by the form body filter after authentication, and the secured
     * dataset must still find the authenticated user through that wrapper (it was denied with 403)
     */
    @Test
    void givenValidToken_whenPostingQueryAsForm_thenSuccess() {
        // given
        String validToken = LibTestsSCG.tokenForUser("u1");
        // when
        RowSet rowSet = QueryExecHTTPBuilder.service(URL)
                                            .query(QUERY)
                                            .sendMode(org.apache.jena.sparql.exec.http.QuerySendMode.asPostForm)
                                            .httpHeader(LibTestsSCG.tokenHeader(),
                                                        LibTestsSCG.tokenHeaderValue(validToken))
                                            .select();
        // then
        assertNotNull(rowSet);
        assertEquals(0, RowSetOps.count(rowSet));
    }


    private static String verifyRequestFailure(String token, String header, int expectedStatus) {
        // given
        Throwable actual = null;
        try {
            // when
            LibTestsSCG.withLevel(GraphLog.configLog, "ERROR",
                                  () -> QueryExecHTTPBuilder.service(URL)
                                                            .query(QUERY)
                                                            .httpHeader(header, LibTestsSCG.tokenHeaderValue(token))
                                                            .select());
        } catch (Throwable e) {
            actual = e;
        }
        // then
        assertNotNull(actual);
        assertInstanceOf(QueryExceptionHTTP.class, actual);
        QueryExceptionHTTP q = (QueryExceptionHTTP) actual;
        assertEquals(expectedStatus, q.getStatusCode());
        return q.getResponseBody();
    }

    @Test
    void givenValidTokenInWrongHeader_whenMakingARequest_thenUnauthorized() {
        verifyRequestFailure(LibTestsSCG.tokenForUser("u2"), "X-Custom", HttpSC.UNAUTHORIZED_401);
    }

    @Test
    void givenExpiredToken_whenMakingARequest_thenUnauthorized() {
        verifyRequestFailure(LibTestsSCG.tokenBuilder("u1")
                                        .expiration(Date.from(Instant.now().minus(5, ChronoUnit.MINUTES)))
                                        .compact(), LibTestsSCG.tokenHeader(), HttpSC.UNAUTHORIZED_401);
    }

    @Test
    void givenFutureDatedToken_whenMakingARequest_thenUnauthorized() {
        verifyRequestFailure(LibTestsSCG.tokenBuilder("u1")
                                        .notBefore(Date.from(Instant.now().plus(5, ChronoUnit.MINUTES)))
                                        .compact(), LibTestsSCG.tokenHeader(), HttpSC.UNAUTHORIZED_401);
    }

    @Test
    void givenTokenSignedWithWrongKey_whenMakingARequest_thenBadRequest() {
        verifyRequestFailure(
                LibTestsSCG.tokenBuilder("u1").signWith(Jwts.SIG.RS512.keyPair().build().getPrivate()).compact(),
                LibTestsSCG.tokenHeader(), HttpSC.BAD_REQUEST_400);
    }

    @Test
    void givenTokenWithIncorrectKeyId_whenMakingARequest_thenUnauthorized() {
        verifyRequestFailure(
                LibTestsSCG.tokenBuilder("u1").header().keyId("wrong").and().compact(),
                LibTestsSCG.tokenHeader(), HttpSC.UNAUTHORIZED_401);
    }

    @Test
    void givenNonJwtToken_whenMakingARequest_thenUnauthorized() {
        verifyRequestFailure("username:password", LibTestsSCG.tokenHeader(), HttpSC.UNAUTHORIZED_401);
    }

    @Test
    void givenNoRoles_whenMakingARequest_thenForbidden() {
        // Given and When
        String error = verifyRequestFailure(LibTestsSCG.tokenBuilder("u1").compact(), LibTestsSCG.tokenHeader(),
                                            HttpSC.FORBIDDEN_403);

        // Then
        Assertions.assertTrue(Strings.CI.contains(error, "requires roles"));
    }

    @Test
    void givenWrongPermissions_whenMakingARequest_thenForbidden() {
        // Given and When
        String error = verifyRequestFailure(
                LibTestsSCG.tokenBuilder("u1")
                           .claims(Map.of("roles", List.of("USER"), "permissions", List.of("api.other.read")))
                           .compact(),
                LibTestsSCG.tokenHeader(), HttpSC.FORBIDDEN_403);

        // Then
        Assertions.assertTrue(Strings.CI.contains(error, "requires permissions"));
    }

    @Test
    void givenValidTokenForNonExistentUser_whenMakingARequest_thenForbidden() {
        verifyRequestFailure(LibTestsSCG.tokenForUser("u3"), LibTestsSCG.tokenHeader(), 403);
    }

    @Test
    void givenNoToken_whenMakingARequest_thenUnauthorized() {
        // given
        Throwable actual = null;
        try {
            // when
            QueryExecHTTPBuilder.service(URL).query(QUERY).select();
        } catch (Throwable e) {
            actual = e;
        }
        // then
        assertNotNull(actual);
        assertInstanceOf(QueryExceptionHTTP.class, actual);
        QueryExceptionHTTP q = (QueryExceptionHTTP) actual;
        assertEquals(401, q.getStatusCode());
        assertTrue(Strings.CI.contains(q.getMessage(), "Unauthorized"));
    }

    @Test
    void givenNoToken_whenMakingAPingRequest_thenSuccess() {
        // Given

        // When
        String result = HttpOp.httpGetString("http://localhost:" + server.getPort() + "/$/ping");

        // Then
        assertNotNull(result);
    }
}
