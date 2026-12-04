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
import io.telicent.jena.abac.labels.Labels;
import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import io.telicent.core.runtime.GraphDatasetHandle;
import io.telicent.core.runtime.GraphService;
import io.telicent.core.runtime.GraphHttpException;
import io.telicent.core.runtime.GraphRequest;

import org.apache.jena.graph.NodeFactory;
import org.apache.jena.graph.Triple;
import org.apache.jena.sparql.core.DatasetGraphFactory;
import org.openjdk.jmh.annotations.*;
import org.openjdk.jmh.infra.Blackhole;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

import static org.mockito.Mockito.*;

/**
 * Benchmark focused on ABAC evaluation cost, varying label complexity.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
@Warmup(iterations = 3, time = 5)
@Measurement(iterations = 5, time = 10)
@Fork(1)
@State(Scope.Benchmark)
@SuppressWarnings("deprecation")
public class ABACLabelEvaluationBenchmark {

    private static final Logger LOG = LoggerFactory.getLogger(ABACLabelEvaluationBenchmark.class);

    @Param({"1000", "10000"})
    private int tripleCount;

    @Param({"simple", "medium", "complex"})
    private String labelComplexity;

    private DatasetGraphABAC datasetGraph;
    private GraphService dataService;
    private GraphProtocolServlet abacQueryService;
    private GraphRequest httpAction;

    private Label dataLabel;

    private static final HttpServletRequest MOCK_REQUEST = mock(io.telicent.servlet.auth.jwt.servlet5.AuthenticatedHttpServletRequest.class);
    private static final HttpServletResponse MOCK_RESPONSE = mock(HttpServletResponse.class);
    private static final ServletContext SERVLET_CONTEXT = mock(ServletContext.class);

    @Setup(Level.Trial)
    public void setup() throws IOException {
        // 1. ABAC dataset with attribute store
        AttributesStoreLocal store = new AttributesStoreLocal();
        // "user" is the identity used by GraphProtocolServlet below
        switch (labelComplexity) {
            case "simple" -> store.put("user", AttributeValueSet.of("nationality:GBR", "clearance:O"));
            case "medium" -> store.put("user", AttributeValueSet.of("nationality:GBR", "nationality:USA", "clearance:S"));
            case "complex" -> store.put("user", AttributeValueSet.of("nationality:GBR", "nationality:USA", "nationality:NOR", "clearance:TS"));
            default -> store.put("user", AttributeValueSet.of("nationality:GBR", "clearance:O"));
        }

        datasetGraph = new DatasetGraphABAC(
                DatasetGraphFactory.createTxnMem(),
                null,
                Labels.createLabelsStoreMem(),
                Label.fromText("DEFAULT"),
                store
        );

        dataLabel = Label.fromText(labelExpressionForComplexity(labelComplexity));
        for (int i = 0; i < tripleCount; i++) {
            Triple t = Triple.create(
                    NodeFactory.createURI("urn:s:" + (i % (tripleCount / 10 + 1))),
                    NodeFactory.createURI("urn:p:" + (i % 17)),
                    NodeFactory.createLiteralString("o-" + i)
            );
            datasetGraph.getDefaultGraph().add(t);
            datasetGraph.labelsStore().add(t.getSubject(), t.getPredicate(), t.getObject(), dataLabel);
        }

        dataService = GraphService.newBuilder(datasetGraph).addEndpoint(io.telicent.core.runtime.GraphOperation.Query).build();

        abacQueryService = new GraphProtocolServlet(new GraphDatasetHandle("ABACBenchmark",dataService));

        configureMocks();
        httpAction = createHttpAction();
        configureHttpActionWithDataService();
    }

    @TearDown(Level.Trial)
    public void tearDown() {
        if (datasetGraph != null) {
            datasetGraph.close();
        }
        if (dataService != null) {
            // Dataset lifecycle is owned by closeResources().
        }
    }

    @Benchmark
    public void benchmarkAbacQuery(Blackhole bh) throws Exception {
        try {
            abacQueryService.service((jakarta.servlet.ServletRequest)MOCK_REQUEST,(jakarta.servlet.ServletResponse)MOCK_RESPONSE);
        } catch (GraphHttpException ex) {
            bh.consume(ex.getMessage());
        }
        bh.consume(datasetGraph.size());
    }

    private void configureMocks() throws IOException {
        when(MOCK_REQUEST.getMethod()).thenReturn("GET");
        String sparql = "SELECT * WHERE { ?s ?p ?o . }";
        when(MOCK_REQUEST.getParameter("query")).thenReturn(sparql);
        when(MOCK_REQUEST.getParameterValues("query")).thenReturn(new String[]{sparql});
        when(MOCK_REQUEST.getRemoteUser()).thenReturn("user");
        when(MOCK_REQUEST.getRequestURI()).thenReturn("/ABACBenchmark");
        when(MOCK_REQUEST.getCharacterEncoding()).thenReturn(StandardCharsets.UTF_8.name());

        when(MOCK_REQUEST.getServletContext()).thenReturn(SERVLET_CONTEXT);

        when(MOCK_REQUEST.getScheme()).thenReturn("http");
        when(MOCK_REQUEST.getServerName()).thenReturn("localhost");
        when(MOCK_REQUEST.getServerPort()).thenReturn(0);

        when(MOCK_REQUEST.getQueryString()).thenReturn("query=" + sparql);

        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        ServletOutputStream servletOutputStream = new ServletOutputStream() {
            @Override
            public boolean isReady() {
                return true;
            }
            @Override
            public void setWriteListener(WriteListener writeListener) {
                // no-op
            }
            @Override
            public void write(int b) {
                buffer.write(b);
            }
        };
        when(MOCK_RESPONSE.getOutputStream()).thenReturn(servletOutputStream);
        when(MOCK_RESPONSE.getWriter()).thenReturn(new PrintWriter(new OutputStreamWriter(buffer, StandardCharsets.UTF_8), true));
    }

    private GraphRequest createHttpAction() {
        return new GraphRequest(
                1L,
                LOG,
                MOCK_REQUEST,
                MOCK_RESPONSE
        );
    }

    private void configureHttpActionWithDataService() {
        GraphDatasetHandle dap = new GraphDatasetHandle("ABACBenchmark", dataService);
        httpAction.dataset(dap);
    }

    private String labelExpressionForComplexity(String complexity) {
        return switch (complexity) {
            case "simple" -> "nationality:GBR & clearance:O";
            case "medium" -> "(nationality:GBR | nationality:USA) & clearance:S";
            case "complex" -> "(nationality:GBR | nationality:USA | nationality:NOR) & (clearance:S | clearance:TS)";
            default -> "nationality:GBR & clearance:O";
        };
    }
}
