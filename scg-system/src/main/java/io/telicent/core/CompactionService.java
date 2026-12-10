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

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.telicent.smart.cache.security.data.DataSecurityException;
import io.telicent.smart.cache.storage.CompactCapable;
import io.telicent.smart.cache.security.data.plugins.DataSecurityPlugin;
import io.telicent.smart.cache.security.data.plugins.DataSecurityPluginLoader;
import io.telicent.smart.cache.configuration.Configurator;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.commons.io.FileUtils;
import org.apache.jena.atlas.io.IO;
import org.apache.jena.atlas.lib.Timer;
import org.apache.jena.atlas.lib.Version;
import org.apache.jena.atlas.logging.FmtLog;
import org.apache.jena.dboe.transaction.txn.TransactionCoordinator;
import io.telicent.core.runtime.GraphLog;
import io.telicent.core.runtime.KafkaRuntime;
import io.telicent.core.runtime.GraphServer;
import io.telicent.core.runtime.GraphLifecycle;
import io.telicent.core.runtime.GraphDatasetHandle;
import io.telicent.core.runtime.GraphDatasetRegistry;
import io.telicent.core.runtime.GraphService;
import io.telicent.core.runtime.HttpErrors;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.sparql.core.DatasetGraphWrapper;
import org.apache.jena.base.Sys;
import org.apache.jena.tdb2.DatabaseMgr;
import org.apache.jena.tdb2.store.DatasetGraphSwitchable;
import org.apache.jena.tdb2.store.DatasetGraphTDB;
import org.apache.jena.tdb2.sys.DatabaseOps;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static io.telicent.backup.utils.JsonFileUtils.OBJECT_MAPPER;
import static io.telicent.utils.ServletUtils.processResponse;

@SuppressWarnings("java:S3398")
public class CompactionService implements GraphLifecycle {

    // JSON response keys
    private static final String ERROR = "error";
    private static final String STATUS = "status";

    public static final Logger LOG = LoggerFactory.getLogger(CompactionService.class);
    private static final String ALL_DATASETS_SCOPE = "__ALL_DATASETS__";
    private final CompactionJobManager jobManager = new CompactionJobManager();
    final Set<String> datasets = new HashSet<>();
    static final boolean DELETE_OLD = true;
    public static final String DISABLE_INITIAL_COMPACTION = "DISABLE_INITIAL_COMPACTION";
    /**
     * Whether compactions requested via the compaction endpoints use RO Compaction (default {@code true}): Kafka ingest into
     * the dataset is paused, writes are rejected and reads are served while the copy is built. During switching,
     * new dataset requests are rejected until accepted requests drain and the switch finishes. When
     * {@code false} a requested compaction needs exclusive access to the dataset (no active transactions at all) and the
     * dataset is unavailable while it runs, which in practice means it only succeeds when the server is idle.
     */
    public static final String COMPACTION_RO = "COMPACTION_RO";
    /**
     * How long an RO Compaction waits for Kafka ingest to reach a safe pause point (ISO-8601 duration, default
     * {@code PT2M})
     */
    public static final String COMPACTION_INGEST_PAUSE_TIMEOUT = "COMPACTION_INGEST_PAUSE_TIMEOUT";
    /**
     * How long an RO Compaction waits for in-progress write transactions to finish once ingest is paused (ISO-8601
     * duration, default {@code PT1M})
     */
    public static final String COMPACTION_WRITER_DRAIN_TIMEOUT = "COMPACTION_WRITER_DRAIN_TIMEOUT";
    /**
     * How long an RO Compaction waits, once the compacted copy is ready, for in-flight queries to finish so it can
     * switch over to the copy (ISO-8601 duration, default {@code PT1M}). Accepted requests drain first; new dataset
     * requests receive HTTP 503 during this phase. If the time passes the copy is discarded and the database left unchanged.
     */
    public static final String COMPACTION_SWITCH_TIMEOUT = "COMPACTION_SWITCH_TIMEOUT";
    /**
     * How often a running compaction logs its progress (ISO-8601 duration, default {@code PT1M})
     */
    public static final String COMPACTION_PROGRESS_LOG_INTERVAL = "COMPACTION_PROGRESS_LOG_INTERVAL";
    /**
     * How long the second startup compaction waits for Kafka ingest to catch up (ISO-8601 duration, default
     * {@code PT2H}). If ingest has not caught up by then the second compaction is skipped; {@code /$/compactall} can
     * still be requested.
     */
    public static final String COMPACTION_CATCHUP_TIMEOUT = "COMPACTION_CATCHUP_TIMEOUT";
    /** How often the second startup compaction checks whether Kafka ingest has caught up. */
    static Duration catchUpCheckInterval = Duration.ofSeconds(10);
    // Where ingest progress is read from; replaceable in tests
    static java.util.function.Supplier<Long> ingestRemaining = KafkaRuntime::remaining;
    static java.util.function.IntSupplier ingestLaunched = KafkaRuntime::launched;
    /** Startup compaction passes run (each covers every dataset), for tests. */
    final java.util.concurrent.atomic.AtomicInteger startupPasses = new java.util.concurrent.atomic.AtomicInteger();
    /** Longest a shutdown waits for a running compaction before leaving the datasets unclosed. */
    static final Duration SHUTDOWN_LIMIT = Duration.ofSeconds(20);
    /** Counted down when the first startup compaction finishes; a shutdown waits on it like a running job. */
    private volatile java.util.concurrent.CountDownLatch startupCompaction = new java.util.concurrent.CountDownLatch(0);
    private final java.util.concurrent.atomic.AtomicReference<java.util.concurrent.ScheduledFuture<?>> catchUpWatch =
            new java.util.concurrent.atomic.AtomicReference<>();
    /**
     * Whether to check for enough free disk space before compacting (default {@code true})
     */
    public static final String COMPACTION_DISK_SPACE_CHECK = "COMPACTION_DISK_SPACE_CHECK";
    /**
     * TDB2's node data file, which is append-only so grows with the live data rather than with copy-on-write garbage
     */
    static final String NODE_DATA_FILE = "nodes-data.obj";
    /**
     * Least node data a compacted store must have had for its size to be scaled up when estimating the next compacted
     * size; below this the fixed size of an empty TDB2 store (about 200 MB) makes the ratio meaningless
     */
    static final long MIN_NODE_DATA_FOR_ESTIMATE = 64L * 1024 * 1024;
    /**
     * When there's no usable previous compaction to scale from, the compacted size is estimated as the size of an empty
     * TDB2 store plus this many bytes per byte of node data ({@value #NODE_DATA_FILE}), default 20. A compacted store of
     * default graph data is around 10 times its node data; quads in named graphs use more index space per tuple, so the
     * default allows twice that.
     */
    public static final String COMPACTION_NODE_DATA_RATIO = "COMPACTION_NODE_DATA_RATIO";
    static final double DEFAULT_NODE_DATA_RATIO = 20;
    /**
     * Size on disk of an empty TDB2 store, which is mostly pre-allocated index files
     */
    static final long EMPTY_TDB2_SIZE = 200L * 1024 * 1024;

