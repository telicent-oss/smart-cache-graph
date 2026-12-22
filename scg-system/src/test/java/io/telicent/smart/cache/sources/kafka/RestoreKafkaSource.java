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

package io.telicent.smart.cache.sources.kafka;

import io.telicent.smart.cache.payloads.RdfPayload;
import io.telicent.smart.cache.sources.kafka.policies.KafkaReadPolicy;
import io.telicent.smart.cache.sources.offsets.MemoryOffsetStore;
import io.telicent.smart.cache.sources.offsets.OffsetStore;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.MockConsumer;
import org.apache.kafka.clients.consumer.OffsetResetStrategy;
import org.apache.kafka.common.utils.Bytes;

import java.lang.reflect.InvocationTargetException;
import java.time.Duration;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.mockito.Mockito.mock;

/** Real KafkaEventSource reset state machine with network-free consumer/admin clients. */
public final class RestoreKafkaSource extends KafkaEventSource<Bytes, RdfPayload> {
    private MockConsumer<Bytes, RdfPayload> mockConsumer;
    /** Consumer group the source commits under, and so the group in its offset store keys */
    public static final String CONSUMER_GROUP = "restore-tests";

    public RestoreKafkaSource(Set<String> topics, KafkaReadPolicy<Bytes, RdfPayload> policy) {
        this(topics, policy, new MemoryOffsetStore());
    }

    /** As Fuseki Kafka builds its sources: committing to an external offset store, which may be {@code null} */
    public RestoreKafkaSource(Set<String> topics, KafkaReadPolicy<Bytes, RdfPayload> policy, OffsetStore offsets) {
        super("localhost:9092", topics, CONSUMER_GROUP, "keyDeserializer", "valueDeserializer", 100,
              policy, false, true, offsets, Duration.ofMinutes(1), new Properties());
        mockConsumer.subscribe(topics);
    }

    @Override
    protected Consumer<Bytes, RdfPayload> createConsumer(Properties properties) {
        mockConsumer = new MockConsumer<>(OffsetResetStrategy.EARLIEST);
        return mockConsumer;
    }

    @Override
    protected AdminClient createAdminClient(Properties properties) {
        return mock(AdminClient.class);
    }


    /** Initializes through the real poll path, on a thread distinct from the restore handler. */
    public void initialize() throws Exception {
        try (var poller = Executors.newSingleThreadExecutor()) {
            poller.submit(() -> poll(Duration.ZERO)).get(5, TimeUnit.SECONDS);
        }
    }

    public boolean resetPending() throws ReflectiveOperationException {
        var flag = KafkaEventSource.class.getDeclaredField("resetInProgress");
        flag.setAccessible(true);
        return flag.getBoolean(this);
    }

    /** Simulates the polling thread reaching its reset-processing step, including the real failure/finally logic. */
    public void pollReset() throws ReflectiveOperationException {
        var pending = KafkaEventSource.class.getDeclaredField("delayedOffsetResets");
        pending.setAccessible(true);
        var apply = KafkaEventSource.class.getDeclaredMethod("performOffsetReset", Map.class);
        apply.setAccessible(true);
        try {
            apply.invoke(this, pending.get(this));
        } catch (InvocationTargetException ex) {
            if (ex.getCause() instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw ex;
        }
    }

    /** Simulates a library upgrade changing the acknowledgement representation. */
    public void useIncompatibleCompletionState() throws ReflectiveOperationException {
        var pending = KafkaEventSource.class.getDeclaredField("delayedOffsetResets");
        pending.setAccessible(true);
        pending.set(this, new java.util.HashMap<>());
    }

    public void awaitRequest() throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!resetPending()) {
            if (System.nanoTime() >= deadline) {
                throw new AssertionError("Restore did not enqueue its Kafka reset");
            }
            Thread.sleep(5);
        }
    }
}
