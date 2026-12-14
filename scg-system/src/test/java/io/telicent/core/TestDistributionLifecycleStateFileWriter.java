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

import io.telicent.smart.cache.distribution.lifecycle.DistributionLifecycleState;
import io.telicent.smart.cache.distribution.lifecycle.store.DistributionLifecycleStateStore;
import io.telicent.smart.cache.security.data.distribution.DistributionLifecycleStateFile;
import org.apache.jena.graph.NodeFactory;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TestDistributionLifecycleStateFileWriter {

    private static final String APPLICATION = "smart-cache-graph";
    private static final String ACTIVE = "http://example.org/distributions/active";
    private static final String WITHDRAWN = "http://example.org/distributions/withdrawn";
    private static final Duration RETRY_DELAY = Duration.ofMillis(20);

    private Path directory;
    private Path stateFile;

    @BeforeEach
    void setup() throws IOException {
        this.directory = Files.createTempDirectory("scg-state-file-writer");
        this.stateFile = this.directory.resolve("state.json");
    }

    @AfterEach
    void cleanup() throws IOException {
        try (Stream<Path> paths = Files.walk(this.directory)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
        }
    }

    private static DistributionLifecycleStateStore storeWith(Map<String, DistributionLifecycleState> states) {
        DistributionLifecycleStateStore store = mock(DistributionLifecycleStateStore.class);
        when(store.getLifecycleStates()).thenReturn(states);
        return store;
    }

    private DistributionLifecycleStateFileWriter writer(DistributionLifecycleStateStore store, Duration writeDelay) {
        return writer(store, writeDelay, DistributionLifecycleStateFileWriter.NO_LISTENER);
    }

    private DistributionLifecycleStateFileWriter writer(DistributionLifecycleStateStore store, Duration writeDelay,
                                                        DistributionLifecycleStateFileWriter.PublicationListener listener) {
        return new DistributionLifecycleStateFileWriter(this.stateFile, APPLICATION, () -> store, listener, writeDelay,
                                                        RETRY_DELAY, Duration.ofMillis(100));
    }

    @Test
    void write_producesAFileTheLifecycleFiltersRead() {
        // given
        DistributionLifecycleStateStore store = storeWith(Map.of(ACTIVE, DistributionLifecycleState.Active, WITHDRAWN,
                                                                 DistributionLifecycleState.Withdrawn));
        try (var writer = new DistributionLifecycleStateFileWriter(this.stateFile, APPLICATION, () -> store)) {
            // when
            writer.write();
        }

        // then - read with the same reader, and application check, that query filters and readiness use
        DistributionLifecycleStateFile reader = new DistributionLifecycleStateFile(this.stateFile, APPLICATION);
        assertTrue(reader.available());
        assertEquals(Set.of(NodeFactory.createURI(ACTIVE)), reader.activeGraphNodes());
        assertEquals("Withdrawn", reader.distributionState(WITHDRAWN));
        assertFalse(Files.exists(Path.of(this.stateFile + ".tmp")), "Temporary file should have been moved into place");
    }

    @Test
    void write_replacesThePreviousStates() {
        // given
        DistributionLifecycleStateStore store = storeWith(Map.of(ACTIVE, DistributionLifecycleState.Active));
        try (var writer = new DistributionLifecycleStateFileWriter(this.stateFile, APPLICATION, () -> store)) {
            writer.write();

            // when
            when(store.getLifecycleStates()).thenReturn(Map.of(ACTIVE, DistributionLifecycleState.Withdrawn));
            writer.write();
        }

        // then
        DistributionLifecycleStateFile reader = new DistributionLifecycleStateFile(this.stateFile, APPLICATION);
        assertEquals(Set.of(), reader.activeGraphNodes());
        assertEquals("Withdrawn", reader.distributionState(ACTIVE));
    }

    @Test
    void accept_manyEventsInQuickSuccession_areCoalescedIntoFewWrites() {
        // given
        DistributionLifecycleStateStore store = storeWith(Map.of(ACTIVE, DistributionLifecycleState.Active));
        try (var writer = writer(store, Duration.ofMillis(200))) {
            // when - e.g. the tracker replaying a long lifecycle topic
            for (int i = 0; i < 1_000; i++) {
                writer.accept(null);
            }

            // then - the file is written, but nowhere near once per event
            Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> Files.exists(this.stateFile));
            verify(store, atMost(2)).getLifecycleStates();
        }
        assertEquals(Set.of(NodeFactory.createURI(ACTIVE)),
                     new DistributionLifecycleStateFile(this.stateFile, APPLICATION).activeGraphNodes());
    }

    @Test
    void accept_afterAWrite_schedulesAnotherWrite() {
        // given
        DistributionLifecycleStateStore store = storeWith(Map.of(ACTIVE, DistributionLifecycleState.Active));
        try (var writer = writer(store, Duration.ofMillis(10))) {
            writer.accept(null);
            Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> Files.exists(this.stateFile));

            // when - a later event changes the state
            when(store.getLifecycleStates()).thenReturn(Map.of(ACTIVE, DistributionLifecycleState.Withdrawn));
            writer.accept(null);

            // then
            DistributionLifecycleStateFile reader = new DistributionLifecycleStateFile(this.stateFile, APPLICATION);
            Awaitility.await()
                      .atMost(Duration.ofSeconds(5))
                      .until(() -> "Withdrawn".equals(reader.distributionState(ACTIVE)));
        }
    }

    @Test
    void close_discardsAPendingWrite() throws InterruptedException {
        // given
        DistributionLifecycleStateStore store = storeWith(Map.of(ACTIVE, DistributionLifecycleState.Active));
        var writer = writer(store, Duration.ofMillis(200));
        writer.accept(null);

        // when
        writer.close();
        writer.accept(null);
        Thread.sleep(400);

        // then
        assertFalse(Files.exists(this.stateFile));
        verify(store, never()).getLifecycleStates();
    }

    @Test
    void write_withoutAStateStore_fails() {
        try (var writer = new DistributionLifecycleStateFileWriter(this.stateFile, APPLICATION, () -> null)) {
            assertThrows(IllegalStateException.class, writer::write);
        }
        assertFalse(Files.exists(this.stateFile));
    }

    @Test
    void scheduledWrite_failure_isRetriedWithoutAnotherEvent() {
        // given - the store fails the first time it is read
        DistributionLifecycleStateStore store = mock(DistributionLifecycleStateStore.class);
        when(store.getLifecycleStates()).thenThrow(new IllegalStateException("closed"))
                                        .thenReturn(Map.of(ACTIVE, DistributionLifecycleState.Active));
        try (var writer = writer(store, Duration.ofMillis(10))) {
            // when - a single event
            writer.accept(null);

            // then - the failed write is retried and published with no further events
            Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> Files.exists(this.stateFile));
            assertFalse(writer.isFailing());
        }
    }

    @Test
    void givenPublishedActiveState_whenWritesFail_thenStaleStateIsWithdrawnAndRetriedUntilPublished()
            throws IOException {
        // given - an Active distribution has been published
        DistributionLifecycleStateStore store = storeWith(Map.of(ACTIVE, DistributionLifecycleState.Active));
        RecordingListener listener = new RecordingListener();
        DistributionLifecycleStateFile reader = new DistributionLifecycleStateFile(this.stateFile, APPLICATION);
        try (var writer = writer(store, Duration.ofMillis(10), listener)) {
            writer.write();
            assertEquals(Set.of(NodeFactory.createURI(ACTIVE)), reader.activeGraphNodes());

            // when - the authoritative state changes to Withdrawn, but the temporary file can't be written
            when(store.getLifecycleStates()).thenReturn(Map.of(ACTIVE, DistributionLifecycleState.Withdrawn));
            Path blocker = Path.of(this.stateFile + ".tmp");
            Files.createDirectory(blocker);
            Files.writeString(blocker.resolve("keep"), "makes the directory non-empty so it can't simply be deleted");
            writer.accept(null);

            // then - the failure is reported and the stale Active state no longer authorises queries
            Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> listener.failures > 0);
            assertTrue(writer.isFailing());
            assertFalse(Files.exists(this.stateFile), "Stale state file should have been withdrawn");
            assertEquals(Set.of(), reader.activeGraphNodes(), "Stale Active distribution must not remain visible");
            assertNull(reader.distributionState(ACTIVE));

            // when - the blockage clears, with no further lifecycle events
            Files.delete(blocker.resolve("keep"));
            Files.delete(blocker);

            // then - the retry publishes the current state and reports recovery
            Awaitility.await()
                      .atMost(Duration.ofSeconds(5))
                      .until(() -> "Withdrawn".equals(reader.distributionState(ACTIVE)));
            Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> listener.recoveries > 0);
            assertFalse(writer.isFailing());
            assertEquals(1, listener.failures, "Repeated retry failures should be reported once");
            assertEquals(Set.of(), reader.activeGraphNodes());
        }
    }

    @Test
    void failedWrite_withdrawsAStaleBackupTheReaderWouldFallBackTo() throws IOException {
        // given - a backup left by an earlier Graph version marks the distribution Active
        Files.writeString(Path.of(this.stateFile + ".bak"),
                          "{\"application\":\"" + APPLICATION + "\",\"distributions\":{\"" + ACTIVE + "\":\"Active\"}}");
        DistributionLifecycleStateStore store = mock(DistributionLifecycleStateStore.class);
        when(store.getLifecycleStates()).thenThrow(new IllegalStateException("unavailable"));
        try (var writer = writer(store, Duration.ofMillis(10))) {
            // when
            assertThrows(IllegalStateException.class, writer::write);

            // then
            assertFalse(Files.exists(Path.of(this.stateFile + ".bak")));
            assertEquals(Set.of(), new DistributionLifecycleStateFile(this.stateFile, APPLICATION).activeGraphNodes());
        }
    }

    private static final class RecordingListener implements DistributionLifecycleStateFileWriter.PublicationListener {
        private volatile int failures;
        private volatile int recoveries;

        @Override
        public void failed(RuntimeException error) {
            this.failures++;
        }

        @Override
        public void recovered() {
            this.recoveries++;
        }
    }
}
