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

import io.telicent.smart.cache.configuration.Configurator;
import io.telicent.smart.cache.distribution.lifecycle.config.DistributionLifecycleConfiguration;
import io.telicent.smart.cache.distribution.lifecycle.events.listeners.DistributionLifecycleListener;
import io.telicent.smart.cache.distribution.lifecycle.store.DistributionLifecycleStateStore;
import io.telicent.smart.cache.distribution.lifecycle.store.hibernate.HibernateDistributionLifecycleStateStore;
import io.telicent.smart.cache.distribution.lifecycle.tracker.DistributionLifecycleTracker;
import io.telicent.smart.cache.distribution.lifecycle.tracker.DistributionLifecycleTrackerRegistry;
import io.telicent.smart.cache.security.data.distribution.DistributionLifecycleFilters;
import io.telicent.smart.cache.security.data.distribution.DistributionLifecycleStateFile;
import io.telicent.smart.cache.security.data.plugins.DataSecurityPlugin;
import io.telicent.smart.cache.security.data.plugins.DataSecurityPluginLoader;
import io.telicent.smart.cache.sources.kafka.config.KafkaConfiguration;
import io.telicent.smart.cache.storage.hibernate.configuration.DatabaseConfiguration;
import io.telicent.smart.cache.storage.hibernate.configuration.h2.H2Configuration;
import org.apache.commons.lang3.StringUtils;
import org.apache.jena.fuseki.kafka.FKRegistry;
import org.apache.jena.fuseki.main.FusekiServer;
import org.apache.jena.fuseki.main.sys.FusekiModule;
import org.apache.jena.fuseki.server.DataAccessPoint;
import org.apache.jena.fuseki.server.DataAccessPointRegistry;
import org.apache.jena.kafka.KConnectorDesc;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.sparql.core.DatasetGraphWrapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static io.telicent.smart.cache.distribution.lifecycle.config.DistributionLifecycleConfiguration.*;

/**
 * A Fuseki module that makes Smart Cache Graph "distribution lifecycle aware". It can be thought of having 2 parts:
 * <ol>
 *     <li>A distribution lifecycle aware dataset filter on each ABAC dataset</li>
 *     <li>A distribution lifecycle tracker that responds to delete messages and acts accordingly.</li>
 * </ol>
 */
public class FMod_DistributionLifecycle implements FusekiModule {

    private static final Logger LOGGER = LoggerFactory.getLogger(FMod_DistributionLifecycle.class);

    public static final String ROUTE_TO_NAMED_GRAPHS = "ROUTE_TO_NAMED_GRAPHS";
    public static final String DISTRIBUTION_LIFECYCLE_APP_ID = "DISTRIBUTION_LIFECYCLE_APP_ID";
    public static final String DISTRIBUTION_LIFECYCLE_TOPIC = "DISTRIBUTION_LIFECYCLE_TOPIC";
    public static final String DISTRIBUTION_LIFECYCLE_DLQ_TOPIC = "DISTRIBUTION_LIFECYCLE_DLQ_TOPIC";
    public static final String DISTRIBUTION_LIFECYCLE_CONSUMER_GROUP = "DISTRIBUTION_LIFECYCLE_CONSUMER_GROUP";
    public static final String DISTRIBUTION_LIFECYCLE_BOOTSTRAP_SERVERS = "DISTRIBUTION_LIFECYCLE_BOOTSTRAP_SERVERS";

    static final String DEFAULT_TOPIC = "distribution-lifecycle";
    static final String DEFAULT_DLQ_TOPIC = "distribution-lifecycle.dlq";
    static final String DEFAULT_CONSUMER_GROUP = "smart-cache-graph-distribution-lifecycle";
    static final String DEFAULT_STATE_FILE = "distribution-lifecycle.state";
    static final String DEFAULT_APP_ID = "smart-cache-graph";
    static final int DEFAULT_LISTENER_THREADS = 4;
    private static final long TRACKER_STARTUP_RETRY_DELAY_MS = 1_000L;
    private static final AtomicInteger TRACKER_STARTER_THREAD_ID = new AtomicInteger();