    /**
     * Used to pause Kafka ingest for RO Compactions, replaceable for testing
     */
    static DatasetIngestPause ingestPause = new DatasetIngestPause();
    /**
     * Usable space on the file system holding a database directory, replaceable for testing
     */
    static java.util.function.ToLongFunction<File> usableSpace = File::getUsableSpace;
    private static final java.util.concurrent.ScheduledExecutorService PROGRESS_LOGGER =
            Executors.newSingleThreadScheduledExecutor(r -> {
                final Thread thread = new Thread(r, "scg-compaction-progress");
                thread.setDaemon(true);
                return thread;
            });
    private static final String VERSION = Version.versionForClass(CompactionService.class).orElse("<development>");
    /**
     * Intentionally shared between instances of this module so that they can determine whether a compaction is actually
     * needed or not
     */
    static final Map<String, Long> SIZES = new ConcurrentHashMap<>();
    static final Map<DatasetGraphSwitchable, CompactionIndicator> CURRENT_COMPACTIONS = new ConcurrentHashMap<>();

    enum CompactionStatus {
        COMPACTED,
        SKIPPED_ALREADY_COMPACTED,
        SKIPPED_PREVIOUSLY_COMPACTED,
        SKIPPED_LOCK_CONTENTION,
        SKIPPED_MAINTENANCE_IN_PROGRESS,
        SKIPPED_INSUFFICIENT_DISK_SPACE,
        SKIPPED_NOT_TDB2
    }

    enum CompactionIndicatorState {
        IN_PROGRESS,
        SUCCEEDED,
        FAILED
    }

   record CompactionIndicator(CompactionIndicatorState state, String datasetName, String startedAt,
                                      String updatedAt, long sizeBefore, long sizeAfter, String error) {
    }

    record CompactionOperationResponse(int statusCode, ObjectNode body) {
    }

    private static final class CompactionJobManager {

        private static final String STATUS_PENDING = "PENDING";
        private static final String STATUS_RUNNING = "RUNNING";
        private static final String STATUS_SUCCEEDED = "SUCCEEDED";
        private static final String STATUS_FAILED = "FAILED";

