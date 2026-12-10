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

import io.telicent.LibTestsSCG;
import io.telicent.core.runtime.GraphServer;
import io.telicent.smart.cache.configuration.Configurator;
import io.telicent.smart.cache.configuration.sources.PropertiesSource;
import io.telicent.smart.caches.configuration.auth.AuthConstants;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.jena.sparql.core.DatasetGraphFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Kubernetes' probes ({@code /$/ready} for readiness and liveness, {@code /$/ping}) must answer even when every worker
 * thread is busy, otherwise a pod that is merely busy with slow queries gets restarted.
 */
class TestProbesOutsideWorkerPool {
    private GraphServer server;

    @AfterEach
    void cleanup() {
        if (server != null) {
            server.stop();
        }
        DistributionLifecycleReadiness.getInstance().reset();
        Configurator.reset();
    }

    @Test
    void probesAnswerWhileEveryWorkerIsBusy() throws Exception {
        Properties properties = new Properties();
        properties.put(AuthConstants.ENV_JWKS_URL, AuthConstants.AUTH_DISABLED);
        Configurator.setSingleSource(new PropertiesSource(properties));
        LibTestsSCG.disableInitialCompaction();
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch busy = new CountDownLatch(2);
        server = SmartCacheGraph.serverBuilder().port(0).numServerThreads(1, 2)
                                .add("/ds", DatasetGraphFactory.createTxnMem())
                                .addServlet("/slow", new HttpServlet() {
                                    @Override
                                    protected void doGet(HttpServletRequest request, HttpServletResponse response) {
                                        busy.countDown();
                                        try {
                                            release.await(30, TimeUnit.SECONDS);
                                        } catch (InterruptedException e) {
                                            Thread.currentThread().interrupt();
                                        }
                                    }
                                })
                                .build()
                                .start();
        try (HttpClient http = HttpClient.newHttpClient()) {
            var slow = new ArrayList<CompletableFuture<HttpResponse<String>>>();
            for (int i = 0; i < 2; i++) {
                slow.add(http.sendAsync(HttpRequest.newBuilder(URI.create(server.getBaseUri() + "/slow")).build(),
                                        HttpResponse.BodyHandlers.ofString()));
            }
            assertTrue(busy.await(10, TimeUnit.SECONDS), "Slow requests did not occupy the workers");
            try {
                var ping = http.send(get("/$/ping"), HttpResponse.BodyHandlers.ofString());
                assertEquals(200, ping.statusCode());
                assertEquals("OK\n", ping.body());
                var ready = http.send(get("/$/ready"), HttpResponse.BodyHandlers.ofString());
                assertEquals(200, ready.statusCode(), ready.body());
                assertTrue(ready.body().contains("\"healthy\" : true"), ready.body());
                assertTrue(ready.body().contains("\"authentication\" : \"disabled\""), ready.body());
                // A dataset request waits for a worker
                assertThrows(HttpTimeoutException.class,
                             () -> http.send(get("/ds/query?query=ASK%7B%7D"), HttpResponse.BodyHandlers.ofString()));
            } finally {
                release.countDown();
            }
            for (var future : slow) {
                assertEquals(200, future.get(30, TimeUnit.SECONDS).statusCode());
            }
            assertEquals(405, http.send(HttpRequest.newBuilder(URI.create(server.getBaseUri() + "/$/ready"))
                                                   .PUT(HttpRequest.BodyPublishers.noBody()).build(),
                                        HttpResponse.BodyHandlers.ofString()).statusCode());
        }
    }

    private HttpRequest get(String path) {
        return HttpRequest.newBuilder(URI.create(server.getBaseUri() + path)).timeout(Duration.ofSeconds(2)).GET().build();
    }
}