    private final DistributionLifecycleReadiness readiness = DistributionLifecycleReadiness.getInstance();
    @SuppressWarnings("java:S3077")
    private volatile List<String> filteredDataAccessPoints = List.of();
    // One module instance belongs to one server build; stopped modules must not be reused.
    private volatile boolean startupInitiated;
    private final CompletableFuture<DistributionLifecycleStateStore> ingestStateStore = new CompletableFuture<>();
    @SuppressWarnings("java:S3077")
    private volatile DistributionLifecycleTracker tracker;
    @SuppressWarnings("java:S3077")
    private volatile DistributionLifecycleStateStore stateStore;
    @SuppressWarnings("java:S3077")
    private volatile DistributionLifecycleStateFileWriter stateFileWriter;
    private volatile boolean stopped;
    // Whether tracker startup has completed and published its state, i.e. readiness may report READY
    private volatile boolean trackerReady;
    @SuppressWarnings("java:S3077")
    private volatile ExecutorService trackerStarter;

    @Override
    public String name() {
        return "Distribution Lifecycle";
    }

    @Override
    public void configured(FusekiServer.Builder serverBuilder, DataAccessPointRegistry dapRegistry, Model configModel) {
        this.filteredDataAccessPoints = List.of();

        final String configuredStateFile = Configurator.get(DISTRIBUTION_LIFECYCLE_STATE_FILE);
        if (StringUtils.isBlank(configuredStateFile)) {
            LOGGER.info("Distribution lifecycle filtering is DISABLED: {} is not configured",
                        DISTRIBUTION_LIFECYCLE_STATE_FILE);
            return;
        }
        if (!routeToNamedGraphsEnabled()) {
            LOGGER.warn("Distribution lifecycle filtering is DISABLED: {} is configured but {} is disabled",
                        DISTRIBUTION_LIFECYCLE_STATE_FILE, ROUTE_TO_NAMED_GRAPHS);
            return;
        }
        if (dapRegistry == null) {
            LOGGER.warn(
                    "Distribution lifecycle filtering is ENABLED but there is no Data Access Point Registry, so the " + "lifecycle filter has NOT been installed on any dataset");
            return;
        }
        // NB - Deliberately the RAW configured value, not applicationId(): the read side only verifies the state
        //      file's application when an id has been explicitly configured, otherwise it is lenient and accepts any
        //      state file.  The tracker (write side) uses applicationId() as it must tag the file with a concrete id,
        //      and its default keeps the two sides consistent when an id is explicitly configured or left unset.
        final String application = Configurator.get(DISTRIBUTION_LIFECYCLE_APP_ID);
        final String stateFile = stateFilePath();
        LOGGER.info(
                "Distribution lifecycle filtering is ENABLED: state file '{}', application id '{}' (state file " + "application is {} on the read side)",
                stateFile, StringUtils.defaultIfBlank(application, applicationId()),
                StringUtils.isBlank(application) ? "not verified" : "verified");

        final DataSecurityPlugin dataSecurityPlugin = DataSecurityPluginLoader.load();
        final Optional<DistributionLifecycleFilters> distributionLifecycleFilters =
                dataSecurityPlugin.prepareDistributionLifecycleFilters();
        if (distributionLifecycleFilters.isEmpty()) {
            // Deliberately an error - the deployment has asked for lifecycle filtering but the loaded Data Security
            // Plugin cannot provide it, so withdrawn distributions would silently remain queryable.
            LOGGER.error(
                    "Distribution lifecycle filtering is ENABLED but the loaded Data Security Plugin ({}) provides no " + "DistributionLifecycleFilters implementation.  Distributions that are not Active will NOT be " + "hidden from queries!",
                    dataSecurityPlugin.getClass().getName());
            return;
        }

        final DistributionLifecycleFilters dlfs = distributionLifecycleFilters.get();
        // NB - Several data access points can share a single dataset, and installIfConfigured() only returns true for
        //      the first access point that presents a given dataset.  So the decision is made once per dataset, keyed
        //      by identity, and the outcome is then attributed to every access point that uses that dataset.  Keying
        //      on access point names alone would report the second and subsequent access points of a shared, and
        //      correctly filtered, dataset as unfiltered.
        final Map<DatasetGraph, Boolean> filteredDatasets = new IdentityHashMap<>();
        final List<String> filtered = new ArrayList<>();
        final List<String> unfiltered = new ArrayList<>();
        for (DataAccessPoint dap : dapRegistry.accessPoints()) {
            final DatasetGraph dataset = dap.getDataService().getDataset();
            final boolean isFiltered =
                    filteredDatasets.computeIfAbsent(dataset, d -> dlfs.installIfConfigured(d, application, stateFile));
            if (isFiltered) {
                filtered.add(dap.getName());
                LOGGER.info("Distribution lifecycle filter installed on dataset {} ({}), endpoints: {}", dap.getName(),
                            dataset.getClass().getSimpleName(), endpointNames(dap));
            } else {
                // Either the dataset isn't one the Data Security Plugin can filter, or a lifecycle filter was already
                // installed on it by an earlier call.  Logged so an unexpectedly unfiltered dataset shows up at
                // startup rather than as a silent data leak.
                unfiltered.add(dap.getName());
                LOGGER.warn(
                        "Distribution lifecycle filter NOT installed on dataset {} ({}), endpoints: {} - queries " + "against this dataset do not enforce distribution lifecycle",
                        dap.getName(), dataset.getClass().getSimpleName(), endpointNames(dap));
            }
        }
        this.filteredDataAccessPoints = List.copyOf(filtered);

        if (filtered.isEmpty()) {
            LOGGER.error(
                    "Distribution lifecycle filtering is ENABLED but the lifecycle filter was not installed on ANY " + "dataset.  Distributions that are not Active will NOT be hidden from queries!");
        } else {
            final long filteredDatasetCount = filteredDatasets.values().stream().filter(Boolean::booleanValue).count();
            LOGGER.info(
                    "Distribution lifecycle filter active on {} dataset(s), covering data access point(s) {}; " + "unfiltered data access point(s): {}",
                    filteredDatasetCount, filtered, unfiltered.isEmpty() ? "none" : unfiltered);
        }
    }

