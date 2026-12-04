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

import io.telicent.access.services.AccessQueryService;
import io.telicent.jena.abac.AttributeValueSet;
import io.telicent.jena.abac.core.AttributesStoreLocal;
import io.telicent.jena.abac.core.DatasetGraphABAC;
import io.telicent.jena.abac.labels.Label;
import io.telicent.jena.abac.labels.Labels;
import io.telicent.smart.cache.security.data.plugins.DataSecurityPlugin;
import io.telicent.smart.cache.security.data.plugins.DataSecurityPluginLoader;
import jakarta.servlet.ServletContext;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import io.telicent.core.runtime.GraphDatasetHandle;
import io.telicent.core.runtime.GraphService;
import io.telicent.core.runtime.GraphRequest;

import org.apache.jena.graph.NodeFactory;
import org.apache.jena.graph.Triple;
import org.apache.jena.sparql.core.DatasetGraphFactory;
import org.apache.jena.sparql.core.Quad;
import org.openjdk.jmh.annotations.*;
import org.openjdk.jmh.infra.Blackhole;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
@Warmup(iterations = 3, time = 5)
@Measurement(iterations = 5, time = 10)
@Fork(1)
@State(Scope.Benchmark)
public class AccessQueryServiceBenchmark {

    private static final Logger LOG = LoggerFactory.getLogger(AccessQueryServiceBenchmark.class);

    @Param({"1000", "10000"})
    private int tripleCount;

    private DatasetGraphABAC datasetGraph;
    private AccessQueryService accessQueryService;
    private GraphRequest httpAction;
    private List<Triple> allTriples;
    private GraphService dataService;

    private static final HttpServletRequest MOCK_REQUEST = mock(io.telicent.servlet.auth.jwt.servlet5.AuthenticatedHttpServletRequest.class);
    private static final HttpServletResponse MOCK_RESPONSE = mock(HttpServletResponse.class);
    private static final ServletContext MOCK_CONTEXT = mock(ServletContext.class);

    @Setup(Level.Trial)
    public void setup() {
        AttributesStoreLocal store = new AttributesStoreLocal();
        store.put("user", AttributeValueSet.of("A"));
        Label dataLabel = Label.fromText("A");
        datasetGraph = new DatasetGraphABAC(
                DatasetGraphFactory.createTxnMem(),
                null,
                Labels.createLabelsStoreMem(),
                dataLabel,
                store
        );
        for (int i = 0; i < tripleCount; i++) {
            Triple triple = Triple.create(
                    NodeFactory.createURI("urn:s:" + i),
                    NodeFactory.createURI("urn:p:" + (i % 17)),
                    NodeFactory.createLiteralString("o-" + i)
            );
            datasetGraph.getDefaultGraph().add(triple);
            datasetGraph.labelsStore().add(Quad.defaultGraphIRI, triple.getSubject(), triple.getPredicate(), triple.getObject(), dataLabel);
        }
        DataSecurityPlugin dataSecurityPlugin = DataSecurityPluginLoader.load();
        accessQueryService = new AccessQueryService(datasetGraph, dataSecurityPlugin);
        allTriples = datasetGraph.getDefaultGraph().find(Triple.ANY).toList();
        configureMocks();
        httpAction = createHttpAction();
        configureHttpActionWithDataService();
    }

    @TearDown(Level.Trial)
    public void tearDown() {
        if (dataService != null) {
            // Dataset lifecycle is owned by closeResources().
        }
        if (datasetGraph != null) {
            datasetGraph.close();
        }
    }

    @Benchmark
    public void benchmarkGetTriples(Blackhole bh) {
        List<Triple> triples = accessQueryService.getTriples(httpAction, Triple.ANY);
        bh.consume(triples.size());
    }

    @Benchmark
    public void benchmarkVisibleTriplesCount(Blackhole bh) {
        int visibleCount = accessQueryService.getVisibleTriplesCount(httpAction, allTriples);
        bh.consume(visibleCount);
    }

    private void configureMocks() {
        when(MOCK_REQUEST.getMethod()).thenReturn("GET");
        when(MOCK_REQUEST.getServletContext()).thenReturn(MOCK_CONTEXT);
        when(MOCK_REQUEST.getRemoteUser()).thenReturn("user");
        when(MOCK_REQUEST.getHeader("Authorization")).thenReturn("Bearer user:user");
    }

    private GraphRequest createHttpAction() {
        return new GraphRequest(1L, LOG, MOCK_REQUEST, MOCK_RESPONSE);
    }

    private void configureHttpActionWithDataService() {
        dataService = GraphService.newBuilder(datasetGraph).build();
        GraphDatasetHandle dap = new GraphDatasetHandle("AccessBenchmark", dataService);
        httpAction.dataset(dap);
    }
}
