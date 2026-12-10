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

import io.telicent.jena.abac.AttributeValueSet;
import io.telicent.jena.abac.core.AttributesStoreLocal;
import io.telicent.jena.abac.core.DatasetGraphABAC;
import io.telicent.core.runtime.GraphProtocolServlet;
import io.telicent.jena.abac.labels.Label;
import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import io.telicent.core.runtime.GraphDatasetHandle;
import io.telicent.core.runtime.GraphService;
import io.telicent.core.runtime.GraphRequest;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.graph.Triple;
import org.apache.jena.sparql.core.DatasetGraphFactory;

import org.openjdk.jmh.annotations.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;

import static io.telicent.jena.abac.labels.Labels.createLabelsStoreMem;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
@State(Scope.Thread)
public class SCGBenchmark {

    private static final Logger LOG = LoggerFactory.getLogger(SCGBenchmark.class);

    @Param({"10", "100", "1000", "10000","1000000"})
    private int arraySize;

    private final Random random = new Random();
    private Triple[] randomisedTriples;
    private static GraphService dataService;
    private static DatasetGraphABAC datasetGraph;
    private static GraphProtocolServlet abacSparqlQueryDataset;
    private static GraphRequest httpAction;

    private static final HttpServletRequest MOCK_REQUEST = mock(io.telicent.servlet.auth.jwt.servlet5.AuthenticatedHttpServletRequest.class);
    private static final HttpServletResponse MOCK_RESPONSE = mock(HttpServletResponse.class);
    private static final ServletContext SERVLET_CONTEXT = mock(ServletContext.class);

    @Setup(Level.Trial)
    public void setup() {
        randomiseTriples();
        createDataService();
        abacSparqlQueryDataset = new GraphProtocolServlet(new GraphDatasetHandle("TestCase",dataService));
        populateGraph(arraySize);
        configureMockRequest();
        httpAction = createHttpAction();
        configureHttpActionWithDataService();
    }

    @TearDown(Level.Trial)
    public void tearDown() {
        closeResources();
    }

    @Benchmark
    public void test_executeQuery() throws Exception {
        abacSparqlQueryDataset.service((jakarta.servlet.ServletRequest)MOCK_REQUEST,(jakarta.servlet.ServletResponse)MOCK_RESPONSE);
    }

    private void randomiseTriples() {
        randomisedTriples = new Triple[arraySize];
        for (int i = 0; i < arraySize; i++) {
            randomisedTriples[i] = generateRandomTriple();
        }
    }

    private Triple generateRandomTriple() {
        int subjectIndex = random.nextInt(arraySize * 2);
        int predicateIndex = random.nextInt(10);
        int objectIndex = random.nextInt(arraySize * 2);

        return Triple.create(
                NodeFactory.createURI("subject-" + subjectIndex),
                NodeFactory.createURI("predicate-" + predicateIndex),
                NodeFactory.createLiteralString("object-" + objectIndex)
        );
    }

    private static void createDataService() {
        AttributesStoreLocal store = new AttributesStoreLocal();
        store.put("user", AttributeValueSet.of("userAttribute"));
        datasetGraph = new DatasetGraphABAC(DatasetGraphFactory.createTxnMem(), "userAttribute", createLabelsStoreMem(), Label.fromText("test"), store);
        dataService = GraphService.newBuilder(datasetGraph).addEndpoint(io.telicent.core.runtime.GraphOperation.Query).build();
    }

    private void populateGraph(int amount) {
        for (int i = 0; i < amount; i++) {
            datasetGraph.getDefaultGraph().add(randomisedTriples[i]);
        }
    }

    private void configureMockRequest() {
        when(MOCK_REQUEST.getMethod()).thenReturn("GET");
        String sparql = "SELECT * WHERE { ?s ?p ?o . }";
        when(MOCK_REQUEST.getParameter("query")).thenReturn(sparql);
        when(MOCK_REQUEST.getParameterValues("query")).thenReturn(new String[]{sparql});
        when(MOCK_REQUEST.getRemoteUser()).thenReturn("user");
        when(MOCK_REQUEST.getRequestURI()).thenReturn("/TestCase");
        when(MOCK_REQUEST.getServletContext()).thenReturn(SERVLET_CONTEXT);
        when(MOCK_REQUEST.getHeaders("Accept")).thenReturn(Collections.enumeration(List.of("application/json")));
        try {
            ServletOutputStream outputStream = mock(ServletOutputStream.class);
            when(MOCK_RESPONSE.getOutputStream()).thenReturn(outputStream);
        } catch (Exception e) {
            LOG.error("Error setting up mock response", e);
        }
    }

    private GraphRequest createHttpAction() {
        return new GraphRequest(1L, LOG,  MOCK_REQUEST, MOCK_RESPONSE);
    }

    private void configureHttpActionWithDataService() {
        GraphDatasetHandle dap = new GraphDatasetHandle("TestCase", dataService);
        httpAction.dataset(dap);
    }

    private void closeResources() {
        if (datasetGraph != null) {
            datasetGraph.close();
        }
        if (dataService != null) {
            // Dataset lifecycle is owned by closeResources().
        }
    }
}