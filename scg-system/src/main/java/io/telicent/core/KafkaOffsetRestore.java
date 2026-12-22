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

import org.apache.jena.fuseki.kafka.FKS;
import org.apache.jena.kafka.common.FusekiOffsetStore;
import io.telicent.smart.cache.projectors.driver.ProjectorDriver;
import io.telicent.smart.cache.sources.kafka.KafkaEventSource;
import org.apache.kafka.common.TopicPartition;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Modifier;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentMap;

/**
 * Completion-aware bridge for the pinned Fuseki Kafka 3.4.4 / event-source-kafka 1.12.3 libraries.
 * Their public reset method returns after enqueueing work. These versions acknowledge success by clearing the
 * pending-reset map before clearing the volatile in-progress flag; failure clears the flag but retains the map.
 * Enqueueing must hold the source's reset monitor, so its polling thread cannot process a half-enqueued request.
 * Keep all private API access here and fail closed when that contract cannot be inspected. Replace this bridge
 * with a public completion API when the libraries provide one.
 */
public final class KafkaOffsetRestore {
    private KafkaOffsetRestore() { }

    @FunctionalInterface
    public interface Prepared {
        /** Requests all source resets and waits for application by their polling threads. */
        void apply(Duration timeout);
    }

    /** Validates initialized drivers, reset state, keys and topics without changing any offsets. */
    public static Prepared prepare(String connector, FusekiOffsetStore offsets) {
        try {
            Field driversField = FKS.class.getDeclaredField("DRIVERS");
            driversField.setAccessible(true);
            if (!(driversField.get(null) instanceof Map<?, ?> drivers)
                    || !(drivers.get(connector) instanceof Collection<?> running) || running.isEmpty()) {
                throw new IllegalStateException("No running Kafka driver for " + connector);
            }
            List<KafkaEventSource<?, ?>> sources = new ArrayList<>();
            Set<String> topics = new HashSet<>();
            for (Object entry : List.copyOf(running)) {
                if (!(entry instanceof ProjectorDriver<?, ?, ?> driver)
                        || !(driver.getSource() instanceof KafkaEventSource<?, ?> source)) {
                    throw new IllegalStateException("Kafka driver has no reset-capable source: " + connector);
                }
                if (!sources.contains(source)) {
                    sources.add(source);
                    topics.addAll(source.getTopics());
                }
            }
            // Use exactly the pinned library's key decoding (including topics and groups containing hyphens).
            var decoder = FKS.class.getDeclaredMethod("decodeExternalOffsets", FusekiOffsetStore.class, List.class);
            decoder.setAccessible(true);
            Object decoded = decoder.invoke(null, offsets, List.copyOf(topics));
            if (!(decoded instanceof Map<?, ?> values) || values.isEmpty()) {
                throw new IllegalArgumentException("No saved Kafka offsets to restore for " + connector);
            }
            Map<TopicPartition, Long> requested = new HashMap<>();
            for (var entry : values.entrySet()) {
                if (!(entry.getKey() instanceof TopicPartition partition)
                        || !(entry.getValue() instanceof Long position) || position < 0) {
                    throw new IllegalArgumentException("Invalid saved Kafka offset for " + connector);
                }
                requested.put(partition, position);
            }
            List<SourceReset> resets = new ArrayList<>();
            for (KafkaEventSource<?, ?> source : sources) {
                Map<TopicPartition, Long> relevant = new HashMap<>();
                requested.forEach((partition, position) -> {
                    if (source.getTopics().contains(partition.topic())) {
                        relevant.put(partition, position);
                    }
                });
                if (relevant.isEmpty()) {
                    throw new IllegalArgumentException("Saved Kafka offsets do not match source topics for " + connector);
                }
                resets.add(new SourceReset(source, Map.copyOf(relevant), connector));
            }
            return timeout -> {
                if (timeout.isNegative() || timeout.isZero()) {
                    throw new IllegalArgumentException("Kafka reset timeout must be positive");
                }
                long deadline = System.nanoTime() + timeout.toNanos();
                resets.forEach(SourceReset::request);
                resets.forEach(reset -> reset.await(deadline));
            };
        } catch (InvocationTargetException ex) {
            throw new IllegalArgumentException("Cannot decode saved Kafka offsets for " + connector, ex.getCause());
        } catch (ReflectiveOperationException ex) {
            throw new IllegalStateException("Kafka reset completion API is incompatible for " + connector, ex);
        }
    }

