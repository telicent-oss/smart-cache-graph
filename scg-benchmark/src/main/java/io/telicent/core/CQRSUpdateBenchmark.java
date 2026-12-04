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
import io.telicent.jena.abac.labels.Label;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import io.telicent.core.runtime.GraphDatasetHandle;
import io.telicent.core.runtime.GraphService;
import io.telicent.core.runtime.GraphHandler;
import io.telicent.core.runtime.GraphRequest;
import org.apache.jena.sparql.core.DatasetGraphFactory;
import org.apache.kafka.clients.producer.MockProducer;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringSerializer;

import org.openjdk.jmh.annotations.*;
import org.openjdk.jmh.infra.Blackhole;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

import static io.telicent.jena.abac.labels.Labels.createLabelsStoreMem;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
@Warmup(iterations = 3, time = 5)
@Measurement(iterations = 5, time = 10)
@Fork(1)
@State(Scope.Thread)
public class CQRSUpdateBenchmark {

    private static final Logger LOG = LoggerFactory.getLogger(CQRSUpdateBenchmark.class);

    private static final String SPARQL_UPDATE =
            "PREFIX ex: <http://example.org/> INSERT DATA { ex:s ex:p \"v\" }";

    private DatasetGraphABAC datasetGraph;
    private GraphService dataService;
    private GraphRequest httpAction;
    private GraphHandler updateService;
    private MockProducer<String, byte[]> producer;

    private static final HttpServletRequest MOCK_REQUEST = mock(io.telicent.servlet.auth.jwt.servlet5.AuthenticatedHttpServletRequest.class);
    private static final HttpServletResponse MOCK_RESPONSE = mock(HttpServletResponse.class);
    private static final ServletContext SERVLET_CONTEXT = mock(ServletContext.class);

    @Setup(Level.Trial)
    public void setup() throws IOException {
        createDatasetAndService();
        configureMocks();
        httpAction = createHttpAction();
        configureHttpActionWithDataService();
        producer = new MockProducer<>(true, new StringSerializer(), new ByteArraySerializer());
        updateService = CQRS.updateActionWithProducer("benchmark-topic", producer);
    }

    @TearDown(Level.Trial)
    public void tearDown() {
        closeResources();
    }

    @Benchmark
    public void benchmarkCqrsUpdate(Blackhole bh) throws IOException {
        updateService.execute(httpAction);
        bh.consume(datasetGraph.size());
        bh.consume(producer.history().size());
    }

    private void createDatasetAndService() {
        AttributesStoreLocal store = new AttributesStoreLocal();
        store.put("user", AttributeValueSet.of("UPDATE"));

        datasetGraph = new DatasetGraphABAC(
                DatasetGraphFactory.createTxnMem(),
                null,
                createLabelsStoreMem(),
                Label.fromText("test"),
                store
        );
        dataService = GraphService.newBuilder(datasetGraph).build();
    }

    private void configureMocks() throws IOException {
        when(MOCK_REQUEST.getMethod()).thenReturn("POST");
        when(MOCK_REQUEST.getContentType()).thenReturn("application/x-www-form-urlencoded");
        when(MOCK_REQUEST.getParameterValues("update")).thenReturn(new String[]{SPARQL_UPDATE});
        when(MOCK_REQUEST.getRemoteUser()).thenReturn("user");
        when(MOCK_REQUEST.getCharacterEncoding()).thenReturn(StandardCharsets.UTF_8.name());
        when(MOCK_REQUEST.getServletContext()).thenReturn(SERVLET_CONTEXT);

        byte[] body = SPARQL_UPDATE.getBytes(StandardCharsets.UTF_8);
        ByteArrayInputStream in = new ByteArrayInputStream(body);

        ServletInputStream servletInputStream = new ServletInputStream() {
            @Override
            public boolean isFinished() {
                return in.available() == 0;
            }

            @Override
            public boolean isReady() {
                return true;
            }

            @Override
            public void setReadListener(ReadListener readListener) {
                // not used in benchmark
            }

            @Override
            public int read() {
                return in.read();
            }
        };

        when(MOCK_REQUEST.getInputStream()).thenReturn(servletInputStream);

        // minimal URL info
        when(MOCK_REQUEST.getScheme()).thenReturn("http");
        when(MOCK_REQUEST.getServerName()).thenReturn("localhost");
        when(MOCK_REQUEST.getServerPort()).thenReturn(0);
        when(MOCK_REQUEST.getRequestURI()).thenReturn("/benchmark/update");
        when(MOCK_REQUEST.getQueryString()).thenReturn(null);

        // response – we don't care about body, just avoid NPEs
        ServletOutputStream outputStream = mock(ServletOutputStream.class);
        when(MOCK_RESPONSE.getOutputStream()).thenReturn(outputStream);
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
        GraphDatasetHandle dap = new GraphDatasetHandle("CQRSBenchmark", dataService);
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