        private final Map<String, CompactionJob> jobs = new ConcurrentHashMap<>();
        /** Set once a shutdown starts, after which queued jobs are cancelled rather than started. */
        private final java.util.concurrent.atomic.AtomicBoolean closing =
                new java.util.concurrent.atomic.AtomicBoolean();
        private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
            final Thread thread = new Thread(r, "scg-compaction-jobs");
            thread.setDaemon(true);
            return thread;
        });

        ObjectNode submit(final String scope,
                          final String operation,
                          final String statusPathPrefix,
                          final Callable<CompactionOperationResponse> task) {
            final CompactionJob job = new CompactionJob(scope, UUID.randomUUID().toString(), operation, statusPathPrefix);
            this.jobs.put(job.jobId, job);
            LOG.info("[Compaction] Queued async job {} ({})", job.jobId, operation);
            this.executor.submit(() -> {
                if (this.closing.get()) {
                    // A compaction cut off by the shutdown would leave its Data-NNNN-tmp directory behind
                    LOG.warn("[Compaction] Async job {} ({}) cancelled before it started: the server is shutting down",
                             job.jobId, operation);
                    job.markFailed(compactionFailureResponse("Cancelled before it started: the server is shutting down"));
                    return;
                }
                try {
                    job.markRunning();
                    LOG.info("[Compaction] >>>> Async job {} ({}) started", job.jobId, operation);
                    final CompactionOperationResponse response = task.call();
                    if (response.statusCode() >= 200 && response.statusCode() < 300) {
                        job.markSucceeded(response);
                        LOG.info("[Compaction] <<<< Async job {} ({}) completed successfully (status={})",
                                 job.jobId, operation, response.statusCode());
                    } else {
                        job.markFailed(response);
                        LOG.error("[Compaction] <<<< Async job {} ({}) FAILED (status={}): {}",
                                  job.jobId, operation, response.statusCode(), job.message);
                    }
                } catch (Exception e) {
                    LOG.error("[Compaction] <<<< Async job {} ({}) FAILED with an unhandled error", job.jobId, operation, e);
                    job.markFailed(compactionFailureResponse(e.getMessage() != null ? e.getMessage() : e.getClass().getName()));
                }
            });
            return job.submission();
        }

        ArrayNode listJobs(final String scope) {
            final ArrayNode jobsArray = OBJECT_MAPPER.createArrayNode();
            this.jobs.values()
                     .stream()
                     .filter(job -> job.scope.equals(scope))
                     .sorted(Comparator.comparing((CompactionJob job) -> job.submittedAt).reversed())
                     .map(CompactionJob::status)
                     .forEach(jobsArray::add);
            return jobsArray;
        }

        Optional<ObjectNode> getJob(final String scope, final String jobId) {
            return Optional.ofNullable(this.jobs.get(jobId))
                           .filter(job -> job.scope.equals(scope))
                           .map(CompactionJob::status);
        }

        private static final class CompactionJob {
            private final String scope;
            private final String jobId;
            private final String operation;
            private final String statusPath;
            private final Instant submittedAt = Instant.now();
            private volatile String status = STATUS_PENDING;
            private volatile String message = "Waiting to run.";
            private volatile Instant startedAt;
            private volatile Instant completedAt;
            private volatile Integer httpStatus;
            // S3077: Store a fresh deepCopy and return a deepCopy to readers; never mutate the published result.
            @SuppressWarnings("java:S3077")
            private volatile ObjectNode result;

            private CompactionJob(final String scope,
                                  final String jobId,
                                  final String operation,
                                  final String statusPathPrefix) {
                this.scope = scope;
                this.jobId = jobId;
                this.operation = operation;
                this.statusPath = statusPathPrefix + jobId;
            }

            private void markRunning() {
                this.status = STATUS_RUNNING;
                this.message = "Job is running.";
                this.startedAt = Instant.now();
            }

            private void markSucceeded(final CompactionOperationResponse response) {
                this.status = STATUS_SUCCEEDED;
                this.completedAt = Instant.now();
                this.httpStatus = response.statusCode();
                this.result = response.body().deepCopy();
                this.message = "Job completed successfully.";
            }

            private void markFailed(final CompactionOperationResponse response) {
                this.status = STATUS_FAILED;
                this.completedAt = Instant.now();
                this.httpStatus = response.statusCode();
                this.result = response.body().deepCopy();
                this.message = response.body().has(ERROR) ? response.body().get(ERROR).asText() : "Job failed.";
            }

            private ObjectNode submission() {
                final ObjectNode node = OBJECT_MAPPER.createObjectNode();
                node.put("job-id", this.jobId);
                node.put("operation", this.operation);
                node.put(STATUS, this.status);
                node.put("status-path", this.statusPath);
                node.put("message", "Job accepted for asynchronous execution.");
                return node;
            }

            private ObjectNode status() {
                final ObjectNode node = OBJECT_MAPPER.createObjectNode();
                node.put("job-id", this.jobId);
                node.put("operation", this.operation);
                node.put(STATUS, this.status);
                node.put("status-path", this.statusPath);
                node.put("message", this.message);
                node.put("submitted-at", this.submittedAt.toString());
                if (this.startedAt != null) {
                    node.put("started-at", this.startedAt.toString());
                }
                if (this.completedAt != null) {
                    node.put("completed-at", this.completedAt.toString());
                }
                if (this.httpStatus != null) {
                    node.put("http-status", this.httpStatus);
                }
                if (this.result != null) {
                    node.set("result", this.result.deepCopy());
                }
                return node;
            }
        }
    }

    @Override
    public String name() {
        return "Initial Compaction";
    }

    @Override
    public void prepare(GraphServer.Builder builder, Set<String> names, Model configModel) {
        FmtLog.info(GraphLog.configLog, "%s SC Graph Module (%s)", name(), VERSION);
        this.datasets.addAll(names);
    }

    @Override
    public void configured(GraphServer.Builder serverBuilder, GraphDatasetRegistry dapRegistry, Model configModel) {
        // Create a new dataset endpoint for compacting all datasets
        serverBuilder.addServlet("/$/compactall", new CompactAllServlet(dapRegistry, this.jobManager));
        serverBuilder.addServlet("/$/compaction/jobs/all/*", new CompactionJobsServlet(this.jobManager, ALL_DATASETS_SCOPE));

        if (dapRegistry != null) {
            // Create a new endpoint for compacting a single dataset
            for (GraphDatasetHandle dataAccessPoint : dapRegistry.accessPoints()) {
                GraphService dataService = dataAccessPoint.getDataService();

                serverBuilder.addServlet("/$/compact" + dataAccessPoint.getName(),
                                         new CompactOneServlet(dataService.getDataset(), dataAccessPoint.getName(), this.jobManager));
                serverBuilder.addServlet("/$/compaction/jobs" + dataAccessPoint.getName() + "/*",
                                         new CompactionJobsServlet(this.jobManager, dataAccessPoint.getName()));
            }
        }
    }

    /*
     * Startup compaction runs twice, as on Fuseki-based Graph:
     *   1. before Kafka ingest starts - beforeIngest(), which SmartCacheGraph.modules() registers ahead of
     *      GraphIngestionService - to clear bloat left by the previous run while nothing else is writing;
     *   2. once ingest has caught up with Kafka - serverAfterStarting() below - to clear bloat from the catch-up.
     *      Compacting during the catch-up would either be skipped (the projector holds the write lock) or pause the
     *      projector for minutes, risking a consumer group rebalance.  The second pass only compacts a dataset whose
     *      size changed since the first.
     * The first runs on the starting thread, the second on the compaction job executor; a shutdown waits for either,
     * within its budget, like any other compaction job.
     */
    private static boolean startupCompactionDisabled() {
        return Configurator.get(DISABLE_INITIAL_COMPACTION, Boolean::parseBoolean, false);
    }

    /**
     * The first startup compaction, before Kafka ingest starts. Register it before the ingestion service.
     *
     * @return Service that compacts the datasets this service manages once HTTP is up
     */
    public GraphLifecycle beforeIngest() {
        return new GraphLifecycle() {
            @Override
            public String name() {
                return "Startup compaction before Kafka ingest";
            }

            @Override
            public void serverAfterStarting(GraphServer server) {
                if (!startupCompactionDisabled()) runStartupCompaction(server);
            }
        };
    }

    /** Runs the first startup compaction on the starting thread, so that a shutdown knows to wait for it. */
    private void runStartupCompaction(GraphServer server) {
        if (server.isStopping()) return;
        final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        this.startupCompaction = done;
        try {
            compactDatabases(server);
        } finally {
            done.countDown();
        }
    }

    @Override
    public void serverAfterStarting(GraphServer server) {
        if (startupCompactionDisabled() || ingestLaunched.getAsInt() == 0) {
            // Without Kafka ingest nothing has changed since the first startup compaction
            return;
        }
        final Duration timeout = configuredDuration(COMPACTION_CATCHUP_TIMEOUT, Duration.ofHours(2));
        final long deadline = System.nanoTime() + timeout.toNanos();
        final int[] caughtUpChecks = { 0 };
        LOG.info("[Compaction] Second startup compaction will run once Kafka ingest has caught up (waiting up to {})",
                 timeout);
        this.catchUpWatch.set(PROGRESS_LOGGER.scheduleWithFixedDelay(() -> {
            if (server.isStopping()) {
                cancelCatchUpWatch();
                return;
            }
            final Long remaining = ingestRemaining.get();
            // Two checks in a row, so a momentary zero between polls isn't taken as caught up
            caughtUpChecks[0] = remaining != null && remaining == 0 ? caughtUpChecks[0] + 1 : 0;
            if (caughtUpChecks[0] >= 2) {
                cancelCatchUpWatch();
                LOG.info("[Compaction] Kafka ingest has caught up, running the second startup compaction");
                try {
                    this.jobManager.executor.submit(() -> compactDatabases(server));
                } catch (java.util.concurrent.RejectedExecutionException e) {
                    LOG.debug("[Compaction] Not running the second startup compaction, shutting down");
                }
            } else if (System.nanoTime() >= deadline) {
                cancelCatchUpWatch();
                LOG.warn("[Compaction] Kafka ingest had not caught up after {} ({} events remaining), skipping the "
                         + "second startup compaction; request /$/compactall once ingest is quiet", timeout,
                         remaining != null ? remaining : "unknown");
            }
        }, catchUpCheckInterval.toMillis(), catchUpCheckInterval.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS));
    }

    /** The executor compaction jobs run on, for tests. */
    ExecutorService jobExecutor() {
        return this.jobManager.executor;
    }

    private void cancelCatchUpWatch() {
        final java.util.concurrent.ScheduledFuture<?> watch = this.catchUpWatch.getAndSet(null);
        if (watch != null) watch.cancel(false);
    }

    @Override
    public void serverStopped(GraphServer server) {
        cancelCatchUpWatch();
        // Do not close an owned dataset underneath a compaction, but don't hold the shutdown past its budget either:
        // a compaction can't be interrupted, so if one is still running the datasets are left unclosed. Queued jobs
        // are cancelled rather than started.
        this.jobManager.closing.set(true);
        this.jobManager.executor.shutdown();
        final Duration wait = server.shutdownTimeLeft(SHUTDOWN_LIMIT);
        final long deadline = System.nanoTime() + wait.toNanos();
        boolean finished = false;
        try {
            finished = this.startupCompaction.await(wait.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS)
                       && this.jobManager.executor.awaitTermination(Math.max(0, deadline - System.nanoTime()),
                                                                    java.util.concurrent.TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (!finished) {
            server.leaveAllDatasetsOpen("a compaction was still running " + wait.toMillis() + " ms into shutdown");
        }
    }

    /**
     * Compacts the database
     *
     * @param server Server
     */
    // S1181: Last-resort isolation records failure and completes cleanup at this background or lifecycle
    // boundary.
    @SuppressWarnings("java:S1181")
    private void compactDatabases(GraphServer server) {
        startupPasses.incrementAndGet();
        for (String name : datasets) {
            if (server.isStopping() || this.jobManager.closing.get()) {
                LOG.info("[Compaction] Shutting down, not starting the startup compaction of {}", name);
                return;
            }
            Optional<DatasetGraph> optionalDatasetGraph = KafkaRuntime.findDataset(server, name);
            if (optionalDatasetGraph.isPresent()) {
                try {
                    compactDatasetGraphDatabase(optionalDatasetGraph.get(), name, true);
                } catch (Throwable t) {
                    // Compaction is a best-effort maintenance task and must not take the server down.
                    LOG.error("[Compaction] Startup compaction failed for {}. Leaving dataset available without compaction.",
                              name, t);
                }
            } else {
                LOG.debug("Compaction not required for {} as no graph", name);
            }
        }
    }

    /**
     * Compacts the database, provided its size has changed since it was last compacted
     *
     * @param datasetGraph Dataset Graph
     * @param name         Name of dataset
     * @param preferRO     Whether to use RO Compaction (unless {@value #COMPACTION_RO} is {@code false}). Both startup
     *                     passes and requested compactions do: the server is Ready, and accepting requests, before
     *                     the first pass, and the second runs alongside Kafka ingest, so an exclusive compaction would
     *                     reject reads (503) for its whole duration.
     */
    private static CompactionStatus compactDatasetGraphDatabase(DatasetGraph datasetGraph, String name,
                                                                boolean preferRO) {
        DatasetGraphSwitchable dsg = getTDB2(datasetGraph);
        if (dsg == null) {
            LOG.debug("Compaction not required for {} as not TDB2", name);
            return CompactionStatus.SKIPPED_NOT_TDB2;
        }
        // Check this before anything touches the database directory: while a compaction is running, the
        // directory holds an in-progress Data-NNNN-tmp directory, which the size calculation can't parse.
        Optional<DatasetMaintenanceRegistry.MaintenanceIndicator> current =
                DatasetMaintenanceRegistry.findCurrentMaintenance(dsg);
        if (current.isPresent()) {
            LOG.info("[Compaction] Ignoring for {} as a {} is already in progress (started {})", name,
                     current.get().operation().displayName(), current.get().startedAt());
            return CompactionStatus.SKIPPED_MAINTENANCE_IN_PROGRESS;
        }
        logPreviousCompactionIndicator(dsg, name);
        // A compacted copy left by a compaction that never finished (e.g. the pod was killed) would otherwise stop
        // this and every later compaction: nothing else is compacting this dataset, so it's safe to remove
        ROCompaction.discardLeftoverCopies(dsg, () -> DatasetMaintenanceRegistry.findCurrentMaintenance(dsg).isEmpty());

        // See how big the database is, and whether it's size has changed
        // NB - Due to how the module is registered twice (see SmartCacheGraph) we'll get called twice, once
        //      before Kafka connectors are started, and again after they are started, this gives us two
        //      opportunities to compact stuff
        long sizeBefore = findDatabaseSize(dsg);
        Long previousSize = SIZES.get(name);
        if (previousSize != null && sizeBefore <= previousSize) {
            LOG.info("[Compaction] Additional compaction not required for {} as it is already maximally compacted at {} ({})",
                     name, humanReadableSize(sizeBefore), sizeBefore);
            return CompactionStatus.SKIPPED_ALREADY_COMPACTED;
        }

        // To avoid redundant work when we complete a compaction we record the compacted size in a file on the
        // filesystem, that way we can check whether the currently observed size is different from the previously
        // completed compaction size and if not skip compaction
        // If the size is different then we know the database has new data written to it and can potentially benefit
        // from further compaction
        long previousCompactionSize = findPreviousCompactionSize(dsg);
        if (previousCompactionSize == sizeBefore) {
            LOG.info("[Compaction] Additional compaction not required for {} as it was already maximally compacted by a prior compaction at {} ({})",
                     name, humanReadableSize(sizeBefore), sizeBefore);
            return CompactionStatus.SKIPPED_PREVIOUSLY_COMPACTED;
        }

        if (!hasEnoughDiskSpace(dsg, name, sizeBefore, previousCompactionSize,
                                findPreviousCompactionNodeDataSize(dsg), findNodeDataSize(dsg))) {
            return CompactionStatus.SKIPPED_INSUFFICIENT_DISK_SPACE;
        }

        if (preferRO && isROCompactionEnabled()) {
            return compactRO(datasetGraph, dsg, name, sizeBefore);
        }
        return compactExclusive(datasetGraph, dsg, name, sizeBefore);
    }

    /**
     * Compacts while serving reads during copying and rejecting dataset requests during switching.
     * <p>
     * Before compacting this registers the maintenance operation (from which point the availability filter rejects
     * writes but lets reads through), pauses Kafka ingest into the dataset (which commits any batch in progress), and
     * waits a bounded time for any other in-progress write transactions to finish. If ingest can't be paused or writers
     * don't drain in time the compaction is skipped, never forced.
     * </p>
     * <p>
     * The compaction itself is {@link ROCompaction}, not Jena's {@code DatabaseMgr.compact}: Jena's switches to the
     * compacted copy while queries are running, and a query that spans the switch leaves it waiting forever
     * (apache/jena#3488). {@link ROCompaction} rejects new dataset requests while it drains accepted requests and
     * switches, and abandons the compaction (leaving the database unchanged) if in-flight transactions don't finish within
     * {@value #COMPACTION_SWITCH_TIMEOUT}.
     * </p>
     */
    private static CompactionStatus compactRO(DatasetGraph datasetGraph, DatasetGraphSwitchable dsg, String name,
                                                  long sizeBefore) {
        Optional<DatasetMaintenanceRegistry.MaintenanceHandle> maintenance =
                DatasetMaintenanceRegistry.begin(datasetGraph, name,
                                                 DatasetMaintenanceRegistry.MaintenanceOperation.RO_COMPACTION);
        if (maintenance.isEmpty()) {
            LOG.info("[Compaction] Ignoring for {} due to another maintenance operation already being in progress", name);
            return CompactionStatus.SKIPPED_MAINTENANCE_IN_PROGRESS;
        }
        try (DatasetIngestPause.Handle ingest = ingestPause.pause(name, configuredDuration(
                COMPACTION_INGEST_PAUSE_TIMEOUT, Duration.ofMinutes(2)))) {
            if (!ingest.isIngestStopped()) {
                LOG.warn("[Compaction] Ignoring for {} as Kafka ingest could not be paused", name);
                return CompactionStatus.SKIPPED_LOCK_CONTENTION;
            }
            Duration drainTimeout = configuredDuration(COMPACTION_WRITER_DRAIN_TIMEOUT, Duration.ofMinutes(1));
            if (!waitForNoActiveWriters(dsg, drainTimeout)) {
                LOG.warn("[Compaction] Ignoring for {} as write transactions were still active after {}", name,
                         drainTimeout);
                return CompactionStatus.SKIPPED_LOCK_CONTENTION;
            }
            LOG.info("[Compaction] >>>> Start RO Compaction {}, current size is {} ({}); reads continue during copying, writes are rejected",
                     name, humanReadableSize(sizeBefore), sizeBefore);
            Duration switchTimeout = configuredDuration(COMPACTION_SWITCH_TIMEOUT, Duration.ofMinutes(1));
            return runCompaction(datasetGraph, dsg, name, sizeBefore,
                                 () -> ROCompaction.compact(dsg, DELETE_OLD, switchTimeout));
        } catch (ROCompaction.SwitchAbandonedException e) {
            LOG.warn("[Compaction] Abandoned RO Compaction of {}: {}", name, e.getMessage());
            return CompactionStatus.SKIPPED_LOCK_CONTENTION;
        } finally {
            DatasetMaintenanceRegistry.end(maintenance.get());
        }
    }

    /**
     * Compacts with exclusive access to the dataset; used at startup and when {@value #COMPACTION_RO} is
     * {@code false}
     */
    private static CompactionStatus compactExclusive(DatasetGraph datasetGraph, DatasetGraphSwitchable dsg, String name,
                                                     long sizeBefore) {
        // Due to known issue - obtain a write lock prior to compaction.
        // If it fails, stop processing to avoid deadlock.
        if (!dsg.tryExclusiveMode(false)) {
            LOG.info("[Compaction] Ignoring for {} due to potential deadlock operation", name);
            return CompactionStatus.SKIPPED_LOCK_CONTENTION;
        }
        Optional<DatasetMaintenanceRegistry.MaintenanceHandle> maintenance =
                DatasetMaintenanceRegistry.begin(datasetGraph, name,
                                                 DatasetMaintenanceRegistry.MaintenanceOperation.COMPACTION);
        if (maintenance.isEmpty()) {
            dsg.finishExclusiveMode();
            LOG.info("[Compaction] Ignoring for {} due to another maintenance operation already being in progress", name);
            return CompactionStatus.SKIPPED_MAINTENANCE_IN_PROGRESS;
        }
        try {
            LOG.info("[Compaction] >>>> Start compact {}, current size is {} ({})", name,
                     humanReadableSize(sizeBefore), sizeBefore);
            return runCompaction(datasetGraph, dsg, name, sizeBefore, () -> DatabaseMgr.compact(dsg, DELETE_OLD));
        } finally {
            dsg.finishExclusiveMode();
            DatasetMaintenanceRegistry.end(maintenance.get());
        }
    }

    /**
     * Runs the compaction itself, recording its progress and outcome
     */
    // S1181: Last-resort isolation records failure and completes cleanup at this background or lifecycle
    // boundary.
    @SuppressWarnings("java:S1181")
    private static CompactionStatus runCompaction(DatasetGraph datasetGraph, DatasetGraphSwitchable dsg, String name,
                                                  long sizeBefore, Runnable compactor) {
        Instant startedAt = Instant.now();
        updateCompactionIndicator(dsg, new CompactionIndicator(CompactionIndicatorState.IN_PROGRESS, name,
                                                               startedAt.toString(), startedAt.toString(),
                                                               sizeBefore, -1, null));
        Timer timer = new Timer();
        timer.startTimer();
        CompactionIndicator successIndicator = null;
        java.util.concurrent.ScheduledFuture<?> progress = startProgressLogging(dsg, name, startedAt);
        try {
            compactor.run();
            long sizeAfter = findDatabaseSize(dsg);
            LOG.info("[Compaction] <<<< Finish compact {}. Took {} seconds.  Compacted size is {} ({})",
                     name, Timer.timeStr(timer.endTimer()), humanReadableSize(sizeAfter), sizeAfter);
            SIZES.put(name, sizeAfter);
            updateCompactionResultsFile(dsg, sizeAfter);
            try {
                compactLabels(datasetGraph);
            } catch (DataSecurityException e) {
                LOG.warn("[Compaction] Label compaction failed for {} — data compaction still succeeded", name, e);
            }
            successIndicator = new CompactionIndicator(CompactionIndicatorState.SUCCEEDED, name,
                                                       startedAt.toString(), Instant.now().toString(),
                                                       sizeBefore, sizeAfter, null);
            return CompactionStatus.COMPACTED;
        } catch (Throwable t) {
            updateCompactionIndicator(dsg,
                                      new CompactionIndicator(CompactionIndicatorState.FAILED, name,
                                                              startedAt.toString(), Instant.now().toString(),
                                                              sizeBefore, -1, summarizeThrowable(t)));
            throw t;
        } finally {
            progress.cancel(false);
            if (successIndicator != null) {
                updateCompactionIndicator(dsg, successIndicator);
            }
        }
    }

    static boolean isROCompactionEnabled() {
        // The RO Compaction moves the compacted copy into place while the old database is open, which MS Windows
        // doesn't support
        return !Sys.isWindows && Configurator.get(COMPACTION_RO, Boolean::parseBoolean, true);
    }

    private static Duration configuredDuration(String key, Duration defaultValue) {
        return Configurator.get(key, Duration::parse, defaultValue);
    }

    /**
     * Waits for any in-progress write transactions on the dataset to finish
     *
     * @return {@code true} if there are no active writers, {@code false} if some were still active at the timeout
     */
    static boolean waitForNoActiveWriters(DatasetGraphSwitchable dsg, Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (activeWriters(dsg) > 0) {
            if (System.nanoTime() >= deadline) {
                return false;
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return true;
    }

    private static TransactionCoordinator transactionCoordinator(DatasetGraphSwitchable dsg) {
        return dsg.get() instanceof DatasetGraphTDB tdb ? tdb.getTxnSystem().getTxnMgr() : null;
    }

    static long activeWriters(DatasetGraphSwitchable dsg) {
        TransactionCoordinator coordinator = transactionCoordinator(dsg);
        return coordinator != null ? coordinator.countActiveWriter() : 0;
    }

    /**
     * Checks there is likely enough free space for the compacted copy, which is written alongside the current one.
     * <p>
     * The compacted size isn't known in advance, see {@link #estimateCompactedSize(long, long, long, long)}. 10% is
     * added to the estimate for ingest that continues during the compaction.
     * </p>
     *
     * @param sizeBefore             Current size of the database
     * @param previousCompactionSize Size after the last compaction, or {@code -1} if not known
     * @param previousNodeDataSize   Node data size after the last compaction, or {@code -1} if not known
     * @param nodeDataSize           Current node data size, or {@code -1} if not known
     */
    static boolean hasEnoughDiskSpace(DatasetGraphSwitchable dsg, String name, long sizeBefore,
                                      long previousCompactionSize, long previousNodeDataSize, long nodeDataSize) {
        if (sizeBefore <= 0 || !Boolean.TRUE.equals(Configurator.get(COMPACTION_DISK_SPACE_CHECK, Boolean::parseBoolean, true))) {
            return true;
        }
        CompactedSizeEstimate estimate =
                estimate(sizeBefore, previousCompactionSize, previousNodeDataSize, nodeDataSize);
        long required = estimate.bytes() + estimate.bytes() / 10;
        long usable = usableSpace.applyAsLong(dsg.getContainerPath().toFile());
        if (usable >= required) {
            LOG.info("[Compaction] Free space check for {}: needs about {} for the compacted copy (estimated from {}), {} available",
                     name, humanReadableSize(required), estimate.basis(), humanReadableSize(usable));
            return true;
        }
        LOG.warn("[Compaction] Ignoring for {} as it needs about {} free for the compacted copy (estimated from {}) but only {} is available",
                 name, humanReadableSize(required), estimate.basis(), humanReadableSize(usable));
        return false;
    }

    /**
     * An estimate of a compacted store's size, and what it was based on (for logging)
     */
    record CompactedSizeEstimate(long bytes, String basis) {
    }

    /**
     * Estimates the size of the compacted copy, never more than the current size.
     * <p>
     * Most of a bloated TDB2 store is old copies of index blocks, but the node data file ({@value #NODE_DATA_FILE}) is
     * append-only, so it grows with the live data and not with the garbage. So, in order of preference:
     * </p>
     * <ol>
     *     <li>The last compacted size, scaled by how much the node data has grown since. This needs a last compaction
     *     of a store with enough data for the ratio to mean something (at least {@value #MIN_NODE_DATA_FOR_ESTIMATE}
     *     bytes of node data): the last compaction is often the one at startup, of a store that was empty at the time.
     *     </li>
     *     <li>Otherwise, the size of an empty store plus {@value #COMPACTION_NODE_DATA_RATIO} (default 20) bytes per byte
     *     of node data.</li>
     *     <li>If the node data size isn't known, the current size, which is the most the copy can need.</li>
     * </ol>
     */
    static CompactedSizeEstimate estimate(long sizeBefore, long previousCompactionSize, long previousNodeDataSize,
                                          long nodeDataSize) {
        if (nodeDataSize <= 0) {
            return new CompactedSizeEstimate(sizeBefore, "the current size, as the node data size is unknown");
        }
        if (previousCompactionSize > 0 && previousNodeDataSize >= MIN_NODE_DATA_FOR_ESTIMATE) {
            double scaled = Math.ceil((double) previousCompactionSize * nodeDataSize / previousNodeDataSize);
            return capped(sizeBefore, scaled, "the last compaction scaled by node data growth");
        }
        double ratio = nodeDataRatio();
        double fromNodeData = Math.ceil(EMPTY_TDB2_SIZE + ratio * nodeDataSize);
        return capped(sizeBefore, fromNodeData, String.format("%s of node data at %s bytes per byte",
                                                               humanReadableSize(nodeDataSize), ratio));
    }

    private static CompactedSizeEstimate capped(long sizeBefore, double estimate, String basis) {
        return estimate >= sizeBefore ? new CompactedSizeEstimate(sizeBefore, "the current size")
                                      : new CompactedSizeEstimate((long) estimate, basis);
    }

    /**
     * @return Estimated compacted size, see {@link #estimate(long, long, long, long)}
     */
    static long estimateCompactedSize(long sizeBefore, long previousCompactionSize, long previousNodeDataSize,
                                      long nodeDataSize) {
        return estimate(sizeBefore, previousCompactionSize, previousNodeDataSize, nodeDataSize).bytes();
    }

    private static double nodeDataRatio() {
        double ratio = Configurator.get(COMPACTION_NODE_DATA_RATIO, Double::parseDouble, DEFAULT_NODE_DATA_RATIO);
        return ratio > 0 ? ratio : DEFAULT_NODE_DATA_RATIO;
    }

    /**
     * @return Size of the current database's node data file, or {@code -1} if it can't be found
     */
    static long findNodeDataSize(DatasetGraphSwitchable dsg) {
        try {
            Path current = DatabaseOps.findStorageLocation(dsg.getContainerPath());
            if (current == null) {
                return -1;
            }
            File nodeData = current.resolve(NODE_DATA_FILE).toFile();
            return nodeData.isFile() ? nodeData.length() : -1;
        } catch (RuntimeException e) {
            return -1;
        }
    }

    /**
     * @return Node data size recorded after the last compaction, or {@code -1} if not known
     */
    static long findPreviousCompactionNodeDataSize(DatasetGraphSwitchable dsg) {
        File file = getPreviousCompactionNodeDataFile(dsg);
        if (!file.isFile()) {
            return -1;
        }
        try (InputStream input = new FileInputStream(file)) {
            return Long.parseLong(IO.readWholeFileAsUTF8(input).strip());
        } catch (IOException | NumberFormatException e) {
            return -1;
        }
    }

    static File getPreviousCompactionNodeDataFile(DatasetGraphSwitchable switchable) {
        return new File(switchable.getContainerPath().toFile(), ".last-compaction-nodes");
    }

    /**
     * Periodically logs a running compaction's progress so a stalled one is visible: INFO while the new copy is
     * growing, WARN if it has not grown since the last check
     */
    // java:S1452 - the wildcard comes from ScheduledExecutorService.scheduleAtFixedRate(), the caller only cancels it
    @SuppressWarnings("java:S1452")
    static java.util.concurrent.ScheduledFuture<?> startProgressLogging(DatasetGraphSwitchable dsg, String name,
                                                                               Instant startedAt) {
        Duration interval = configuredDuration(COMPACTION_PROGRESS_LOG_INTERVAL, Duration.ofMinutes(1));
        long[] lastCopySize = { -1 };
        Runnable report = () -> {
            long copySize = compactionCopySize(dsg);
            TransactionCoordinator coordinator = transactionCoordinator(dsg);
            String activity = coordinator == null ? "" :
                              String.format(", active readers %d, active writers %d", coordinator.countActiveReaders(),
                                            coordinator.countActiveWriter());
            Duration elapsed = Duration.between(startedAt, Instant.now()).withNanos(0);
            if (copySize >= 0 && copySize == lastCopySize[0]) {
                LOG.warn("[Compaction] Still compacting {} after {}; the new copy has not grown since the last check ({}){}",
                         name, elapsed, humanReadableSize(copySize), activity);
            } else {
                LOG.info("[Compaction] Still compacting {} after {}; new copy is {}{}", name, elapsed,
                         humanReadableSize(copySize), activity);
            }
            lastCopySize[0] = copySize;
        };
        return PROGRESS_LOGGER.scheduleAtFixedRate(report, interval.toMillis(), interval.toMillis(),
                                                   java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    /**
     * @return Size of the in-progress compacted copy ({@code Data-NNNN-tmp}), or {@code -1} if there isn't one yet
     */
    private static long compactionCopySize(DatasetGraphSwitchable dsg) {
        File[] tmp = dsg.getContainerPath().toFile().listFiles(f -> f.isDirectory() && f.getName().endsWith("-tmp"));
        if (tmp == null || tmp.length == 0) {
            return -1;
        }
        long total = 0;
        for (File f : tmp) {
            total += FileUtils.sizeOfDirectory(f);
        }
        return total;
    }

    /**
     * Updates the compaction results file for the database (if supported)
     *
     * @param dsg  Dataset Graph
     * @param size Compacted size to record
     */
    private static void updateCompactionResultsFile(DatasetGraphSwitchable dsg, long size) {
        try (FileOutputStream output = new FileOutputStream(getPreviousCompactionResultFile(dsg))) {
            output.write(Long.toString(size).getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            LOG.warn("[Compaction] Unable to write compaction results file - unnecessary compactions may occur in a future as a result",
                     e);
        }
        // Kept separate from the results file, whose format older versions rely on
        try (FileOutputStream output = new FileOutputStream(getPreviousCompactionNodeDataFile(dsg))) {
            output.write(Long.toString(findNodeDataSize(dsg)).getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            LOG.warn("[Compaction] Unable to record the compacted node data size - the next free space check will be more conservative",
                     e);
        }
    }

    /**
     * Finds the database size on disk (assuming it's a TDB 2 on-disk database)
     *
     * @param dsg Graph
     * @return Current size on disk, or {@code -1} if does not exist or otherwise not calculable
     */
    public static long findDatabaseSize(DatasetGraph dsg) {
        if (dsg instanceof DatasetGraphSwitchable switchable) {
            // Find the current Data-NNNN directory as this represents the current database size
            Path currentDataDir;
            try {
                currentDataDir = DatabaseOps.findStorageLocation(switchable.getContainerPath());
            } catch (RuntimeException e) {
                // e.g. a Data-NNNN-tmp directory left by a compaction that is running or was interrupted
                LOG.warn("[Compaction] Unable to determine current storage location for {}: {}",
                         switchable.getContainerPath(), e.getMessage());
                return -1;
            }
            if (currentDataDir == null) {
                return -1;
            }
            if (currentDataDir.toFile().exists()) {
                return FileUtils.sizeOfDirectory(currentDataDir.toFile());
            }
        }
        return -1;
    }

    /**
     * Finds the previously recorded compacted database size (if any)
     *
     * @param dsg Dataset Graph
     * @return Previous compaction size, {@code -1} if unknown or not a database type that is supported
     */
    public static long findPreviousCompactionSize(DatasetGraph dsg) {
        if (dsg instanceof DatasetGraphSwitchable switchable) {
            File prevCompactionFile = getPreviousCompactionResultFile(switchable);
            if (prevCompactionFile.exists() && prevCompactionFile.isFile()) {
                try (InputStream input = new FileInputStream(prevCompactionFile)) {
                    return Long.parseLong(IO.readWholeFileAsUTF8(input).strip());
                } catch (IOException | NumberFormatException e) {
                    // Ignore and treat as if we don't know the previously compacted size
                    return -1;
                }
            }
        }
        return -1;
    }

    /**
     * Gets the compaction results file used to store previously compacted size
     *
     * @param switchable Dataset Graph
     * @return Results file, no guarantee that this file exists or is valid
     */
    public static File getPreviousCompactionResultFile(DatasetGraphSwitchable switchable) {
        return new File(switchable.getContainerPath().toFile(), ".last-compaction");
    }

    static Optional<CompactionIndicator> findPreviousCompactionIndicator(DatasetGraph dsg) {
        if (dsg instanceof DatasetGraphSwitchable switchable) {
            File indicatorFile = getCompactionIndicatorFile(switchable);
            if (indicatorFile.exists() && indicatorFile.isFile()) {
                Properties properties = new Properties();
                try (InputStream input = new FileInputStream(indicatorFile)) {
                    properties.load(input);
                    String state = properties.getProperty("state");
                    String datasetName = properties.getProperty("dataset");
                    if (state == null || datasetName == null) {
                        return Optional.empty();
                    }
                    return Optional.of(new CompactionIndicator(CompactionIndicatorState.valueOf(state), datasetName,
                                                               properties.getProperty("startedAt"),
                                                               properties.getProperty("updatedAt"),
                                                               parseLongProperty(properties.getProperty("sizeBefore")),
                                                               parseLongProperty(properties.getProperty("sizeAfter")),
                                                               properties.getProperty(ERROR)));
                } catch (IOException | IllegalArgumentException e) {
                    return Optional.empty();
                }
            }
        }
        return Optional.empty();
    }

    static Optional<CompactionIndicator> findCurrentCompactionIndicator(DatasetGraphSwitchable dsg) {
        return Optional.ofNullable(CURRENT_COMPACTIONS.get(dsg));
    }

    static File getCompactionIndicatorFile(DatasetGraphSwitchable switchable) {
        return new File(switchable.getContainerPath().toFile(), ".compaction-status");
    }

    /**
     * Formats a database size (if known) as a human-readable size
     *
     * @param size Size, may be less than zero if unknown
     * @return Human-readable size
     */
    public static String humanReadableSize(long size) {
        if (size < 0) {
            return "Unknown";
        } else {
            return FileUtils.byteCountToDisplaySize(size);
        }
    }

    /**
     * Check the given Graph and, if possible, return the underlying TDB2 instance
     *
     * @param dsg Graph
     * @return TDB2 compatible DSG or null
     */
    public static DatasetGraphSwitchable getTDB2(DatasetGraph dsg) {
        for (; ; ) {
            if (dsg instanceof DatasetGraphSwitchable datasetGraphSwitchable) {
                return datasetGraphSwitchable;
            }
            if (!(dsg instanceof DatasetGraphWrapper dsgw)) {
                return null;
            }
            dsg = dsgw.getWrapped();
        }
    }

    public static void compactLabels(DatasetGraph dsg) throws DataSecurityException {
        final DataSecurityPlugin plugin = DataSecurityPluginLoader.load();
        final Optional<CompactCapable> capability = LabelsMaintenance.compact(plugin, dsg);
        if (capability.isEmpty()) {
            return;
        }
        final Timer timer = new Timer();
        timer.startTimer();
        LOG.info("[Compaction] >>>> Start label store compaction.");
        try {
            capability.get().compact();
        } catch (Exception e) {
            throw new DataSecurityException(e.getMessage(), e);
        } finally {
            LOG.info("[Compaction] <<<< Finish label store compaction. Took {} seconds.",
                     Timer.timeStr(timer.endTimer()));
        }
    }

    private static void logPreviousCompactionIndicator(DatasetGraphSwitchable dsg, String datasetName) {
        findPreviousCompactionIndicator(dsg).ifPresent(indicator -> {
            if (indicator.state() == CompactionIndicatorState.IN_PROGRESS) {
                LOG.warn("[Compaction] Previous compaction for {} appears to have been interrupted. Last recorded start={}, size before={} ({})",
                         datasetName, indicator.startedAt(), humanReadableSize(indicator.sizeBefore()),
                         indicator.sizeBefore());
            } else if (indicator.state() == CompactionIndicatorState.FAILED) {
                LOG.warn("[Compaction] Previous compaction for {} failed. Last recorded update={}, error={}",
                         datasetName, indicator.updatedAt(), indicator.error());
            }
        });
    }

    private static void updateCompactionIndicator(DatasetGraphSwitchable dsg, CompactionIndicator indicator) {
        CURRENT_COMPACTIONS.put(dsg, indicator);

        Properties properties = new Properties();
        properties.setProperty("state", indicator.state().name());
        properties.setProperty("dataset", indicator.datasetName());
        if (indicator.startedAt() != null) {
            properties.setProperty("startedAt", indicator.startedAt());
        }
        if (indicator.updatedAt() != null) {
            properties.setProperty("updatedAt", indicator.updatedAt());
        }
        properties.setProperty("sizeBefore", Long.toString(indicator.sizeBefore()));
        properties.setProperty("sizeAfter", Long.toString(indicator.sizeAfter()));
        if (indicator.error() != null) {
            properties.setProperty(ERROR, indicator.error());
        }

        File indicatorFile = getCompactionIndicatorFile(dsg);
        File tempFile = new File(indicatorFile.getParentFile(), indicatorFile.getName() + ".tmp");
        try (OutputStream output = new FileOutputStream(tempFile)) {
            properties.store(output, "Smart Cache Graph compaction status");
        } catch (IOException e) {
            LOG.warn("[Compaction] Unable to write compaction indicator file {}", indicatorFile, e);
            return;
        }

        try {
            moveCompactionIndicator(tempFile.toPath(), indicatorFile.toPath());
        } catch (IOException e) {
            LOG.warn("[Compaction] Unable to move compaction indicator file into place {}", indicatorFile, e);
            try {
                Files.delete(tempFile.toPath());
            } catch (IOException cleanupError) {
                LOG.warn("[Compaction] Unable to delete temporary indicator file {}", tempFile, cleanupError);
            }
        }
    }

    private static void moveCompactionIndicator(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static long parseLongProperty(String value) {
        if (value == null) {
            return -1;
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static String summarizeThrowable(Throwable t) {
        String message = t.getMessage();
        if (message == null || message.isBlank()) {
            return t.getClass().getName();
        }
        return t.getClass().getName() + ": " + message;
    }

    // S1948: Embedded Jetty does not serialise these servlets or replicate their injected service state.
    @SuppressWarnings("java:S1948")
    private static class CompactOneServlet extends HttpServlet {
        private final DatasetGraph dsg;
        private final String datasetName;
        private final CompactionJobManager jobManager;

        public CompactOneServlet(DatasetGraph dsg, String datasetName, CompactionJobManager jobManager) {
            this.dsg = dsg;
            this.datasetName = datasetName;
            this.jobManager = jobManager;
        }

        @Override
        public void doPost(HttpServletRequest req, HttpServletResponse res) {
            if (Boolean.parseBoolean(req.getParameter("async"))) {
                res.setStatus(HttpServletResponse.SC_ACCEPTED);
                processResponse(res,
                                this.jobManager.submit(this.datasetName,
                                                       "COMPACT_DATASET",
                                                       "/$/compaction/jobs" + this.datasetName + "/",
                                                       () -> executeCompactOne(this.dsg, this.datasetName)));
                return;
            }
            writeSyncResponse(res, executeCompactOne(this.dsg, this.datasetName));
        }

        private static CompactionOperationResponse executeCompactOne(final DatasetGraph dsg, final String datasetName) {
            try {
                final CompactionStatus outcome = compactDatasetGraphDatabase(dsg, datasetName, true);
                return new CompactionOperationResponse(HttpServletResponse.SC_OK,
                                                       toCompactionSummaryJson(Map.of(datasetName, outcome)));
            } catch (Exception e) {
                FmtLog.error(GraphLog.configLog, "Error while compacting dataset " + datasetName, e);
                return compactionFailureResponse(compactionFailureDetails(datasetName, e));
            }
        }

      private static String compactionFailureDetails(String datasetName, Throwable t) {
            return "Compaction failed for dataset " + datasetName + ": "
                    + (t.getMessage() != null ? t.getMessage() : t.getClass().getName());
        }
    }

    // S1948: Embedded Jetty does not serialise these servlets or replicate their injected service state.
    @SuppressWarnings("java:S1948")
    private static class CompactAllServlet extends HttpServlet {
        private final GraphDatasetRegistry dapRegistry;
        private final CompactionJobManager jobManager;

        public CompactAllServlet(GraphDatasetRegistry dapRegistry, CompactionJobManager jobManager) {
            this.dapRegistry = dapRegistry;
            this.jobManager = jobManager;
        }

        @Override
        public void doPost(HttpServletRequest req, HttpServletResponse res) {
            if (Boolean.parseBoolean(req.getParameter("async"))) {
                res.setStatus(HttpServletResponse.SC_ACCEPTED);
                processResponse(res,
                                this.jobManager.submit(ALL_DATASETS_SCOPE,
                                                       "COMPACT_ALL_DATASETS",
                                                       "/$/compaction/jobs/all/",
                                                       () -> executeCompactAll(this.dapRegistry)));
                return;
            }
            writeSyncResponse(res, executeCompactAll(this.dapRegistry));
        }

        private static CompactionOperationResponse executeCompactAll(final GraphDatasetRegistry dapRegistry) {
            if (dapRegistry == null) {
                return compactionFailureResponse("No GraphDatasetHandle registry configured");
            }

            final Map<String, CompactionStatus> outcomes = new LinkedHashMap<>();
            final Map<String, String> failures = new LinkedHashMap<>();
            for (GraphDatasetHandle dataAccessPoint : dapRegistry.accessPoints()) {
                final GraphService dataService = dataAccessPoint.getDataService();
                final String datasetName = dataAccessPoint.getName();
                try {
                    final CompactionStatus outcome = compactDatasetGraphDatabase(dataService.getDataset(), datasetName, true);
                    outcomes.put(datasetName, outcome);
                } catch (Exception e) {
                    failures.put(datasetName, e.getMessage() != null ? e.getMessage() : e.getClass().getName());
                    FmtLog.error(GraphLog.configLog, "Error while compacting dataset " + datasetName, e);
                }
            }

            if (!failures.isEmpty()) {
                StringBuilder details = new StringBuilder("Compaction failed for one or more datasets: ");
                boolean first = true;
                for (Map.Entry<String, String> entry : failures.entrySet()) {
                    if (!first) {
                        details.append("; ");
                    }
                    first = false;
                    details.append(entry.getKey()).append("=").append(entry.getValue());
                }
                FmtLog.error(GraphLog.configLog, details.toString());
                return compactionFailureResponse(details.toString());
            }
            return new CompactionOperationResponse(HttpServletResponse.SC_OK, toCompactionSummaryJson(outcomes));
        }
    }

    // S1948: Embedded Jetty does not serialise these servlets or replicate their injected service state.
    @SuppressWarnings("java:S1948")
    private static final class CompactionJobsServlet extends HttpServlet {
        private final CompactionJobManager jobManager;
        private final String scope;

        private CompactionJobsServlet(final CompactionJobManager jobManager, final String scope) {
            this.jobManager = jobManager;
            this.scope = scope;
        }

        @Override
        protected void doGet(final HttpServletRequest req, final HttpServletResponse res) {
            final ObjectNode resultNode = OBJECT_MAPPER.createObjectNode();
            final String pathInfo = req.getPathInfo();
            if (pathInfo == null || pathInfo.isBlank() || "/".equals(pathInfo)) {
                resultNode.set("jobs", this.jobManager.listJobs(this.scope));
                processResponse(res, resultNode);
                return;
            }

            final String jobId = pathInfo.startsWith("/") ? pathInfo.substring(1) : pathInfo;
            this.jobManager.getJob(this.scope, jobId).ifPresentOrElse(job -> {
                resultNode.set("job", job);
                processResponse(res, resultNode);
            }, () -> {
                res.setStatus(HttpServletResponse.SC_NOT_FOUND);
                resultNode.put(ERROR, "Unknown compaction job id: " + jobId);
                processResponse(res, resultNode);
            });
        }
    }

    private static CompactionOperationResponse compactionFailureResponse(final String details) {
        final ObjectNode body = OBJECT_MAPPER.createObjectNode();
        body.put(ERROR, details != null ? details : "Compaction failed.");
        return new CompactionOperationResponse(HttpServletResponse.SC_INTERNAL_SERVER_ERROR, body);
    }

    private static void writeSyncResponse(final HttpServletResponse res, final CompactionOperationResponse response) {
        if (response.statusCode() >= 400) {
            HttpErrors.errorOccurred(response.body().path(ERROR).asText("Compaction failed."));
            return;
        }
        res.setStatus(response.statusCode());
        res.setContentType("application/json");
        res.setCharacterEncoding(StandardCharsets.UTF_8.name());
        try {
            res.getWriter().write(OBJECT_MAPPER.writeValueAsString(response.body()));
        } catch (IOException e) {
            FmtLog.warn(GraphLog.configLog, "Error writing compaction response", e);
        }
    }

    private static ObjectNode toCompactionSummaryJson(final Map<String, CompactionStatus> outcomes) {
        final ObjectNode body = OBJECT_MAPPER.createObjectNode();
        body.put(STATUS, "ok");
        final ObjectNode datasetsNode = body.putObject("datasets");
        outcomes.forEach((datasetName, outcome) -> datasetsNode.put(datasetName, outcome.name()));
        return body;
    }
}
