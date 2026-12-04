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

import io.telicent.core.runtime.GraphServer;
import org.apache.jena.kafka.JenaKafkaException;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A Kafka connector that fails to start (e.g. duplicate consumer groups) must fail Graph startup, so the process exits
 * non-zero, rather than be reported as a shutdown
 */
public class TestIngestStartupFailure {

    private static final class FailingIngestion extends GraphIngestionService {
        @Override
        protected void startKafkaConnectors(GraphServer server) {
            throw new JenaKafkaException("found multiple connectors with Group ID test");
        }
    }

    @Test
    public void givenConnectorStartupFails_whenStarting_thenStartupFails() {
        GraphServer server = GraphServer.create()
                                        .services(List.of(new FailingIngestion()))
                                        .configure("--port=0", "--empty")
                                        .build();
        IllegalStateException failure = assertThrows(IllegalStateException.class, server::start);
        assertInstanceOf(JenaKafkaException.class, failure.getCause());
        assertTrue(server.isStopping(), "Server should have been stopped by the failed start");
    }
}
