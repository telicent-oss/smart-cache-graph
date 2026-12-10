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

import io.telicent.smart.cache.sources.TelicentHeaders;
import io.telicent.smart.cache.sources.kafka.KafkaTestCluster;
import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.jena.fuseki.server.CounterSet;
import io.telicent.core.runtime.GraphEndpoint;
import io.telicent.core.runtime.GraphHttpException;
import io.telicent.core.runtime.GraphHandler;
import io.telicent.core.runtime.GraphRequest;

import org.apache.jena.query.QueryParseException;
import org.apache.jena.shared.OperationDeniedException;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.sparql.util.Context;
import org.apache.jena.update.UpdateException;
import org.apache.jena.web.HttpSC;
import org.apache.kafka.clients.producer.MockProducer;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.KafkaException;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.MockedStatic;
import org.slf4j.Logger;

import java.io.IOException;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.mockito.Mockito.*;

@SuppressWarnings({ "unchecked" })
public class TestCQRS {

    @Test
    public void givenNoProducerProperties_whenCreatingAction_thenCreatedWithoutProducer() {
        // Given and When
        GraphHandler action = CQRS.updateAction(KafkaTestCluster.DEFAULT_TOPIC, null);

        // Then
        Assertions.assertInstanceOf(SPARQL_Update_CQRS.class, action);
        SPARQL_Update_CQRS cqrs = (SPARQL_Update_CQRS) action;
        Assertions.assertNull(cqrs.getProducer());
    }

    @Test
    public void givenNullTxnConsumers_whenStartingOperation_thenUpdateCtlCallsDoNothing() {
        // Given
        GraphRequest action = mock(GraphRequest.class);
        Context context = new Context();
        when(action.getContext()).thenReturn(context);
        DatasetGraph dsg = mock(DatasetGraph.class);

        // When
        CQRS.UpdateCQRS update =
                CQRS.startOperation(KafkaTestCluster.DEFAULT_TOPIC, null, action, dsg, null, null, null);
        update.changes().txnCommit();
        update.changes().txnAbort();
    }

    @Test
    public void givenTxnConsumers_whenStartingOperation_thenUpdateCtlCallsConsumers() {
        // Given
        Consumer<GraphRequest> onBegin = mock(Consumer.class);
        Consumer<GraphRequest> onCommit = mock(Consumer.class);
        Consumer<GraphRequest> onAbort = mock(Consumer.class);
        GraphRequest action = mock(GraphRequest.class);
        Context context = new Context();
        when(action.getContext()).thenReturn(context);
        DatasetGraph dsg = mock(DatasetGraph.class);

        // When
        CQRS.UpdateCQRS update =
                CQRS.startOperation(KafkaTestCluster.DEFAULT_TOPIC, null, action, dsg, onBegin, onCommit, onAbort);

        // Then
        verify(onBegin, times(1)).accept(any());
        verifyNoInteractions(onCommit);
        verifyNoInteractions(onAbort);
        update.changes().txnCommit();
        update.changes().txnAbort();
        verify(onCommit, times(1)).accept(any());
        verify(onAbort, times(1)).accept(any());
    }

    @Test
    public void givenDefaultTxnConsumers_whenAbortingOperation_thenAborted() {
        // Given
        GraphRequest action = mock(GraphRequest.class);
        Context context = new Context();
        when(action.getContext()).thenReturn(context);
        DatasetGraph dsg = mock(DatasetGraph.class);

        // When
        CQRS.UpdateCQRS update =
                CQRS.startOperation(KafkaTestCluster.DEFAULT_TOPIC, null, action, dsg, CQRS.onBegin, CQRS.onCommit, CQRS.onAbort);
        update.changes().txnAbort();

        // Then
    }