    private static final class SourceReset {
        private final KafkaEventSource<?, ?> source;
        private final Map<TopicPartition, Long> offsets;
        private final String connector;
        private final Field inProgress;
        private final Field firstRun;
        private final ConcurrentMap<?, ?> pending;

        SourceReset(KafkaEventSource<?, ?> source, Map<TopicPartition, Long> offsets, String connector)
                throws ReflectiveOperationException {
            this.source = source;
            this.offsets = offsets;
            this.connector = connector;
            inProgress = KafkaEventSource.class.getDeclaredField("resetInProgress");
            firstRun = KafkaEventSource.class.getDeclaredField("firstRun");
            Field pendingField = KafkaEventSource.class.getDeclaredField("delayedOffsetResets");
            var applyReset = KafkaEventSource.class.getDeclaredMethod("performOffsetReset", Map.class);
            inProgress.setAccessible(true);
            firstRun.setAccessible(true);
            pendingField.setAccessible(true);
            if (inProgress.getType() != boolean.class || !Modifier.isVolatile(inProgress.getModifiers())
                    || firstRun.getType() != boolean.class || Modifier.isStatic(firstRun.getModifiers())
                    || !Modifier.isSynchronized(applyReset.getModifiers())
                    || Modifier.isStatic(applyReset.getModifiers())
                    || !(pendingField.get(source) instanceof ConcurrentMap<?, ?> map)) {
                throw new IllegalStateException("Unsupported Kafka reset completion state for " + connector);
            }
            pending = map;
            validateIdle();
        }

        private boolean busy() {
            try {
                return inProgress.getBoolean(source);
            } catch (IllegalAccessException ex) {
                throw new IllegalStateException("Cannot inspect Kafka reset completion for " + connector, ex);
            }
        }

        private void validateIdle() {
            try {
                // A paused source skips initialization and reset processing until its first unpaused poll. Reject
                // during preparation, BEFORE the module-started marker or any connector's reset, so a normal failed
                // restore resumes ingest and lets it initialize. Otherwise every paused retry would time out too.
                if (firstRun.getBoolean(source)) {
                    throw new IllegalStateException("Kafka connector " + connector + " is not initialized; "
                            + "allow ingest to start before retrying restore");
                }
            } catch (IllegalAccessException ex) {
                throw new IllegalStateException("Cannot inspect Kafka startup state for " + connector, ex);
            }
            if (busy()) {
                throw new IllegalStateException("A Kafka reset is already pending for " + connector);
            }
            if (!offsets.keySet().containsAll(pending.keySet())) {
                throw new IllegalStateException("An earlier failed Kafka reset has different partitions for " + connector);
            }
        }

        void request() {
            // The pinned source sets its flag BEFORE populating the pending map. Its polling-thread reset method
            // synchronizes on the source, so use that same monitor until the whole request has been enqueued.
            synchronized (source) {
                validateIdle();
                source.resetOffsets(offsets);
            }
        }

        void await(long deadline) {
            while (busy()) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    throw new IllegalStateException("Timed out waiting for Kafka reset completion for " + connector);
                }
                try {
                    Thread.sleep(Math.min(10, Math.max(1, Duration.ofNanos(remaining).toMillis())));
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Interrupted waiting for Kafka reset completion for " + connector, ex);
                }
            }
            if (!pending.isEmpty()) {
                throw new IllegalStateException("Kafka polling thread failed to apply offsets for " + connector);
            }
        }
    }
}
