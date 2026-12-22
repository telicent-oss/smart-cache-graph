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

import io.telicent.smart.cache.payloads.RdfPayload;
import io.telicent.smart.cache.projectors.driver.ProjectorDriver;
import io.telicent.smart.cache.sources.Event;
import io.telicent.smart.cache.sources.kafka.KafkaEventSource;
import io.telicent.smart.cache.sources.kafka.RestoreKafkaSource;
import io.telicent.smart.cache.sources.kafka.policies.KafkaReadPolicy;
import io.telicent.smart.cache.sources.offsets.MemoryOffsetStore;
import io.telicent.smart.cache.sources.offsets.OffsetStore;
import org.apache.jena.fuseki.kafka.FKS;
import org.apache.jena.kafka.common.FusekiOffsetStore;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.utils.Bytes;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TestKafkaOffsetRestore {
    private static final String CONNECTOR = "/offset-restore-tests";
    private static final String TOPIC = "topic-with-hyphens";
    private RestoreKafkaSource source;
    private KafkaReadPolicy<Bytes, RdfPayload> policy;
    private Map<String, Object> drivers;
    private Object previous;

    @BeforeEach
    @SuppressWarnings({"unchecked", "rawtypes"})
    void setup() throws Exception {
        policy = mock(KafkaReadPolicy.class);
        source = new RestoreKafkaSource(Set.of(TOPIC), policy);
        source.initialize();
        var field = FKS.class.getDeclaredField("DRIVERS");
        field.setAccessible(true);
        drivers = (Map<String, Object>) field.get(null);
        ProjectorDriver<Bytes, RdfPayload, Event<Bytes, RdfPayload>> driver = mock(ProjectorDriver.class);
        when(driver.getSource()).thenAnswer(call -> source);
        previous = drivers.put(CONNECTOR, List.of(driver));
    }

    @AfterEach
    void cleanup() {
        if (previous == null) {
            drivers.remove(CONNECTOR);
        } else {
            drivers.put(CONNECTOR, previous);
        }
        source.close();
    }

    private FusekiOffsetStore offsets(String topic) {
        var saved = FusekiOffsetStore.builder().datasetName(CONNECTOR).consumerGroup("group-with-hyphens").build();
        saved.saveOffset(KafkaEventSource.externalOffsetStoreKey(topic, 0, "group-with-hyphens"), 42L);
        return saved;
    }

    @Test
    void decodesHyphenatedKeysAndWaitsForApplication() throws Exception {
        try (var executor = Executors.newSingleThreadExecutor()) {
            AtomicReference<Map<TopicPartition, Long>> applied = new AtomicReference<>();
            doAnswer(call -> {
                applied.set(Map.copyOf(call.getArgument(0)));
                return null;
            }).when(policy).resetOffsets(anyMap());
            var reset = KafkaOffsetRestore.prepare(CONNECTOR, offsets(TOPIC));
            var completion = executor.submit(() -> reset.apply(Duration.ofSeconds(5)));
            source.awaitRequest();
            assertFalse(completion.isDone());
            verify(policy, never()).resetOffsets(anyMap());
            source.pollReset();
            completion.get(5, TimeUnit.SECONDS);
            assertEquals(Map.of(new TopicPartition(TOPIC, 0), 42L), applied.get());
        }
    }

    /** Replaces the setup's source with one committing to the given offset store */
    private void useSourceWithOffsetStore(OffsetStore store) throws Exception {
        source.close();
        source = new RestoreKafkaSource(Set.of(TOPIC), policy, store);
        source.initialize();
    }

    private static String liveKey() {
        return KafkaEventSource.externalOffsetStoreKey(TOPIC, 0, RestoreKafkaSource.CONSUMER_GROUP);
    }

    private void resetAndApply() throws Exception {
        resetAndApply(offsets(TOPIC));
    }

    private void resetAndApply(FusekiOffsetStore saved) throws Exception {
        try (var executor = Executors.newSingleThreadExecutor()) {
            var reset = KafkaOffsetRestore.prepare(CONNECTOR, saved);
            var completion = executor.submit(() -> reset.apply(Duration.ofSeconds(5)));
            source.awaitRequest();
            source.pollReset();
            completion.get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void restoredOffsetsAreSavedToDiskSoTheySurviveARestartBeforeTheFirstCommit(@TempDir Path directory)
            throws Exception {
        // A sync connector starts from its state file, which holds a newer position than the backup
        File stateFile = directory.resolve("state.json").toFile();
        var live = FusekiOffsetStore.builder().datasetName(CONNECTOR).consumerGroup(RestoreKafkaSource.CONSUMER_GROUP)
                                    .stateFile(stateFile).build();
        live.saveOffset(liveKey(), 99L);
        live.flush();
        useSourceWithOffsetStore(live);

        resetAndApply();

        // Read the state file afresh, as Fuseki Kafka does when it starts the connector after a restart
        var afterRestart = FusekiOffsetStore.builder().datasetName(CONNECTOR)
                                            .consumerGroup(RestoreKafkaSource.CONSUMER_GROUP)
                                            .stateFile(stateFile).build();
        assertEquals(42L, afterRestart.<Long>loadOffset(liveKey()));
    }

    @Test
    void rewindSurvivesABackupAndRestoreAfterTheConsumerGroupChanged(@TempDir Path directory) throws Exception {
        // The state file still holds a higher offset saved under the connector's previous consumer group
        File stateFile = directory.resolve("state.json").toFile();
        var live = FusekiOffsetStore.builder().datasetName(CONNECTOR).consumerGroup(RestoreKafkaSource.CONSUMER_GROUP)
                                    .stateFile(stateFile).build();
        String oldGroupKey = KafkaEventSource.externalOffsetStoreKey(TOPIC, 0, "previous-group");
        live.saveOffset(oldGroupKey, 99L);
        live.saveOffset(liveKey(), 99L);
        // A partition the restore doesn't touch keeps whatever any group saved for it
        String untouchedKey = KafkaEventSource.externalOffsetStoreKey(TOPIC, 1, "previous-group");
        live.saveOffset(untouchedKey, 7L);
        live.flush();
        useSourceWithOffsetStore(live);
        AtomicReference<Map<TopicPartition, Long>> applied = new AtomicReference<>();
        doAnswer(call -> {
            applied.set(Map.copyOf(call.getArgument(0)));
            return null;
        }).when(policy).resetOffsets(anyMap());

        // Restore: rewind partition 0 to 42
        resetAndApply();
        assertEquals(Map.of(new TopicPartition(TOPIC, 0), 42L), applied.get());

        // Back up, as the Kafka backup module does: a copy of the connector's state file
        File backupFile = directory.resolve("backup.json").toFile();
        Files.copy(stateFile.toPath(), backupFile.toPath());
        var backedUp = FusekiOffsetStore.builder().datasetName(CONNECTOR)
                                        .consumerGroup(RestoreKafkaSource.CONSUMER_GROUP)
                                        .stateFile(backupFile).build();
        assertFalse(backedUp.hasOffset(oldGroupKey), "The previous group's offset for a rewound partition is gone");
        assertEquals(7L, backedUp.<Long>loadOffset(untouchedKey));

        // Restore that backup: it must rewind to 42 again, not jump to the previous group's 99
        applied.set(null);
        resetAndApply(backedUp);
        assertEquals(42L, applied.get().get(new TopicPartition(TOPIC, 0)), applied.get().toString());
    }

    @Test
    void offsetsThatCannotBeSavedFailTheRestore() throws Exception {
        useSourceWithOffsetStore(new MemoryOffsetStore() {
            @Override
            protected void flushInternal() {
                throw new IllegalStateException("state file not writable");
            }
        });
        var failure = assertThrows(java.util.concurrent.ExecutionException.class, this::resetAndApply);
        assertInstanceOf(IllegalStateException.class, failure.getCause());
        assertTrue(failure.getCause().getMessage().contains("could not be saved"), failure.getCause().getMessage());
        assertTrue(failure.getCause().getMessage().contains("state file not writable"),
                   failure.getCause().getMessage());
    }

    @Test
    void sourceWithoutAnOffsetStoreIsRejectedBeforeMutation() throws Exception {
        useSourceWithOffsetStore(null);
        var failure = assertThrows(IllegalStateException.class,
                                   () -> KafkaOffsetRestore.prepare(CONNECTOR, offsets(TOPIC)));
        assertTrue(failure.getMessage().contains("no offset store"), failure.getMessage());
        assertFalse(source.resetPending());
        verify(policy, never()).resetOffsets(anyMap());
    }

    @Test
    void incompatibleCompletionStateFailsBeforeRequestingOffsets() throws Exception {
        source.useIncompatibleCompletionState();
        assertThrows(IllegalStateException.class, () -> KafkaOffsetRestore.prepare(CONNECTOR, offsets(TOPIC)));
        assertFalse(source.resetPending());
        verify(policy, never()).resetOffsets(anyMap());
    }

    @Test
    void unmatchedTopicsAndEmptyOffsetsAreRejectedBeforeMutation() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> KafkaOffsetRestore.prepare(CONNECTOR, offsets("other-topic")));
        var empty = FusekiOffsetStore.builder().datasetName(CONNECTOR).build();
        assertThrows(IllegalArgumentException.class, () -> KafkaOffsetRestore.prepare(CONNECTOR, empty));
        assertFalse(source.resetPending());
    }

    @Test
    void missingDriverIsRejectedBeforeMutation() throws Exception {
        drivers.remove(CONNECTOR);
        assertThrows(IllegalStateException.class, () -> KafkaOffsetRestore.prepare(CONNECTOR, offsets(TOPIC)));
        assertFalse(source.resetPending());
    }

    @Test
    void interruptionIsPropagatedWithTheInterruptFlagPreserved() throws Exception {
        var reset = KafkaOffsetRestore.prepare(CONNECTOR, offsets(TOPIC));
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicBoolean interrupted = new AtomicBoolean();
        Thread worker = new Thread(() -> {
            try {
                reset.apply(Duration.ofSeconds(5));
            } catch (RuntimeException ex) {
                failure.set(ex);
                interrupted.set(Thread.currentThread().isInterrupted());
            }
        });
        worker.start();
        try {
            source.awaitRequest();
            worker.interrupt();
            worker.join(5_000);
            assertFalse(worker.isAlive());
            assertInstanceOf(IllegalStateException.class, failure.get());
            assertTrue(interrupted.get());
            verify(policy, never()).resetOffsets(anyMap());
        } finally {
            worker.interrupt();
            worker.join(5_000);
        }
    }

    @Test
    void pollingCannotAcknowledgeAResetBeforeItsOffsetsAreEnqueued() throws Exception {
        var enqueueStarted = new CountDownLatch(1);
        var allowEnqueue = new CountDownLatch(1);
        var enqueueDone = new CountDownLatch(1);
        var pending = new ConcurrentHashMap<TopicPartition, Long>() {
            @Override
            public void putAll(Map<? extends TopicPartition, ? extends Long> offsets) {
                enqueueStarted.countDown();
                try {
                    if (!allowEnqueue.await(5, TimeUnit.SECONDS)) {
                        throw new AssertionError("Enqueue was never released");
                    }
                    super.putAll(offsets);
                    enqueueDone.countDown();
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(ex);
                }
            }
        };
        var field = KafkaEventSource.class.getDeclaredField("delayedOffsetResets");
        field.setAccessible(true);
        field.set(source, pending);
        AtomicReference<Map<TopicPartition, Long>> applied = new AtomicReference<>();
        doAnswer(call -> {
            applied.set(Map.copyOf(call.getArgument(0)));
            // On the broken path the polling thread sees an empty map. Let enqueue finish before the source clears
            // that map, reproducing a false acknowledgement rather than just a failed reset.
            allowEnqueue.countDown();
            assertTrue(enqueueDone.await(5, TimeUnit.SECONDS));
            return null;
        }).when(policy).resetOffsets(anyMap());
        AtomicReference<Throwable> pollFailure = new AtomicReference<>();
        Thread poller = new Thread(() -> {
            try {
                source.pollReset();
            } catch (Throwable ex) {
                pollFailure.set(ex);
            }
        }, "restore-race-poller");
        var reset = KafkaOffsetRestore.prepare(CONNECTOR, offsets(TOPIC));
        try (var executor = Executors.newSingleThreadExecutor()) {
            var completion = executor.submit(() -> reset.apply(Duration.ofSeconds(10)));
            try {
                assertTrue(enqueueStarted.await(5, TimeUnit.SECONDS));
                poller.start();
                long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
                // Wait until the poller either reaches the reset policy (the bug) or blocks behind enqueue (the fix).
                while (poller.getState() != Thread.State.BLOCKED && applied.get() == null && pollFailure.get() == null
                        && System.nanoTime() < deadline) {
                    Thread.sleep(1);
                }
                assertTrue(poller.getState() == Thread.State.BLOCKED || applied.get() != null || pollFailure.get() != null,
                           "Poller did not reach the reset step");
            } finally {
                allowEnqueue.countDown();
                poller.join(5_000);
            }
            assertFalse(poller.isAlive());
            assertNull(pollFailure.get());
            completion.get(5, TimeUnit.SECONDS);
            assertEquals(Map.of(new TopicPartition(TOPIC, 0), 42L), applied.get(),
                         "Completion must acknowledge the requested offsets, never an empty reset");
        }
    }

    @Test
    void sourcePausedBeforeItsFirstPollIsRejectedWithoutAResetAndCanRetryAfterInitialization() throws Exception {
        source.close();
        source = new RestoreKafkaSource(Set.of(TOPIC), policy);
        source.pause();
        try (var poller = Executors.newSingleThreadExecutor(); var restorer = Executors.newSingleThreadExecutor()) {
            assertNull(poller.submit(() -> source.poll(Duration.ofMillis(1))).get(5, TimeUnit.SECONDS));
            var failure = assertThrows(IllegalStateException.class,
                                       () -> KafkaOffsetRestore.prepare(CONNECTOR, offsets(TOPIC)));
            assertTrue(failure.getMessage().contains("not initialized"), failure.getMessage());
            assertFalse(source.resetPending(), "Reject before queueing any irreversible reset");
            verify(policy, never()).resetOffsets(anyMap());
            assertTrue(source.isPaused(), "Validation must not resume delivery itself");

            // A normal restore failure can resume ingest. Its first real poll initializes the source for a retry.
            source.resume();
            assertNull(poller.submit(() -> source.poll(Duration.ZERO)).get(5, TimeUnit.SECONDS));
            source.pause();
            AtomicReference<Map<TopicPartition, Long>> applied = new AtomicReference<>();
            doAnswer(call -> {
                assertTrue(source.isPaused(), "Apply resets without delivering events");
                applied.set(Map.copyOf(call.getArgument(0)));
                return null;
            }).when(policy).resetOffsets(anyMap());
            var reset = KafkaOffsetRestore.prepare(CONNECTOR, offsets(TOPIC));
            var completion = restorer.submit(() -> reset.apply(Duration.ofSeconds(5)));
            source.awaitRequest();
            assertNull(poller.submit(() -> source.poll(Duration.ofMillis(1))).get(5, TimeUnit.SECONDS));
            completion.get(5, TimeUnit.SECONDS);
            assertEquals(Map.of(new TopicPartition(TOPIC, 0), 42L), applied.get());
            assertTrue(source.isPaused());
        }
    }
}
