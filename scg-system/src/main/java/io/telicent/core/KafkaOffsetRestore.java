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
import io.telicent.smart.cache.sources.offsets.OffsetStore;
import org.apache.commons.lang3.StringUtils;
import org.apache.kafka.common.TopicPartition;

import java.lang.reflect.AccessibleObject;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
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
 * <p>
 * A reset only moves the consumer: the source's offset store, which is what a sync connector starts from after a
 * restart, keeps the old offsets until the first batch after the restore is committed. So once every reset has been
 * applied, this also saves the restored offsets to each source's offset store and flushes it to disk. Otherwise a
 * restart before that first commit would resume from the pre-restore offsets and skip the events in between.
 * </p>
 * Keep all private API access here and fail closed when that contract cannot be inspected. Replace this bridge
 * with a public completion API when the libraries provide one.
 */
public final class KafkaOffsetRestore {
    private KafkaOffsetRestore() { }

    @FunctionalInterface
    public interface Prepared {
        /** Requests all source resets, waits for their polling threads to apply them, then saves the offsets. */
        void apply(Duration timeout);
    }

    /**
     * Gets Fuseki Kafka's running drivers for a connector, keyed by its dataset name
     *
     * @param connector Connector's dataset name
     * @return Running drivers, empty if there are none; typed as {@code Object}, as callers must check each one's
     * type before relying on it
     * @throws IllegalStateException If Fuseki Kafka's drivers cannot be inspected
     */
    public static List<Object> runningDrivers(String connector) {
        try {
            if (!(accessible(FKS.class.getDeclaredField("DRIVERS")).get(null) instanceof Map<?, ?> drivers)) {
                throw new IllegalStateException("FKS.DRIVERS is not a map");
            }
            return drivers.get(connector) instanceof Collection<?> running ? List.<Object>copyOf(running) : List.of();
        } catch (ReflectiveOperationException ex) {
            throw new IllegalStateException("Cannot inspect Fuseki Kafka's running drivers for " + connector, ex);
        }
    }

    /** Validates initialized drivers, reset state, offset stores, keys and topics without changing any offsets. */
    public static Prepared prepare(String connector, FusekiOffsetStore offsets) {
        try {
            List<KafkaEventSource<?, ?>> sources = runningSources(connector);
            Set<String> topics = new HashSet<>();
            sources.forEach(source -> topics.addAll(source.getTopics()));
            Map<TopicPartition, Long> requested = decode(connector, offsets, List.copyOf(topics));
            List<SourceReset> resets = new ArrayList<>();
            for (KafkaEventSource<?, ?> source : sources) {
                resets.add(new SourceReset(source, offsetsFor(source, requested, connector), connector,
                                           List.copyOf(topics)));
            }
            return timeout -> apply(resets, timeout);
        } catch (InvocationTargetException ex) {
            throw new IllegalArgumentException("Cannot decode saved Kafka offsets for " + connector, ex.getCause());
        } catch (ReflectiveOperationException ex) {
            throw new IllegalStateException("Kafka reset completion API is incompatible for " + connector, ex);
        }
    }

    private static void apply(List<SourceReset> resets, Duration timeout) {
        if (timeout.isNegative() || timeout.isZero()) {
            throw new IllegalArgumentException("Kafka reset timeout must be positive");
        }
        long deadline = System.nanoTime() + timeout.toNanos();
        resets.forEach(SourceReset::request);
        resets.forEach(reset -> reset.await(deadline));
        resets.forEach(SourceReset::persist);
    }

    private static List<KafkaEventSource<?, ?>> runningSources(String connector) {
        List<Object> running = runningDrivers(connector);
        if (running.isEmpty()) {
            throw new IllegalStateException("No running Kafka driver for " + connector);
        }
        List<KafkaEventSource<?, ?>> sources = new ArrayList<>();
        for (Object entry : running) {
            if (!(entry instanceof ProjectorDriver<?, ?, ?> driver)
                    || !(driver.getSource() instanceof KafkaEventSource<?, ?> source)) {
                throw new IllegalStateException("Kafka driver has no reset-capable source: " + connector);
            }
            if (!sources.contains(source)) {
                sources.add(source);
            }
        }
        return sources;
    }

