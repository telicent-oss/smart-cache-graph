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

import com.fasterxml.jackson.databind.ObjectMapper;
import io.telicent.smart.cache.distribution.lifecycle.DistributionLifecycleState;
import io.telicent.smart.cache.distribution.lifecycle.events.LifecycleAction;
import io.telicent.smart.cache.distribution.lifecycle.events.listeners.DistributionLifecycleListener;
import io.telicent.smart.cache.distribution.lifecycle.store.DistributionLifecycleStateStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * Publishes the current distribution lifecycle states held in the tracker's state store as the small JSON file read by
 * the data security plugin's lifecycle query filters, and by Graph's readiness check.
 * <p>
 * The file only contains the application and the current state of each distribution, not the lifecycle history, so
 * its size is bounded by the number of distributions rather than the number of events.  Writes are coalesced: every
 * lifecycle event requests a write, and at most one write runs per write delay however many events arrive, so
 * replaying a long lifecycle topic does not rewrite the file once per event.  Files are replaced atomically via a
 * sibling {@code .tmp} file so readers never observe a partial write.
 * </p>
 * <p>
 * The published file authorises queries, so a failed write must not leave the previous, possibly stale, file in
 * place.  On failure the writer withdraws the published file, and any {@code .tmp}/{@code .bak} copy the reader would
 * fall back to, so the filters expose no distribution graphs.  It then retries on a timer, with backoff, independently
 * of further lifecycle events, and reports the failure, and later recovery, to its {@link PublicationListener}.
 * </p>
 */
final class DistributionLifecycleStateFileWriter implements DistributionLifecycleListener {

    /**
     * Notified when publishing the state file starts failing, and when it recovers
     */
    interface PublicationListener {
        /**
         * Publishing has started failing, the published state file has been withdrawn
         *
         * @param error Cause of the failure
         */
        void failed(RuntimeException error);

        /**
         * Publishing has succeeded again after a failure
         */
        void recovered();
    }

    static final PublicationListener NO_LISTENER = new PublicationListener() {
        @Override
        public void failed(RuntimeException error) {
            // No-op
        }

        @Override
        public void recovered() {
            // No-op
        }
    };