    /**
     * The names of the Fuseki data access points that the distribution lifecycle filter was successfully installed on
     * during {@link #configured(FusekiServer.Builder, DataAccessPointRegistry, Model)}.
     *
     * @return Data access point names, empty if lifecycle filtering is disabled or nothing could be filtered
     */
    Collection<String> filteredDataAccessPoints() {
        return this.filteredDataAccessPoints;
    }

    private static String endpointNames(DataAccessPoint dap) {
        final List<String> names = new ArrayList<>();
        dap.getDataService()
           .forEachEndpoint(endpoint -> names.add(
                   endpoint.isUnnamed() ? dap.getName() : dap.getName() + "/" + endpoint.getName()));
        return String.join(", ", names);
    }

    @Override
    public void serverBeforeStarting(FusekiServer server) {
        this.startupInitiated = true;
        configureReadiness();

        if (!isEnabled()) {
            LOGGER.debug("Distribution lifecycle tracker disabled ({}=false)", DISTRIBUTION_LIFECYCLE_ENABLED);
            return;
        }
        if (!routeToNamedGraphsEnabled()) {
            LOGGER.warn("Distribution lifecycle tracker ignored because ROUTE_TO_NAMED_GRAPHS is disabled");
            return;
        }
        if (this.tracker != null || this.trackerStarter != null) {
            LOGGER.warn("Distribution lifecycle tracker already started");
            return;
        }

        String bootstrapServers =
                selectBootstrapServers(connectors(), Configurator.get(DISTRIBUTION_LIFECYCLE_BOOTSTRAP_SERVERS));
        if (StringUtils.isBlank(bootstrapServers)) {
            LOGGER.warn(
                    "Distribution lifecycle tracker is enabled but no Kafka bootstrap servers could be determined.");
            this.readiness.markFailed(
                    "Distribution lifecycle tracker is enabled but no Kafka bootstrap servers could be determined.");
            this.ingestStateStore.completeExceptionally(
                    new IllegalStateException("No Kafka bootstrap servers for distribution lifecycle tracker"));
            return;
        }
        Properties kafkaProperties = connectionPropertiesFor(bootstrapServers);

        String application = applicationId();
        String topic = configOrDefault(DISTRIBUTION_LIFECYCLE_TOPIC, DEFAULT_TOPIC);
        String dlqTopic = configOrDefault(DISTRIBUTION_LIFECYCLE_DLQ_TOPIC, DEFAULT_DLQ_TOPIC);
        String consumerGroup = consumerGroup();
        String stateFile = stateFilePath();

        this.readiness.markStarting("Distribution lifecycle tracker is starting or catching up.");
        ExecutorService starter = Executors.newSingleThreadExecutor(r -> {
            Thread thread =
                    new Thread(r, "distribution-lifecycle-startup-" + TRACKER_STARTER_THREAD_ID.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        });
        this.trackerStarter = starter;
        starter.submit(
                () -> startupTracker(starter, server, bootstrapServers, kafkaProperties, application, topic, dlqTopic,
                                     consumerGroup, stateFile));
    }

    @Override
    public void serverStopped(FusekiServer server) {
        this.stopped = true;
        this.ingestStateStore.completeExceptionally(new IllegalStateException("Distribution lifecycle stopped"));
        // If startup outlives the bounded shutdown wait, its finally block owns cleanup. Never close a store
        // underneath a tracker constructor that is still using it.
        if (closeTrackerStarter()) {
            closeTracker();
        }
        this.readiness.reset();
    }

    /**
     * Stops the tracker (by closing the Kafka event source and sinks), stops writing the state file, and closes the state
     * store.
     */
    private void closeTracker() {
        if (this.tracker != null) {
            try {
                this.tracker.close();
            } finally {
                this.tracker = null;
            }
        }
        this.trackerReady = false;
        if (this.stateFileWriter != null) {
            try {
                this.stateFileWriter.close();
            } finally {
                this.stateFileWriter = null;
            }
        }
        if (this.stateStore != null) {
            try {
                this.stateStore.close();
            } catch (Exception e) {
                LOGGER.warn("Error closing distribution lifecycle state store", e);
            } finally {
                this.stateStore = null;
            }
        }
    }

    private boolean closeTrackerStarter() {
        ExecutorService starter = this.trackerStarter;
        if (starter == null) {
            return true;
        }
        starter.shutdownNow();
        try {
            return starter.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return starter.isTerminated();
        }
    }

    /**
     * Indicates whether the lifecycle tracker is currently running.
     *
     * @return True if the tracker has been started, false otherwise
     */
    boolean isRunning() {
        return this.tracker != null && this.tracker.isRunning();
    }

    private void startupTracker(ExecutorService starter, FusekiServer server, String bootstrapServers,
                                Properties kafkaProperties, String application, String topic, String dlqTopic,
                                String consumerGroup, String stateFile) {
        try {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    // The state file is what the lifecycle query filters and readiness read, the tracker rewrites it
                    // from the state store as lifecycle events change distribution states
                    this.stateFileWriter =
                            new DistributionLifecycleStateFileWriter(Path.of(stateFile), application, () -> this.stateStore,
                                                                     stateFilePublicationListener(stateFile));
                    this.tracker = createTracker(server, bootstrapServers, kafkaProperties, application, topic, dlqTopic,
                                                 consumerGroup, stateFile);
                    this.stateStore = this.tracker.getStateStore();
                    if (this.stopped || Thread.currentThread().isInterrupted()) {
                        return;
                    }
                    // Publish the caught-up states before reporting ready, so filters never see a stale file once ready
                    this.stateFileWriter.write();
                    this.trackerReady = true;
                    this.readiness.markReady();
                    if (this.stateFileWriter.isFailing()) {
                        // A scheduled write failed after ours succeeded, its failure report must not be overwritten
                        this.readiness.markFailed(stateFileUnpublishedReason(stateFile, null));
                    }
                    // Publish only after catch-up succeeds. Failed attempts close their stores and are never exposed.
                    this.ingestStateStore.complete(this.stateStore);
                    LOGGER.info(
                            "Distribution lifecycle tracker enabled: consuming topic '{}' from {} (consumer group '{}', application '{}')",
                            topic, bootstrapServers, consumerGroup, application);
                    return;
                } catch (RuntimeException | LinkageError e) {
                    closeTracker();
                    if (isCatchUpFailure(e)) {
                        this.readiness.markStarting(
                                "Distribution lifecycle tracker is still catching up; lifecycle state is not yet usable.");
                        LOGGER.warn("Distribution lifecycle tracker is still catching up; retrying startup", e);
                        Thread.sleep(TRACKER_STARTUP_RETRY_DELAY_MS);
                    } else {
                        this.ingestStateStore.completeExceptionally(e);
                        this.readiness.markFailed("Distribution lifecycle tracker is unavailable: " + rootMessage(e));
                        LOGGER.error(
                                "Failed to start distribution lifecycle tracker; lifecycle events will NOT be processed",
                                e);
                        return;
                    }
                }
            }
        } catch (InterruptedException e) {
            this.ingestStateStore.completeExceptionally(e);
            Thread.currentThread().interrupt();
        } finally {
            if (this.stopped) {
                closeTracker();
            }
            starter.shutdown();
            if (this.trackerStarter == starter) {
                this.trackerStarter = null;
            }
        }
    }

    /**
     * Creates the tracker's state store, Smart Cache Storage's Hibernate store backed by an H2 file database
     *
     * @param databaseName H2 database base path, H2 adds the {@code .mv.db} extension
     * @return State store
     */
    DistributionLifecycleStateStore createStateStore(String databaseName) {
        return new HibernateDistributionLifecycleStateStore(H2Configuration.prepareFileConnectionProperties(
                DatabaseConfiguration.builder().database(databaseName).build(), null));
    }

    DistributionLifecycleTracker createTracker(FusekiServer server, String bootstrapServers, Properties kafkaProperties,
                                               String application, String topic, String dlqTopic, String consumerGroup,
                                               String stateFile) {
        this.stateStore = createStateStore(DatabaseConfiguration.fromConfigurator().getDatabase());

        KafkaConfiguration kafkaConfig = KafkaConfiguration.builder()
                                                           .bootstrapServers(bootstrapServers)
                                                           .clientProperties(kafkaProperties)
                                                           .consumerGroup(consumerGroup)
                                                           .inputTopic(topic)
                                                           .outputTopic(topic)
                                                           .dlqTopic(dlqTopic)
                                                           .build();

        DistributionLifecycleListener graphDeletion = new DistributionGraphDeletionListener(() -> getDatasets(server));
        DistributionLifecycleListener listener =
                DistributionLifecycleConfiguration.createAcknowledgingListener(kafkaConfig, application,
                                                                               SmartCacheGraph.VERSION, this.stateStore,
                                                                               graphDeletion);

        List<DistributionLifecycleListener> listeners = new ArrayList<>(List.of(listener));
        if (this.stateFileWriter != null) {
            listeners.add(this.stateFileWriter);
        }
        DistributionLifecycleTracker created = DistributionLifecycleConfiguration.createTracker(
                kafkaConfig, application, this.stateStore, listenerThreads(), listeners);
        // NB - Only replace the registered tracker once ours has been successfully created, a failed (or retried)
        //      startup attempt must not close and clear whatever tracker is currently registered
        DistributionLifecycleTrackerRegistry.reset();
        DistributionLifecycleTrackerRegistry.setInstance(created);
        return created;
    }

    /**
     * Indicates whether Fuseki has called {@link #serverBeforeStarting(FusekiServer)} on this instance, i.e. whether
     * it is registered with the server
     *
     * @return True if startup has been initiated
     */
    boolean startupInitiated() {
        return this.startupInitiated;
    }

    /**
     * Waits until the tracker has caught up and its state store is usable for ingest filtering.  Called from the Kafka
     * module's {@code serverAfterStarting()}, i.e. after HTTP is up and never inside a dataset transaction.  Throws
     * {@link IllegalStateException} if the tracker fails to start or the server stops.
     *
     * @return Shared state store
     */
    DistributionLifecycleStateStore awaitIngestStateStore() {
        try {
            return this.ingestStateStore.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted waiting for distribution lifecycle state", e);
        } catch (ExecutionException e) {
            throw new IllegalStateException("Cannot start Kafka ingest without usable distribution lifecycle state", e);
        }
    }

    void ingestStartupFailed(Throwable error) {
        if (!this.stopped) {
            this.readiness.markFailed("Kafka ingest could not start: " + rootMessage(error));
        }
    }

    private void configureReadiness() {
        String configuredStateFile = Configurator.get(DISTRIBUTION_LIFECYCLE_STATE_FILE);
        boolean trackerEnabled = routeToNamedGraphsEnabled() && isEnabled();
        boolean filteringEnabled = routeToNamedGraphsEnabled()
                                   && (StringUtils.isNotBlank(configuredStateFile) || trackerEnabled);
        DistributionLifecycleStateFile stateFile = filteringEnabled ?
                                                   new DistributionLifecycleStateFile(Path.of(stateFilePath()),
                                                                                      Configurator.get(
                                                                                              DISTRIBUTION_LIFECYCLE_APP_ID)) :
                                                   null;
        this.readiness.configure(filteringEnabled, trackerEnabled, stateFile,
                                 () -> this.tracker != null && this.tracker.isRunning());
    }

    private static boolean isCatchUpFailure(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            String message = current.getMessage();
            if (message != null && message.contains("cannot make up to date decisions about distribution lifecycle")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Reflects state file publication failures in readiness: the filters can't see current lifecycle state while the
     * file can't be published, so Graph must not report ready, and it may again once publishing recovers
     *
     * @param stateFile State file path
     * @return Publication listener
     */
    DistributionLifecycleStateFileWriter.PublicationListener stateFilePublicationListener(String stateFile) {
        return new DistributionLifecycleStateFileWriter.PublicationListener() {
            @Override
            public void failed(RuntimeException error) {
                readiness.markFailed(stateFileUnpublishedReason(stateFile, error));
            }

            @Override
            public void recovered() {
                // During startup readiness is reported once the tracker has caught up and published its state
                if (trackerReady) {
                    readiness.markReady();
                }
            }
        };
    }

    private static String stateFileUnpublishedReason(String stateFile, RuntimeException error) {
        return "Distribution lifecycle state file " + stateFile + " cannot be published, distribution graphs are hidden "
               + "until it is" + (error != null ? ": " + rootMessage(error) : "");
    }

    private static String rootMessage(Throwable error) {
        Throwable current = error;
        while (current.getCause() != null) {
            current = current.getCause();
        }
        return StringUtils.defaultIfBlank(current.getMessage(), error.getClass().getSimpleName());
    }

    /**
     * Returns the current set of ABAC datasets registered with the server.
     *
     * @param server Fuseki server
     * @return ABAC datasets
     */
    static Collection<DatasetGraphWrapper> wrappedDatasets(FusekiServer server) {
        List<DatasetGraphWrapper> datasets = new ArrayList<>();
        DataAccessPointRegistry registry = server.getDataAccessPointRegistry();
        if (registry == null) {
            return datasets;
        }
        for (DataAccessPoint dataAccessPoint : registry.accessPoints()) {
            if (dataAccessPoint.getDataService().getDataset() instanceof DatasetGraphWrapper wrapped) {
                datasets.add(wrapped);
            }
        }
        return datasets;
    }

    /**
     * Returns the current set of datasets registered with the server.
     *
     * @param server Fuseki server
     * @return datasets
     */
    static Collection<DatasetGraph> getDatasets(FusekiServer server) {
        final List<DatasetGraph> datasets = new ArrayList<>();
        final DataAccessPointRegistry registry = server.getDataAccessPointRegistry();
        if (registry == null) {
            return datasets;
        }
        for (DataAccessPoint dataAccessPoint : registry.accessPoints()) {
            datasets.add(dataAccessPoint.getDataService().getDataset());
        }
        return datasets;
    }

    /**
     * Determine Kafka bootstrap servers for the lifecycle data.
     *
     * @param connectors Previously configured Kafka connectors
     * @param explicit   Explicit configuration - to use if set.
     * @return Bootstrap server(s) to use.
     * <p>
     * Note: We only work with 1 connector (i.e. 1 cluster).
     */
    static String selectBootstrapServers(Collection<KConnectorDesc> connectors, String explicit) {
        if (StringUtils.isNotBlank(explicit)) {
            return explicit;
        }
        Set<String> distinct = new LinkedHashSet<>();
        for (KConnectorDesc connector : connectors) {
            if (StringUtils.isNotBlank(connector.getBootstrapServers())) {
                distinct.add(connector.getBootstrapServers());
            }
        }
        if (distinct.isEmpty()) {
            return null;
        }
        if (distinct.size() > 1) {
            LOGGER.error(
                    "Configured Fuseki-Kafka connectors target multiple Kafka clusters {}; set {} to indicate which cluster hosts the distribution lifecycle topic, or have the connectors share a single fk:Cluster definition",
                    distinct, DISTRIBUTION_LIFECYCLE_BOOTSTRAP_SERVERS);
            return null;
        }
        return distinct.iterator().next();
    }

    /**
     * Extracts just the Kafka connection properties from a connector's configuration.
     *
     * @param connector Kafka connector descriptor
     * @return Connection/security properties
     */
    static Properties connectionProperties(KConnectorDesc connector) {
        Properties source = connector.getKafkaConsumerProps();
        Properties connection = new Properties();
        if (source != null) {
            for (String key : source.stringPropertyNames()) {
                if (key.startsWith("security.") || key.startsWith("sasl.") || key.startsWith("ssl.")) {
                    connection.setProperty(key, source.getProperty(key));
                }
            }
        }
        return connection;
    }

    private Properties connectionPropertiesFor(String bootstrapServers) {
        for (KConnectorDesc connector : connectors()) {
            if (bootstrapServers.equals(connector.getBootstrapServers())) {
                return connectionProperties(connector);
            }
        }
        return new Properties();
    }

    private static Collection<KConnectorDesc> connectors() {
        Collection<KConnectorDesc> connectors = FKRegistry.get().getConnectors();
        return connectors == null ? List.of() : connectors;
    }

    public static String applicationId() {
        return configOrDefault(DISTRIBUTION_LIFECYCLE_APP_ID, DEFAULT_APP_ID);
    }

    public static String stateFilePath() {
        return configOrDefault(DISTRIBUTION_LIFECYCLE_STATE_FILE, DEFAULT_STATE_FILE);
    }

    public static String consumerGroup() {
        return StringUtils.defaultIfBlank(Configurator.get(DISTRIBUTION_LIFECYCLE_CONSUMER_GROUP),
                                          DEFAULT_CONSUMER_GROUP + "-" + applicationId());
    }

    private static boolean isEnabled() {
        return Configurator.get(DISTRIBUTION_LIFECYCLE_ENABLED, Boolean::parseBoolean, false);
    }

    /**
     * Determines how many threads are used to dispatch lifecycle events to listeners.
     * <p>
     * Note that we default to {@value #DEFAULT_LISTENER_THREADS} rather than the Smart Caches Core default of
     * {@code 1}: a graph deletion can take a while and a single dispatch thread would let one deletion block the
     * listeners for the subsequent (effectively no-op) lifecycle events.
     * </p>
     *
     * @return Listener thread count, always at least 1
     */
    static int listenerThreads() {
        final int threads =
                Configurator.get(new String[] { DISTRIBUTION_LIFECYCLE_LISTENER_THREADS }, Integer::parseInt,
                                 DEFAULT_LISTENER_THREADS);
        if (threads < 1) {
            LOGGER.warn("Ignoring invalid {} value {}, using {} instead", DISTRIBUTION_LIFECYCLE_LISTENER_THREADS,
                        threads, DEFAULT_LISTENER_THREADS);
            return DEFAULT_LISTENER_THREADS;
        }
        return threads;
    }

    private static boolean routeToNamedGraphsEnabled() {
        return Configurator.get(ROUTE_TO_NAMED_GRAPHS, Boolean::parseBoolean, false);
    }

    private static String configOrDefault(String key, String defaultValue) {
        return StringUtils.defaultIfBlank(Configurator.get(key), defaultValue);
    }
}
