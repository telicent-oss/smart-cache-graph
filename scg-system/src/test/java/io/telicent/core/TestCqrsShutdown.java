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
import io.telicent.smart.cache.configuration.Configurator;
import io.telicent.smart.cache.configuration.sources.PropertiesSource;
import org.apache.kafka.clients.producer.MockProducer;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.apache.jena.sparql.core.DatasetGraphFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/** CQRS producers are closed within the shared shutdown budget, even when the broker is unreachable. */
class TestCqrsShutdown {
    @AfterEach
    void reset() {
        Configurator.reset();
    }

    /** A producer whose broker never answers: flush() would block indefinitely, close(timeout) uses all its timeout */
    static final class UnreachableBrokerProducer extends MockProducer<String, byte[]> {
        final AtomicBoolean flushed = new AtomicBoolean();
        final List<Duration> closeTimeouts;

        UnreachableBrokerProducer(List<Duration> closeTimeouts) {
            super(false, new StringSerializer(), new ByteArraySerializer());
            this.closeTimeouts = closeTimeouts;
        }

        @Override
        public synchronized void flush() {
            flushed.set(true);
            try {
                Thread.sleep(Duration.ofSeconds(30));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        @Override
        public void close(Duration timeout) {
            closeTimeouts.add(timeout);
            try {
                Thread.sleep(timeout);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Test
    void producersShareTheShutdownBudget() {
        Properties properties = new Properties();
        properties.setProperty(GraphServer.SHUTDOWN_TIMEOUT, "300");
        Configurator.setSingleSource(new PropertiesSource(properties));
        CqrsEndpoints cqrs = new CqrsEndpoints();
        List<Duration> timeouts = new CopyOnWriteArrayList<>();
        var first = new UnreachableBrokerProducer(timeouts);
        var second = new UnreachableBrokerProducer(timeouts);
        GraphServer server = GraphServer.create().port(0).loopback(true).services(List.of(cqrs))
                                        .add("/ds", DatasetGraphFactory.createTxnMem()).build().start();
        cqrs.addProducer("one", first);
        cqrs.addProducer("two", second);

        long start = System.nanoTime();
        server.stop();
        Duration took = Duration.ofNanos(System.nanoTime() - start);

        assertFalse(first.flushed.get() || second.flushed.get(), "unbounded flush() must not be called");
        assertEquals(2, timeouts.size());
        assertTrue(timeouts.stream().mapToLong(Duration::toMillis).sum() <= 300, timeouts.toString());
        assertTrue(took.compareTo(Duration.ofSeconds(2)) < 0, "shutdown took " + took);
    }
}