    private static final Logger LOGGER = LoggerFactory.getLogger(DistributionLifecycleStateFileWriter.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    static final Duration DEFAULT_WRITE_DELAY = Duration.ofMillis(100);
    static final Duration DEFAULT_RETRY_DELAY = Duration.ofSeconds(1);
    static final Duration DEFAULT_MAX_RETRY_DELAY = Duration.ofSeconds(30);
    private static final String TMP_EXTENSION = ".tmp";
    private static final String BAK_EXTENSION = ".bak";

    private final Path stateFile;
    private final String application;
    private final Supplier<DistributionLifecycleStateStore> stateStore;
    private final PublicationListener publicationListener;
    private final Duration writeDelay;
    private final Duration initialRetryDelay;
    private final Duration maxRetryDelay;
    private final AtomicBoolean writePending = new AtomicBoolean(false);
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "distribution-lifecycle-state-file-writer");
        thread.setDaemon(true);
        return thread;
    });
    // Guarded by this
    private boolean failing;
    // Guarded by this
    private Duration nextRetryDelay;

    DistributionLifecycleStateFileWriter(Path stateFile, String application,
                                         Supplier<DistributionLifecycleStateStore> stateStore) {
        this(stateFile, application, stateStore, NO_LISTENER);
    }

    DistributionLifecycleStateFileWriter(Path stateFile, String application,
                                         Supplier<DistributionLifecycleStateStore> stateStore,
                                         PublicationListener publicationListener) {
        this(stateFile, application, stateStore, publicationListener, DEFAULT_WRITE_DELAY, DEFAULT_RETRY_DELAY,
             DEFAULT_MAX_RETRY_DELAY);
    }

    DistributionLifecycleStateFileWriter(Path stateFile, String application,
                                         Supplier<DistributionLifecycleStateStore> stateStore,
                                         PublicationListener publicationListener, Duration writeDelay,
                                         Duration retryDelay, Duration maxRetryDelay) {
        this.stateFile = Objects.requireNonNull(stateFile, "State file cannot be null").toAbsolutePath();
        this.application = Objects.requireNonNull(application, "Application cannot be null");
        this.stateStore = Objects.requireNonNull(stateStore, "State store supplier cannot be null");
        this.publicationListener = Objects.requireNonNullElse(publicationListener, NO_LISTENER);
        this.writeDelay = Objects.requireNonNull(writeDelay, "Write delay cannot be null");
        this.initialRetryDelay = Objects.requireNonNull(retryDelay, "Retry delay cannot be null");
        this.maxRetryDelay = Objects.requireNonNull(maxRetryDelay, "Maximum retry delay cannot be null");
        this.nextRetryDelay = this.initialRetryDelay;
    }

    /**
     * Requests a write of the state file, the tracker calls this after it has applied an action to the state store
     *
     * @param action Lifecycle action
     */
    @Override
    public void accept(LifecycleAction action) {
        requestWrite();
    }

    /**
     * Schedules a write unless one is already pending, which will then include this change
     */
    void requestWrite() {
        scheduleWrite(this.writeDelay);
    }

    private void scheduleWrite(Duration delay) {
        if (this.writePending.compareAndSet(false, true)) {
            try {
                this.scheduler.schedule(this::writePending, delay.toMillis(), TimeUnit.MILLISECONDS);
            } catch (RejectedExecutionException e) {
                // Scheduler has been shut down, i.e. we're closing, so there's nothing left to write to
                this.writePending.set(false);
            }
        }
    }

    private void writePending() {
        // Clear the flag before reading the store so that changes made while we're writing schedule another write
        this.writePending.set(false);
        try {
            write();
        } catch (RuntimeException e) {
            // Already handled by write(), which has withdrawn the file and scheduled a retry
        }
    }

    /**
     * Immediately writes the state file with the current states from the state store
     * <p>
     * If the write fails then the previously published file is withdrawn, the failure is reported, and a retry is
     * scheduled, before the error is rethrown.
     * </p>
     *
     * @throws UncheckedIOException  If the file cannot be written
     * @throws IllegalStateException If the state store is not available
     */
    synchronized void write() {
        try {
            publish();
        } catch (RuntimeException e) {
            onFailure(e);
            throw e;
        }
        onSuccess();
    }

    /**
     * Indicates whether publishing is currently failing
     *
     * @return True if the last write failed
     */
    synchronized boolean isFailing() {
        return this.failing;
    }

    private void publish() {
        DistributionLifecycleStateStore store = this.stateStore.get();
        if (store == null) {
            throw new IllegalStateException("No distribution lifecycle state store is available");
        }
        Map<String, String> distributions = new TreeMap<>();
        for (Map.Entry<String, DistributionLifecycleState> entry : store.getLifecycleStates().entrySet()) {
            distributions.put(entry.getKey(), entry.getValue().name());
        }
        Map<String, Object> content = new LinkedHashMap<>();
        content.put("application", this.application);
        content.put("distributions", distributions);

        Path temporary = sibling(TMP_EXTENSION);
        try {
            Files.createDirectories(this.stateFile.getParent());
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.CREATE,
                                                        StandardOpenOption.TRUNCATE_EXISTING,
                                                        StandardOpenOption.WRITE)) {
                ByteBuffer buffer = ByteBuffer.wrap(MAPPER.writeValueAsBytes(content));
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
                channel.force(true);
            }
            Files.move(temporary, this.stateFile, StandardCopyOption.REPLACE_EXISTING,
                       StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to write distribution lifecycle state file " + this.stateFile, e);
        }
        LOGGER.debug("Wrote {} distribution lifecycle state(s) to {}", distributions.size(), this.stateFile);
    }

    private void onFailure(RuntimeException error) {
        boolean firstFailure = !this.failing;
        this.failing = true;
        Duration retryIn = this.nextRetryDelay;
        LOGGER.error("Failed to publish distribution lifecycle state file {}, distribution graphs are hidden from "
                     + "queries until it is published, retrying in {}", this.stateFile, retryIn, error);
        withdraw();
        if (firstFailure) {
            notifyListener(() -> this.publicationListener.failed(error));
        }
        Duration doubled = retryIn.multipliedBy(2);
        this.nextRetryDelay = doubled.compareTo(this.maxRetryDelay) > 0 ? this.maxRetryDelay : doubled;
        scheduleWrite(retryIn);
    }

    private void onSuccess() {
        this.nextRetryDelay = this.initialRetryDelay;
        if (this.failing) {
            this.failing = false;
            LOGGER.info("Published distribution lifecycle state file {} again after earlier failures", this.stateFile);
            notifyListener(this.publicationListener::recovered);
        }
    }

    /**
     * Removes the published state, and any copy of it the reader falls back to, so stale states stop authorising
     * queries.  A missing file in a writeable location reads as no active distributions.
     */
    private void withdraw() {
        for (Path candidate : new Path[] { this.stateFile, sibling(TMP_EXTENSION), sibling(BAK_EXTENSION) }) {
            try {
                Files.deleteIfExists(candidate);
            } catch (IOException e) {
                LOGGER.error("Unable to withdraw stale distribution lifecycle state file {}", candidate, e);
            }
        }
    }

    private Path sibling(String extension) {
        return Path.of(this.stateFile + extension);
    }

    private static void notifyListener(Runnable notification) {
        try {
            notification.run();
        } catch (RuntimeException e) {
            LOGGER.warn("Distribution lifecycle state file publication listener failed", e);
        }
    }

    /**
     * Stops any further writes and retries, a pending write is discarded as the state file is rewritten from the
     * state store once the tracker has caught up on the next startup
     */
    @Override
    public void close() {
        this.scheduler.shutdownNow();
        try {
            if (!this.scheduler.awaitTermination(5, TimeUnit.SECONDS)) {
                LOGGER.warn("Timed out waiting for distribution lifecycle state file writer to stop");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