    private static Map<TopicPartition, Long> decode(String connector, FusekiOffsetStore offsets, List<String> topics)
            throws ReflectiveOperationException {
        // Use exactly the pinned library's key decoding (including topics and groups containing hyphens).
        var decoder = accessible(FKS.class.getDeclaredMethod("decodeExternalOffsets", FusekiOffsetStore.class,
                                                             List.class));
        if (!(decoder.invoke(null, offsets, topics) instanceof Map<?, ?> values) || values.isEmpty()) {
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
        return requested;
    }

    private static Map<TopicPartition, Long> offsetsFor(KafkaEventSource<?, ?> source,
                                                        Map<TopicPartition, Long> requested, String connector) {
        Map<TopicPartition, Long> relevant = new HashMap<>();
        requested.forEach((partition, position) -> {
            if (source.getTopics().contains(partition.topic())) {
                relevant.put(partition, position);
            }
        });
        if (relevant.isEmpty()) {
            throw new IllegalArgumentException("Saved Kafka offsets do not match source topics for " + connector);
        }
        return Map.copyOf(relevant);
    }

    /**
     * Makes a private member of the pinned Fuseki Kafka libraries accessible
     * <p>
     * They offer no public way to find their running drivers, decode their saved offsets, tell when a requested reset
     * has been applied, or reach a source's offset store, all of which a restore needs. Every caller checks the
     * member's type before relying on it and fails closed if it has changed.
     * </p>
     */
    @SuppressWarnings("java:S3011")
    private static <T extends AccessibleObject> T accessible(T member) {
        member.setAccessible(true);
        return member;
    }

    private static final class SourceReset {
        private final KafkaEventSource<?, ?> source;
        private final Map<TopicPartition, Long> offsets;
        private final String connector;
        private final Field inProgress;
        private final Field firstRun;
        private final ConcurrentMap<?, ?> pending;
        private final OffsetStore store;
        private final String consumerGroup;
        private final List<String> knownTopics;
        private final Method keyDecoder;

        SourceReset(KafkaEventSource<?, ?> source, Map<TopicPartition, Long> offsets, String connector,
                    List<String> knownTopics) throws ReflectiveOperationException {
            this.source = source;
            this.offsets = offsets;
            this.connector = connector;
            this.knownTopics = knownTopics;
            // The decoder a later restore of a backup of this store will use, so stale keys are found the same way
            keyDecoder = accessible(FKS.class.getDeclaredMethod("decodeExternalOffsetKey", String.class,
                                                                Collection.class));
            if (keyDecoder.getReturnType() != TopicPartition.class || !Modifier.isStatic(keyDecoder.getModifiers())) {
                throw new IllegalStateException("Unsupported Kafka offset key decoding for " + connector);
            }
            inProgress = accessible(KafkaEventSource.class.getDeclaredField("resetInProgress"));
            firstRun = accessible(KafkaEventSource.class.getDeclaredField("firstRun"));
            Field pendingField = accessible(KafkaEventSource.class.getDeclaredField("delayedOffsetResets"));
            var applyReset = KafkaEventSource.class.getDeclaredMethod("performOffsetReset", Map.class);
            if (inProgress.getType() != boolean.class || !Modifier.isVolatile(inProgress.getModifiers())
                    || firstRun.getType() != boolean.class || Modifier.isStatic(firstRun.getModifiers())
                    || !Modifier.isSynchronized(applyReset.getModifiers())
                    || Modifier.isStatic(applyReset.getModifiers())
                    || !(pendingField.get(source) instanceof ConcurrentMap<?, ?> map)) {
                throw new IllegalStateException("Unsupported Kafka reset completion state for " + connector);
            }
            pending = map;
            // The same store and key the source itself commits to, so a restart starts from what is saved here
            if (!(accessible(KafkaEventSource.class.getDeclaredField("externalOffsetStore"))
                    .get(source) instanceof OffsetStore offsetStore)) {
                throw new IllegalStateException("Kafka connector " + connector + " has no offset store, so its "
                                                        + "restored offsets could not survive a restart");
            }
            if (!(accessible(KafkaEventSource.class.getDeclaredField("consumerGroup"))
                    .get(source) instanceof String group) || StringUtils.isBlank(group)) {
                throw new IllegalStateException("Unsupported Kafka consumer group state for " + connector);
            }
            store = offsetStore;
            consumerGroup = group;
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
                    Thread.sleep(Math.clamp(Duration.ofNanos(remaining).toMillis(), 1L, 10L));
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Interrupted waiting for Kafka reset completion for " + connector, ex);
                }
            }
            if (!pending.isEmpty()) {
                throw new IllegalStateException("Kafka polling thread failed to apply offsets for " + connector);
            }
        }

        /**
         * Saves the applied offsets as the source's committed position and flushes them to disk
         * <p>
         * Entries for the restored partitions saved under any other consumer group are removed first. A backup copies
         * this store's state file, and restoring a backup takes, for each partition, the highest offset across every
         * group in it. A higher offset left over from an earlier group would then win over this rewind, and that later
         * restore would skip the events in between.
         * </p>
         * <p>
         * Ingest is paused throughout a restore, and the reset discarded any commits it had queued, so the polling
         * thread does not write this store concurrently.
         * </p>
         */
        void persist() {
            try {
                staleKeys().forEach(store::deleteOffset);
                offsets.forEach((partition, position) -> store.saveOffset(
                        KafkaEventSource.externalOffsetStoreKey(partition.topic(), partition.partition(),
                                                                consumerGroup), position));
                store.flush();
            } catch (RuntimeException ex) {
                throw new IllegalStateException("Kafka offsets for " + connector + " were reset but could not be "
                                                        + "saved, so a restart would lose them: " + ex.getMessage(), ex);
            }
        }

        /**
         * @return Keys in the store for a restored partition that aren't this source's own key for it, i.e. ones saved
         * under another consumer group. Only a Fuseki Kafka store can be listed, and only it is copied into backups.
         */
        private List<String> staleKeys() {
            if (!(store instanceof FusekiOffsetStore saved)) {
                return List.of();
            }
            List<String> keys = saved.offsets().stream().map(Map.Entry::getKey).toList();
            List<String> stale = new ArrayList<>();
            for (String key : keys) {
                TopicPartition partition = decodeKey(key);
                if (partition != null && offsets.containsKey(partition) && !key.equals(
                        KafkaEventSource.externalOffsetStoreKey(partition.topic(), partition.partition(),
                                                                consumerGroup))) {
                    stale.add(key);
                }
            }
            return stale;
        }

        /** @return The key's topic partition, or {@code null} for a key the library can't decode */
        private TopicPartition decodeKey(String key) {
            try {
                return (TopicPartition) keyDecoder.invoke(null, key, knownTopics);
            } catch (InvocationTargetException ex) {
                if (ex.getCause() instanceof IllegalArgumentException) {
                    return null;
                }
                throw new IllegalStateException("Cannot decode Kafka offset key " + key + " for " + connector,
                                                ex.getCause());
            } catch (IllegalAccessException ex) {
                throw new IllegalStateException("Cannot decode Kafka offset keys for " + connector, ex);
            }
        }
    }
}
