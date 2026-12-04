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

import io.telicent.smart.cache.configuration.Configurator;
import io.telicent.smart.cache.configuration.sources.PropertiesSource;
import io.telicent.smart.caches.configuration.auth.AuthConstants;
import io.telicent.core.runtime.GraphServer;
import org.openjdk.jmh.annotations.*;
import org.openjdk.jmh.infra.Blackhole;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

/**
 * Scenario-level benchmark that:
 *   - starts Smart Cache Graph in-process via MainSmartCacheGraph
 *   - uses the config-graphql-plain.ttl test config (no ABAC, in-memory dataset)
 *   - disables JWT auth and Kafka ingestion
 *   - exercises real HTTP endpoints: /ds/sparql and /ds/graphql
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
@Warmup(iterations = 3, time = 5)
@Measurement(iterations = 5, time = 10)
@Fork(1)
@State(Scope.Benchmark)
public class SCGraphScenarioBenchmark {

    private static final String CONFIG_PATH =
            "scg-system/src/test/files/config-graphql-plain.ttl";

    private static final String DATASET_PATH = "/ds";

    private static final String SIMPLE_NONTRIVIAL_SPARQL_QUERY =
            "SELECT ?s ?p ?o WHERE { ?s ?p ?o } LIMIT 50";

    private static final String GRAPHQL_QUERY_JSON =
            "{\"query\":\"{ __schema { queryType { name } } }\"}";

    private static final String SAMPLE_DATA_PATH =
            "scg-system/src/test/files/data-plain.ttl";

    private GraphServer server;
    private HttpClient httpClient;
    private String baseUrl;

    @Setup(Level.Trial)
    public void startServer() throws Exception {
        Properties properties = new Properties();
        properties.put(AuthConstants.ENV_JWKS_URL, AuthConstants.AUTH_DISABLED);
        properties.put(CompactionService.DISABLE_INITIAL_COMPACTION, "true");
        Configurator.addSource(new PropertiesSource(properties));
        System.setProperty("scg.disable.kafka", "true");
        System.setProperty(CompactionService.DISABLE_INITIAL_COMPACTION, "true");
        server = MainSmartCacheGraph.buildAndRun("--conf", CONFIG_PATH);
        int port = server.getPort();
        baseUrl = "http://localhost:" + port + DATASET_PATH;
        httpClient = HttpClient.newHttpClient();
        uploadSampleData();
    }

    @TearDown(Level.Trial)
    public void stopServer() {
        if (server != null) {
            server.stop();
            server = null;
        }
    }

    @Benchmark
    public void benchmarkSparqlSelect(Blackhole bh) throws Exception {
        String encoded = URLEncoder.encode(SIMPLE_NONTRIVIAL_SPARQL_QUERY, StandardCharsets.UTF_8);
        URI uri = URI.create(baseUrl + "/sparql?query=" + encoded);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(uri)
                .GET()
                .build();

        HttpResponse<String> response =
                httpClient.send(request, HttpResponse.BodyHandlers.ofString());

        bh.consume(response.statusCode());
        bh.consume(response.body());
    }

    @Benchmark
    public void benchmarkGraphQL(Blackhole bh) throws Exception {
        URI uri = URI.create(baseUrl + "/graphql");

        HttpRequest request = HttpRequest.newBuilder()
                .uri(uri)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(GRAPHQL_QUERY_JSON))
                .build();

        HttpResponse<String> response =
                httpClient.send(request, HttpResponse.BodyHandlers.ofString());

        bh.consume(response.statusCode());
        bh.consume(response.body());
    }

    private void uploadSampleData() throws Exception {
        Path dataPath = findRepoFile(SAMPLE_DATA_PATH);
        String data = Files.readString(dataPath, StandardCharsets.UTF_8);
        URI uri = URI.create(baseUrl + "/upload");
        HttpRequest request = HttpRequest.newBuilder()
                .uri(uri)
                .header("Content-Type", "text/turtle")
                .POST(HttpRequest.BodyPublishers.ofString(data))
                .build();
        HttpResponse<String> response =
                httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() >= 400) {
            throw new IllegalStateException("Upload failed: " + response.statusCode());
        }
    }

    private Path findRepoFile(String relativePath) throws IOException {
        Path current = Path.of("").toAbsolutePath();
        while (current != null) {
            Path candidate = current.resolve(relativePath);
            if (Files.exists(candidate)) {
                return candidate;
            }
            current = current.getParent();
        }
        throw new IOException("Unable to locate benchmark data file: " + relativePath);
    }
}