    private GraphRequest request() {
        var request=mock(jakarta.servlet.http.HttpServletRequest.class);
        when(request.getContentType()).thenReturn("application/x-www-form-urlencoded");
        when(request.getParameterValues("update")).thenReturn(new String[]{"INSERT DATA { <urn:s> <urn:p> 1 }"});
        var response=mock(jakarta.servlet.http.HttpServletResponse.class);
        try {
            when(response.getOutputStream()).thenReturn(new jakarta.servlet.ServletOutputStream() {
                private final java.io.ByteArrayOutputStream body=new java.io.ByteArrayOutputStream();
                @Override public void write(int b) { body.write(b); }
                @Override public boolean isReady() { return true; }
                @Override public void setWriteListener(jakarta.servlet.WriteListener listener) { }
                @Override public String toString() { return body.toString(java.nio.charset.StandardCharsets.UTF_8); }
            });
        } catch(java.io.IOException e) { throw new IllegalStateException(e); }
        var action=new GraphRequest(1,org.slf4j.LoggerFactory.getLogger(TestCQRS.class),request,response);
        action.dataset(new io.telicent.core.runtime.GraphDatasetHandle("/ds",
                new io.telicent.core.runtime.GraphService(org.apache.jena.sparql.core.DatasetGraphFactory.createTxnMem())));
        return action;
    }

    @Test
    public void publishesPatchAndHeadersWithoutChangingReadModel() throws Exception {
        var producer=new MockProducer<String,byte[]>(true,new StringSerializer(),new ByteArraySerializer());
        var action=request();
        when(action.getRequest().getHeader(TelicentHeaders.SECURITY_LABEL)).thenReturn("employee");
        when(action.getRequest().getHeader(TelicentHeaders.DISTRIBUTION_ID)).thenReturn("urn:distribution");
        CQRS.updateActionWithProducer(KafkaTestCluster.DEFAULT_TOPIC,producer).execute(action);
        Assertions.assertEquals(1,producer.history().size());
        var event=producer.history().getFirst();
        Assertions.assertNotNull(event.headers().lastHeader(TelicentHeaders.SECURITY_LABEL));
        Assertions.assertNotNull(event.headers().lastHeader(TelicentHeaders.DISTRIBUTION_ID));
        Assertions.assertTrue(new String(event.value(),java.nio.charset.StandardCharsets.UTF_8).contains("urn:s"));
        // As Fuseki: a form-encoded update is answered with 200 and the "Update succeeded" page
        org.mockito.Mockito.verify(action.getResponse()).setStatus(200);
        Assertions.assertTrue(action.getResponse().getOutputStream().toString().contains("Update succeeded"));
        org.apache.jena.system.Txn.executeRead(action.getActiveDSG(),()->Assertions.assertTrue(action.getActiveDSG().isEmpty()));
        action.getActiveDSG().close();
    }

    @Test
    public void relativeIrisInThePatchResolveAgainstFusekiParseBase() throws Exception {
        var producer=new MockProducer<String,byte[]>(true,new StringSerializer(),new ByteArraySerializer());
        var action=request();
        when(action.getRequest().getParameterValues("update")).thenReturn(new String[]{"INSERT DATA { <thing> <urn:p> 1 }"});
        CQRS.updateActionWithProducer(KafkaTestCluster.DEFAULT_TOPIC,producer).execute(action);
        String patch=new String(producer.history().getFirst().value(),java.nio.charset.StandardCharsets.UTF_8);
        Assertions.assertTrue(patch.contains("<http://server/unset-base/thing>"),patch);
        Assertions.assertFalse(patch.contains("file:"),patch);
        action.getActiveDSG().close();
    }

    @Test
    public void failedPublishReleasesTransactionAndLeavesReadModelUntouched() {
        var producer=new MockProducer<String,byte[]>(true,new StringSerializer(),new ByteArraySerializer());
        producer.sendException=new KafkaException("Unavailable");
        var action=request();
        Assertions.assertThrows(RuntimeException.class,()->CQRS.updateActionWithProducer(KafkaTestCluster.DEFAULT_TOPIC,producer).execute(action));
        Assertions.assertFalse(action.getActiveDSG().isInTransaction());
        org.apache.jena.system.Txn.executeRead(action.getActiveDSG(),()->Assertions.assertTrue(action.getActiveDSG().isEmpty()));
        action.getActiveDSG().close();
    }
}
