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

import io.telicent.jena.abac.ABAC;
import io.telicent.jena.abac.SysABAC;
import io.telicent.jena.abac.attributes.syntax.AEX;
import io.telicent.jena.abac.core.CxtABAC;
import io.telicent.jena.abac.core.DatasetGraphABAC;
import io.telicent.jena.abac.labels.Labels;
import io.telicent.smart.cache.configuration.Configurator;
import io.telicent.smart.cache.configuration.sources.PropertiesSource;
import io.telicent.smart.cache.distribution.lifecycle.DistributionLifecycleState;
import io.telicent.smart.cache.distribution.lifecycle.events.LifecycleAction;
import io.telicent.smart.cache.distribution.lifecycle.events.utils.LifecycleStateTransition;
import io.telicent.smart.cache.distribution.lifecycle.store.DistributionLifecycleStateStore;
import io.telicent.smart.cache.distribution.lifecycle.store.hibernate.HibernateDistributionLifecycleStateStore;
import io.telicent.smart.cache.storage.hibernate.configuration.DatabaseConfiguration;
import io.telicent.smart.cache.distribution.lifecycle.tracker.DistributionLifecycleTracker;
import org.apache.jena.fuseki.main.FusekiServer;
import org.apache.jena.fuseki.server.DataAccessPoint;
import org.apache.jena.fuseki.server.DataAccessPointRegistry;
import org.apache.jena.fuseki.server.DataService;
import org.apache.jena.fuseki.server.Operation;
import org.apache.jena.graph.Graph;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.kafka.KConnectorDesc;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.sparql.core.DatasetGraphFactory;
import org.apache.jena.sparql.core.DatasetGraphWrapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.stream.Stream;

import static io.telicent.smart.cache.distribution.lifecycle.config.DistributionLifecycleConfiguration.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

public class TestFModDistributionLifecycle {

    @AfterEach
    void cleanup() {
        Configurator.reset();
    }

    private static DatasetGraphABAC newAbacDataset() {
        return ABAC.authzDataset(DatasetGraphFactory.createTxnMem(), AEX.strALLOW, Labels.createLabelsStoreMem(),
                                 SysABAC.allowLabel, null);
    }

    @Test
    void hibernateStoreRestartsWithoutReadingLegacyJson() throws IOException {
        Path directory = Files.createTempDirectory("scg-hibernate-lifecycle");
        try {
            Path legacy = directory.resolve("state.json");
            Files.writeString(legacy, "legacy state must not be read");
            String database = directory.resolve("hibernate-state").toString();
            Configurator.setSingleSource(new PropertiesSource(new Properties()));
            FMod_DistributionLifecycle module = new FMod_DistributionLifecycle();
            try (var store = module.createStateStore(database)) {
                assertInstanceOf(HibernateDistributionLifecycleStateStore.class, store);
                assertTrue(store.isEmpty());
                store.setSourceIdentity("persisted-source");
            }
            try (var reopened = module.createStateStore(database)) {
                assertEquals("persisted-source", reopened.getSourceIdentity());
            }
            assertTrue(Files.exists(Path.of(database + ".mv.db")));
            assertEquals("legacy state must not be read", Files.readString(legacy));
        } finally {
            try (var paths = Files.walk(directory)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) { Files.deleteIfExists(path); }
            }
        }
    }

    @Test
    void abacDatasets_returnsOnlyAbacDatasets() {
        // given
        DatasetGraphABAC abac = newAbacDataset();
        DataService abacService = DataService.newBuilder(abac).addEndpoint(Operation.Query).build();
        FusekiServer server = FusekiServer.create()
                                          .port(0)
                                          .add("/abac", abacService)
                                          .add("/plain", DatasetGraphFactory.createTxnMem())
                                          .build();
        server.start();
        try {
            // when
            Collection<DatasetGraphWrapper> datasets = FMod_DistributionLifecycle.wrappedDatasets(server);

            // then
            assertEquals(1, datasets.size(), "Only the ABAC dataset should be returned");
            assertTrue(datasets.contains(abac));
        } finally {
            server.stop();
        }
    }

    @Test
    void configured_routeToNamedGraphsDisabled_doesNotInstallLifecycleFilter() {
        // given
        Configurator.setSingleSource(new PropertiesSource(new Properties()));
        DatasetGraphABAC abac = mock(DatasetGraphABAC.class);
        DataService abacService = mock(DataService.class);
        DataAccessPoint dap = mock(DataAccessPoint.class);
        DataAccessPointRegistry dapRegistry = mock(DataAccessPointRegistry.class);
        when(abacService.getDataset()).thenReturn(abac);
        when(dap.getDataService()).thenReturn(abacService);
        when(dapRegistry.accessPoints()).thenReturn(List.of(dap));
        FMod_DistributionLifecycle module = new FMod_DistributionLifecycle();

        // when
        module.configured(null, dapRegistry, null);

        // then
        verify(abac, never()).setFilterProvider(any());
    }

    @Test
    void configured_lifecycleFilteringDisabled_recordsNoFilteredDataAccessPoints() {
        // given
        Configurator.setSingleSource(new PropertiesSource(new Properties()));
        FMod_DistributionLifecycle module = new FMod_DistributionLifecycle();

        // when
        module.configured(null, null, null);

        // then
        assertTrue(module.filteredDataAccessPoints().isEmpty(),
                   "No datasets should be recorded as filtered when lifecycle filtering is disabled");
    }

    private static void enableLifecycleFiltering() throws IOException {
        Path stateFile = Files.createTempFile("distribution-lifecycle", ".json");
        stateFile.toFile().deleteOnExit();
        Files.writeString(stateFile, """
                                     {
                                       "distributions" : { }
                                     }
                                     """, StandardCharsets.UTF_8);
        Properties properties = new Properties();
        properties.setProperty(FMod_DistributionLifecycle.ROUTE_TO_NAMED_GRAPHS, "true");
        properties.setProperty(DISTRIBUTION_LIFECYCLE_STATE_FILE, stateFile.toString());
            properties.setProperty(io.telicent.smart.cache.storage.hibernate.configuration.DatabaseConfiguration.DB_NAME, stateFile + ".hibernate");
        Configurator.setSingleSource(new PropertiesSource(properties));
    }

    @Test
    void configured_installsLifecycleFilter_andRecordsEveryFilteredDataAccessPoint() throws IOException {
        // given
        enableLifecycleFiltering();

        DatasetGraphABAC abac = newAbacDataset();
        DataService abacService = DataService.newBuilder(abac).addEndpoint(Operation.Query).build();
        DataAccessPoint dap = new DataAccessPoint("/knowledge", abacService);
        DataAccessPointRegistry dapRegistry = mock(DataAccessPointRegistry.class);
        when(dapRegistry.accessPoints()).thenReturn(List.of(dap));
        FMod_DistributionLifecycle module = new FMod_DistributionLifecycle();

        // when
        module.configured(null, dapRegistry, null);

        // then
        assertEquals(List.of("/knowledge"), List.copyOf(module.filteredDataAccessPoints()),
                     "The lifecycle filter should be recorded against every dataset it was installed on");
        assertNotNull(abac.getFilterProvider(), "A lifecycle aware filter provider should have been installed");
    }

    @Test
    void configured_datasetSharedBySeveralDataAccessPoints_recordsAllOfThemAsFiltered() throws IOException {
        // given - two data access points backed by the same dataset, e.g. an alias for the same store.
        //         installIfConfigured() only returns true for the first of them, so a naive implementation would
        //         report the second as unfiltered even though it queries the very same filtered dataset.
        enableLifecycleFiltering();

        DatasetGraphABAC abac = newAbacDataset();
        DataAccessPoint primary =
                new DataAccessPoint("/knowledge", DataService.newBuilder(abac).addEndpoint(Operation.Query).build());
        DataAccessPoint alias = new DataAccessPoint("/knowledge-alias",
                                                    DataService.newBuilder(abac)
                                                               .addEndpoint(Operation.Query)
                                                               .build());
        DataAccessPointRegistry dapRegistry = mock(DataAccessPointRegistry.class);
        when(dapRegistry.accessPoints()).thenReturn(List.of(primary, alias));
        FMod_DistributionLifecycle module = new FMod_DistributionLifecycle();

        // when
        module.configured(null, dapRegistry, null);

        // then
        assertEquals(List.of("/knowledge", "/knowledge-alias"), List.copyOf(module.filteredDataAccessPoints()),
                     "Every data access point sharing a filtered dataset should be recorded as filtered");
    }

    @Test
    void trackerStartup_publishesCaughtUpStatesToTheStateFileTheFiltersRead() throws IOException {
        // given - the tracker is enabled and its Hibernate store already records the distribution as Active
        Path directory = Files.createTempDirectory("scg-lifecycle-state-file");
        FMod_DistributionLifecycle module = null;
        try {
            Path stateFile = directory.resolve("state.json");
            String database = directory.resolve("lifecycle").toString();
            String graph = "http://example.org/distributions/live";
            try (DistributionLifecycleStateStore store = new FMod_DistributionLifecycle().createStateStore(database)) {
                store.add(LifecycleAction.builder()
                                         .eventId(UUID.randomUUID())
                                         .distributionId(graph)
                                         .datasetId("dataset")
                                         .user("test@test.org")
                                         .state(new LifecycleStateTransition(DistributionLifecycleState.Unregistered,
                                                                             DistributionLifecycleState.Active))
                                         .build());
            }
            Properties properties = new Properties();
            properties.setProperty(DISTRIBUTION_LIFECYCLE_ENABLED, "true");
            properties.setProperty(FMod_DistributionLifecycle.ROUTE_TO_NAMED_GRAPHS, "true");
            properties.setProperty(DISTRIBUTION_LIFECYCLE_STATE_FILE, stateFile.toString());
            properties.setProperty(FMod_DistributionLifecycle.DISTRIBUTION_LIFECYCLE_BOOTSTRAP_SERVERS, "localhost:9");
            properties.setProperty(DatabaseConfiguration.DB_NAME, database);
            Configurator.setSingleSource(new PropertiesSource(properties));

            DatasetGraphABAC abac = newAbacDataset();
            DataService abacService = DataService.newBuilder(abac).addEndpoint(Operation.Query).build();
            DataAccessPointRegistry dapRegistry = mock(DataAccessPointRegistry.class);
            when(dapRegistry.accessPoints()).thenReturn(List.of(new DataAccessPoint("/knowledge", abacService)));
            module = new FMod_DistributionLifecycle() {
                // Stands in for the Kafka backed tracker, the rest of startup is Graph's real code
                @Override
                DistributionLifecycleTracker createTracker(FusekiServer server, String bootstrapServers,
                                                           Properties kafkaProperties, String application,
                                                           String topic, String dlqTopic, String consumerGroup,
                                                           String stateFile) {
                    DistributionLifecycleStateStore store =
                            createStateStore(DatabaseConfiguration.fromConfigurator().getDatabase());
                    DistributionLifecycleTracker tracker = mock(DistributionLifecycleTracker.class);
                    when(tracker.getStateStore()).thenReturn(store);
                    when(tracker.isRunning()).thenReturn(true);
                    return tracker;
                }
            };
            Node graphNode = NodeFactory.createURI(graph);
            DatasetGraph base = DatasetGraphFactory.createTxnMem();
            base.add(graphNode, NodeFactory.createURI("http://example.org/s"), NodeFactory.createURI("http://example.org/p"),
                     NodeFactory.createLiteralString("o"));
            module.configured(null, dapRegistry, null);

            // then - before the tracker has published any state the distribution graph is hidden
            assertEquals(List.of("/knowledge"), List.copyOf(module.filteredDataAccessPoints()));
            assertFalse(Files.exists(stateFile));
            assertTrue(visibleGraph(abac, base, graphNode).isEmpty(),
                       "Graph should be hidden until the tracker has published its state");

            // when - Graph's startup opens the store and catches up
            module.serverBeforeStarting(null);
            module.awaitIngestStateStore();

            // then - the caught-up state is in the JSON file, and the installed filter makes the graph visible
            assertTrue(Files.readString(stateFile).contains("\"" + graph + "\":\"Active\""),
                       "State file should record the Active distribution");
            assertFalse(visibleGraph(abac, base, graphNode).isEmpty(),
                        "Graph should be visible once the tracker publishes its distribution as Active");

            // and - failing to publish the state file makes Graph unready, and recovering makes it ready again
            DistributionLifecycleReadiness readiness = DistributionLifecycleReadiness.getInstance();
            assertTrue(readiness.snapshot().ready());
            var publication = module.stateFilePublicationListener(stateFile.toString());
            publication.failed(new UncheckedIOException(new IOException("disk full")));
            assertFalse(readiness.snapshot().ready(), "Graph must not report ready while its state can't be published");
            assertTrue(readiness.snapshot().reason().contains("disk full"));
            publication.recovered();
            assertTrue(readiness.snapshot().ready(), "Graph should report ready once publishing recovers");
        } finally {
            if (module != null) {
                module.serverStopped(null);
            }
            try (Stream<Path> paths = Files.walk(directory)) {
                paths.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
            }
        }
    }

    private static Graph visibleGraph(DatasetGraphABAC abac, DatasetGraph base, Node graph) {
        return abac.getFilterProvider().filterDataset(base, null, null, mock(CxtABAC.class)).getGraph(graph);
    }

    @Test
    void connectionProperties_extractsOnlySecurityAndTlsProperties() {
        // given
        Properties props = new Properties();
        props.setProperty("security.protocol", "SASL_SSL");
        props.setProperty("sasl.mechanism", "PLAIN");
        props.setProperty("ssl.truststore.location", "/etc/kafka/truststore.jks");
        props.setProperty("group.id", "connector-group");
        props.setProperty("max.poll.records", "1000");
        props.setProperty("bootstrap.servers", "localhost:9092");
        props.setProperty("key.deserializer", "org.apache.kafka.common.serialization.BytesDeserializer");
        KConnectorDesc connector =
                new KConnectorDesc(List.of("data-topic"), "localhost:9092", "/ds", null, true, false, null, props);

        // when
        Properties connection = FMod_DistributionLifecycle.connectionProperties(connector);

        // then
        assertEquals(3, connection.size(), "Only the security/TLS properties should be retained");
        assertEquals("SASL_SSL", connection.getProperty("security.protocol"));
        assertEquals("PLAIN", connection.getProperty("sasl.mechanism"));
        assertEquals("/etc/kafka/truststore.jks", connection.getProperty("ssl.truststore.location"));
        assertFalse(connection.containsKey("group.id"), "Consumer group must not be inherited");
        assertFalse(connection.containsKey("max.poll.records"), "Connector tuning must not be inherited");
        assertFalse(connection.containsKey("key.deserializer"), "Connector deserializers must not be inherited");
    }

    @Test
    void disabledByDefault_registersNoTracker() {
        // given
        Configurator.setSingleSource(new PropertiesSource(new Properties()));
        FusekiServer server = FusekiServer.create().port(0).add("/ds", DatasetGraphFactory.createTxnMem()).build();
        server.start();
        FMod_DistributionLifecycle module = new FMod_DistributionLifecycle();
        try {
            // when
            module.serverBeforeStarting(server);

            // then
            assertFalse(module.isRunning(), "No tracker should be started when the feature is disabled");
        } finally {
            module.serverStopped(server);
            server.stop();
        }
    }

    @Test
    void routeToNamedGraphsDisabled_registersNoTracker_evenWhenLifecycleIsEnabled() {
        // given
        Properties properties = new Properties();
        properties.setProperty(DISTRIBUTION_LIFECYCLE_ENABLED, "true");
        Configurator.setSingleSource(new PropertiesSource(properties));
        FusekiServer server = FusekiServer.create().port(0).add("/ds", DatasetGraphFactory.createTxnMem()).build();
        server.start();
        FMod_DistributionLifecycle module = new FMod_DistributionLifecycle();
        try {
            // when
            module.serverBeforeStarting(server);

            // then
            assertFalse(module.isRunning(),
                        "No tracker should be started when named-graph routing is disabled");
        } finally {
            module.serverStopped(server);
            server.stop();
        }
    }

    private static KConnectorDesc connectorWithBootstrap(String bootstrapServers) {
        return new KConnectorDesc(List.of("data-topic"), bootstrapServers, "/ds", null, true, false, null,
                                  new Properties());
    }

    @Test
    void selectBootstrapServers_explicitValueWins() {
        // given
        Collection<KConnectorDesc> connectors = List.of(connectorWithBootstrap("connector-host:9092"));

        // when
        String selected = FMod_DistributionLifecycle.selectBootstrapServers(connectors, "explicit-host:9092");

        // then
        assertEquals("explicit-host:9092", selected);
    }

    @Test
    void selectBootstrapServers_singleConnectorClusterIsUsed() {
        // given
        Collection<KConnectorDesc> connectors =
                List.of(connectorWithBootstrap("shared-host:9092"), connectorWithBootstrap("shared-host:9092"));

        // when
        String selected = FMod_DistributionLifecycle.selectBootstrapServers(connectors, null);

        // then
        assertEquals("shared-host:9092", selected);
    }

    @Test
    void selectBootstrapServers_multipleClustersIsAmbiguousAndRefused() {
        // given
        Collection<KConnectorDesc> connectors =
                List.of(connectorWithBootstrap("host-a:9092"), connectorWithBootstrap("host-b:9092"));

        // when
        String selected = FMod_DistributionLifecycle.selectBootstrapServers(connectors, null);

        // then
        assertNull(selected, "Bootstrap servers must not be guessed when connectors target different clusters");
    }

    @Test
    void selectBootstrapServers_noConnectorsYieldsNull() {
        // given, when, then
        assertNull(FMod_DistributionLifecycle.selectBootstrapServers(List.of(), null));
    }

    @Test
    void applicationId_defaultsToSmartCacheGraph_andIsConfigurable() {
        // given
        Configurator.setSingleSource(new PropertiesSource(new Properties()));
        // when, then
        assertEquals(FMod_DistributionLifecycle.DEFAULT_APP_ID, FMod_DistributionLifecycle.applicationId(),
                     "Application id should default to the shared default");

        // given
        Properties properties = new Properties();
        properties.setProperty(FMod_DistributionLifecycle.DISTRIBUTION_LIFECYCLE_APP_ID, "custom-app");
        Configurator.setSingleSource(new PropertiesSource(properties));
        // when, then
        assertEquals("custom-app", FMod_DistributionLifecycle.applicationId(),
                     "Application id should be configurable");
    }

    @Test
    void consumerGroup_defaultsFromApplicationId_andIsConfigurable() {
        // given
        Configurator.setSingleSource(new PropertiesSource(new Properties()));

        // when, then
        assertEquals(FMod_DistributionLifecycle.DEFAULT_CONSUMER_GROUP + "-" +
                     FMod_DistributionLifecycle.DEFAULT_APP_ID,
                     FMod_DistributionLifecycle.consumerGroup(),
                     "Consumer group should default from the application id");

        // given
        Properties properties = new Properties();
        properties.setProperty(FMod_DistributionLifecycle.DISTRIBUTION_LIFECYCLE_APP_ID, "custom-app");
        Configurator.setSingleSource(new PropertiesSource(properties));

        // when, then
        assertEquals(FMod_DistributionLifecycle.DEFAULT_CONSUMER_GROUP + "-custom-app",
                     FMod_DistributionLifecycle.consumerGroup(),
                     "Consumer group should incorporate the configured application id");

        // given
        properties = new Properties();
        properties.setProperty(FMod_DistributionLifecycle.DISTRIBUTION_LIFECYCLE_APP_ID, "custom-app");
        properties.setProperty(FMod_DistributionLifecycle.DISTRIBUTION_LIFECYCLE_CONSUMER_GROUP, "explicit-group");
        Configurator.setSingleSource(new PropertiesSource(properties));

        // when, then
        assertEquals("explicit-group", FMod_DistributionLifecycle.consumerGroup(),
                     "Explicit consumer group should override the derived default");
    }

    @Test
    void listenerThreads_defaultsAndIsConfigurable() {
        // given
        Configurator.setSingleSource(new PropertiesSource(new Properties()));

        // when, then
        assertEquals(FMod_DistributionLifecycle.DEFAULT_LISTENER_THREADS,
                     FMod_DistributionLifecycle.listenerThreads(),
                     "Listener threads must default to four so that a slow deletion cannot block other listeners");
        assertEquals(4, FMod_DistributionLifecycle.listenerThreads(), "The default listener thread count must be four");

        // given
        final Properties properties = new Properties();
        properties.setProperty(DISTRIBUTION_LIFECYCLE_LISTENER_THREADS, "8");
        Configurator.setSingleSource(new PropertiesSource(properties));

        // when, then
        assertEquals(8, FMod_DistributionLifecycle.listenerThreads(), "Listener threads should be configurable");
    }

    @Test
    void listenerThreads_invalidValuesFallBackToTheDefault() {
        // given
        for (final String invalid : List.of("0", "-1", "not-a-number")) {
            final Properties properties = new Properties();
            properties.setProperty(DISTRIBUTION_LIFECYCLE_LISTENER_THREADS, invalid);
            Configurator.setSingleSource(new PropertiesSource(properties));

            // when, then
            assertEquals(FMod_DistributionLifecycle.DEFAULT_LISTENER_THREADS,
                         FMod_DistributionLifecycle.listenerThreads(),
                         "Listener threads should fall back to the default for value " + invalid);
        }
    }

    @Test
    void stateFilePath_defaultsAndIsConfigurable() {
        // given
        Configurator.setSingleSource(new PropertiesSource(new Properties()));

        // when, then
        assertEquals(FMod_DistributionLifecycle.DEFAULT_STATE_FILE, FMod_DistributionLifecycle.stateFilePath(),
                     "State file should default to the shared default");

        // given
        Properties properties = new Properties();
        properties.setProperty(DISTRIBUTION_LIFECYCLE_STATE_FILE, "/tmp/custom.state");
        Configurator.setSingleSource(new PropertiesSource(properties));

        // when, then
        assertEquals("/tmp/custom.state", FMod_DistributionLifecycle.stateFilePath(),
                     "State file should be configurable");
    }
}
