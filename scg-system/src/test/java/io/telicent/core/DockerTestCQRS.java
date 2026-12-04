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
import io.telicent.LibTestsSCG;
import io.telicent.smart.cache.configuration.Configurator;
import io.telicent.smart.cache.configuration.sources.PropertiesSource;
import io.telicent.smart.cache.distribution.lifecycle.DistributionLifecycleState;
import io.telicent.smart.cache.distribution.lifecycle.config.DistributionLifecycleConfiguration;
import io.telicent.smart.cache.distribution.lifecycle.store.DistributionLifecycleStateStore;
import io.telicent.smart.cache.distribution.lifecycle.tracker.DistributionLifecycleTracker;
import io.telicent.smart.cache.distribution.lifecycle.tracker.DistributionLifecycleTrackerRegistry;
import io.telicent.smart.cache.sources.TelicentHeaders;
import io.telicent.smart.cache.sources.kafka.BasicKafkaTestCluster;
import io.telicent.smart.cache.sources.kafka.KafkaTestCluster;
import io.telicent.smart.cache.sources.kafka.config.KafkaConfiguration;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.apache.jena.atlas.lib.FileOps;
import org.apache.jena.atlas.web.HttpException;
import io.telicent.core.runtime.GraphServer;
import org.apache.jena.fuseki.system.FusekiLogging;
import org.apache.jena.sparql.exec.RowSet;
import org.apache.jena.sparql.exec.RowSetOps;
import org.apache.jena.sparql.exec.RowSetRewindable;
import org.apache.jena.sparql.exec.http.QueryExecHTTPBuilder;
import org.apache.jena.sparql.exec.http.UpdateExecHTTPBuilder;
import org.apache.jena.web.HttpSC;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class DockerTestCQRS {

    private static final Logger LOGGER = LoggerFactory.getLogger(DockerTestCQRS.class);
    protected static final String DISTRO_1 = "https://example.org/distributions/1";
    protected static final String DISTRO_2 = "https://example.org/distributions/2";
    protected static final String NAMED_GRAPHS_QUERY = "SELECT * WHERE { GRAPH ?g { ?s ?p ?o }}";

    private HttpClient httpClient;

    protected static final String DIR = "target/databases";
    private static final String QUERY = "SELECT * {?s ?p ?o}";
    private static final String QUERY_ALL = """
            SELECT * WHERE {
              { ?s ?p ?o }
              UNION
              { GRAPH ?g { ?s ?p ?o } }
            }
            """;
    private static final String FIND_NAME_QUERY = """
            SELECT ?name
            WHERE {
              { ?s <https://example.org/name> ?name }
              UNION
              { GRAPH ?g { ?s <https://example.org/name> ?name } }
            }
            """;
    public static final String DATASET_NAME = "ds";
    public static final String USER_1 = "u1";
    public static final String USER_2 = "u2";
    public static final String QUERY_ENDPOINT = "/query";
    public static final String UPDATE_ENDPOINT = "/update";
    public static final String SCG_CQRS_CONFIG = "config-cqrs.ttl";
    public static final String ADMIN = "admin";
    public static final Duration DEFAULT_POLL_DELAY = Duration.ofSeconds(2);
    private static final AtomicInteger CONSUMER_ID = new AtomicInteger(0);
    public static final String DELETE_INSERT_WHERE = """
            DELETE {
              ?s <https://example.org/name> "John Smith" .
            }
            INSERT {
              ?s <https://example.org/name> "Johnathon Frederick Smith" .
            }
            WHERE
            {
              ?s <https://example.org/name> "John Smith" .
            }
            """;
    public static final String INSERT_JOHN_SMITH = """
            INSERT DATA {
              <https://example.org/subject> <https://example.org/name> "John Smith" .
            }
            """;
    public static final String EMPLOYEE = "employee";
    public static final String INSERT_GENERIC_TRIPLE = """
            INSERT DATA {
              <https://example.org/s> <https://example.org/p> <https://example.org/o> .
            }
            """;
    public static final String INSERT_USER_1_TRIPLE = """
            INSERT DATA {
              <https://example.org/s> <https://example.org/p> "u1" .
            }
            """;
    public static final String INSERT_USER_2_TRIPLE = """
            INSERT DATA {
              <https://example.org/s> <https://example.org/p> "u2" .
            }
            """;
    public static final String CONTRACTOR = "contractor";
    protected static KafkaTestCluster KAFKA;

    protected GraphServer server;

    @BeforeAll
    protected static void setupFuseki() throws Exception {
        FileOps.ensureDir(DIR);
        FileOps.clearAll(DIR);
        FusekiLogging.setLogging();
        LibTestsSCG.setupAuthentication();
        LibTestsSCG.disableInitialCompaction();
    }

    @AfterAll
    protected static void teardownKafka() {
        if (KAFKA != null) {
            KAFKA.teardown();
        }
    }

    @BeforeEach
    protected void setup() {
        if (KAFKA == null) {
            // First test starts the Kafka cluster
            KAFKA = new BasicKafkaTestCluster();
            KAFKA.setup();
        } else {
            // Subsequent tests merely resets our test topic
            KAFKA.resetTestTopic();
        }
        System.setProperty(KafkaConfiguration.CONSUMER_GROUP, "cqrs-consumer-" + CONSUMER_ID.incrementAndGet());
        System.setProperty(KafkaConfiguration.BOOTSTRAP_SERVERS, KAFKA.getBootstrapServers());

        this.httpClient = HttpClient.newHttpClient();
    }

    @AfterEach
    protected void teardown() {
        // Stop the GraphLog server (if any) after each test
        if (server != null) {
            server.stop();
            server = null;
        }
        System.clearProperty(KafkaConfiguration.BOOTSTRAP_SERVERS);
        System.clearProperty(KafkaConfiguration.CONSUMER_GROUP);
        this.httpClient.close();

        // Reset distribution lifecycle tracker and remove any configuration sources that are configuring Route to Named
        // Graphs/Distribution Lifecycle features as otherwise we can get test isolation issues
        DistributionLifecycleTrackerRegistry.reset();
        Configurator.activeSources()
                    .removeIf(s -> !StringUtils.isAllBlank(
                            s.get(DistributionLifecycleConfiguration.DISTRIBUTION_LIFECYCLE_ENABLED),
                            s.get(DistributionLifecycleService.ROUTE_TO_NAMED_GRAPHS)));
    }

    private String url(String x) {
        return server.datasetURL(DATASET_NAME) + x;
    }

    private void executeSparqlUpdate(String token, String update, String securityLabel) {
        executeSparqlUpdate(token, update, securityLabel, null);
    }

    private void executeSparqlUpdate(String token, String update, String securityLabel, String distributionId) {
        Map<String, String> headers = new LinkedHashMap<>();
        if (token != null) {
            headers.put(LibTestsSCG.tokenHeader(), LibTestsSCG.tokenHeaderValue(token));
        }
        if (StringUtils.isNotBlank(securityLabel)) {
            headers.put(TelicentHeaders.SECURITY_LABEL, securityLabel);
        }
        if (StringUtils.isNotBlank(distributionId)) {
            headers.put(TelicentHeaders.DISTRIBUTION_ID, distributionId);
        }
        UpdateExecHTTPBuilder.create()
                             .endpoint(url(UPDATE_ENDPOINT))
                             .update(update)
                             .httpHeaders(headers)
                             .execute();
    }

    /**
     * Verifies data is visible
     *
     * @param url      Query URL
     * @param query    Query to run
     * @param token    Authentication token to use
     * @param expected Number of expected results
     * @return Results
     */
    private RowSetRewindable verifyDataVisible(String url, String query, String token, int expected) {
        return verifyDataVisible(url, query, token, DEFAULT_POLL_DELAY, expected);
    }

    /**
     * Verifies data is visible
     * <p>
     * Since CQRS updates have a delay in being applied as they are first written to Kafka, and then must be read and
     * applied by the Kafka Connector, we use {@link Awaitility} to potentially run the query multiple times until we
     * receive the expected number of results.
     * </p>
     *
     * @param url       Query URL
     * @param query     Query to run
     * @param token     Authentication token to use
     * @param pollDelay Initial poll delay, where this method is being called several times subsequent calls may wish to
     *                  supply a different delay as if a previous call to this method has succeeded the test can assume
     *                  that the CQRS update has been applied.
     * @param expected  Number of expected results
     * @return Results
     */
    private RowSetRewindable verifyDataVisible(String url, String query, String token, Duration pollDelay,
                                               int expected) {
        return Awaitility.await()
                         .pollDelay(pollDelay)
                         .pollInterval(Duration.ofSeconds(1))
                         .atMost(Duration.ofSeconds(10))
                         .until(() -> {
                             RowSet rs = QueryExecHTTPBuilder.service(url)
                                                             .query(query)
                                                             .httpHeader(LibTestsSCG.tokenHeader(),
                                                                         LibTestsSCG.tokenHeaderValue(token))
                                                             .select();
                             RowSetRewindable rewindable = rs.rewindable();
                             LOGGER.info("{} Got {} results ({} expected)",
                                         rewindable.size() == expected ? "GOOD" : "BAD", rewindable.size(), expected);
                             if (rewindable.size() != expected) {
                                 RowSetOps.out(rewindable);
                             }
                             return rewindable;
                         }, rw -> rw.size() == expected);

    }

    /**
     * Verifies that no data is visible, runs the generic {@link #QUERY} that selects everything against the query
     * endpoint and verifies that the number of results returned is zero for the given user
     *
     * @param user User to run the query as
     */
    private void verifyNothingVisible(String user) {
        verifyNothingVisible(user, DEFAULT_POLL_DELAY);
    }

    /**
     * Verifies that no data is visible, runs the generic {@link #QUERY} that selects everything against the query
     * endpoint and verifies that the number of results returned is zero for the given user
     *
     * @param pollDelay Initial poll delay, where this method is being called several times subsequent calls may wish to
     *                  supply a different delay as if a previous call to this method has succeeded the test can assume
     *                  that the CQRS update has been applied.
     * @param user      User to run the query as
     */
    private void verifyNothingVisible(String user, Duration pollDelay) {
        String token = LibTestsSCG.tokenForUser(user, DATASET_NAME);
        verifyDataVisible(url(QUERY_ENDPOINT), QUERY, token, pollDelay, 0);
    }

    @Test
    public void givenEmptyDataset_whenInsertingDataViaCqrs_thenDataInserted_andNotVisibleToUsersWithWrongAttributes() {
        // Given
        server = launchServer(SCG_CQRS_CONFIG);
        String token = LibTestsSCG.tokenForUser(USER_1, DATASET_NAME);

        // When
        executeSparqlUpdate(token, INSERT_GENERIC_TRIPLE, EMPLOYEE);

        // Then
        verifyDataVisible(url(QUERY_ENDPOINT), QUERY, token, 1);

        // And
        verifyNothingVisible(USER_2, Duration.ZERO);
    }

    @Test
    public void givenPopulatedData_whenPerformingDeleteInsertWhereViaCqrsByUserWhoCantSeeData_thenDataNotModified() {
        // Given
        server = launchServer(SCG_CQRS_CONFIG);
        String u1 = LibTestsSCG.tokenForUser(USER_1, DATASET_NAME);
        String u2 = LibTestsSCG.tokenForUser(USER_2, DATASET_NAME);
        executeSparqlUpdate(u1, INSERT_JOHN_SMITH, EMPLOYEE);
        verifyDataVisible(url(QUERY_ENDPOINT), FIND_NAME_QUERY, u1, 1);
        verifyNothingVisible(USER_2, Duration.ZERO);

        // When
        executeSparqlUpdate(u2, DELETE_INSERT_WHERE, EMPLOYEE);

        // Then
        RowSetRewindable results = verifyDataVisible(url(QUERY_ENDPOINT), FIND_NAME_QUERY, u1, 1);
        Assertions.assertEquals("John Smith", results.next().get("name").getLiteralLexicalForm());
    }

    @Test
    public void givenPopulatedData_whenPerformingDeleteInsertWhereViaCqrs_thenDataModified_andNotVisibleToUsersWithWrongAttributes() {
        // Given
        server = launchServer(SCG_CQRS_CONFIG);
        String token = LibTestsSCG.tokenForUser(USER_1, DATASET_NAME);
        executeSparqlUpdate(token, INSERT_JOHN_SMITH, EMPLOYEE);
        verifyDataVisible(url(QUERY_ENDPOINT), FIND_NAME_QUERY, token, 1);

        // When
        executeSparqlUpdate(token, DELETE_INSERT_WHERE, EMPLOYEE);

        // Then
        RowSetRewindable results = verifyDataVisible(url(QUERY_ENDPOINT), QUERY, token, 1);
        Assertions.assertEquals("Johnathon Frederick Smith", results.next().get("o").getLiteralLexicalForm());

        // And
        verifyNothingVisible(USER_2, Duration.ZERO);
    }

    @Test
    public void givenEmptyDataset_whenMultipleUsersInsertViaCqrsWithDifferentLabels_thenDataInserted() {
        // Given
        server = launchServer(SCG_CQRS_CONFIG);
        String u1 = LibTestsSCG.tokenForUser(USER_1, DATASET_NAME);
        String u2 = LibTestsSCG.tokenForUser(USER_2, DATASET_NAME);
        String admin = LibTestsSCG.tokenForUser(ADMIN, DATASET_NAME);

        // When
        executeSparqlUpdate(u1, INSERT_USER_1_TRIPLE, EMPLOYEE);
        executeSparqlUpdate(u2, INSERT_USER_2_TRIPLE, CONTRACTOR);

        // Then
        verifyDataVisible(url(QUERY_ENDPOINT), QUERY, u1, 1);
        verifyDataVisible(url(QUERY_ENDPOINT), QUERY, u2, Duration.ZERO, 1);
        verifyDataVisible(url(QUERY_ENDPOINT), QUERY, admin, Duration.ZERO, 2);
    }

    @Test
    public void givenEmptyDataset_whenMultipleUsersInsertSameDataWithDifferentLabelsViaCqrs_thenDataLabelIsFromLastUpdate() {
        // Given
        server = launchServer(SCG_CQRS_CONFIG);
        String u1 = LibTestsSCG.tokenForUser(USER_1, DATASET_NAME);
        String u2 = LibTestsSCG.tokenForUser(USER_2, DATASET_NAME);
        String admin = LibTestsSCG.tokenForUser(ADMIN, DATASET_NAME);

        // When
        executeSparqlUpdate(u1, INSERT_GENERIC_TRIPLE, EMPLOYEE);
        executeSparqlUpdate(u2, INSERT_GENERIC_TRIPLE, CONTRACTOR);

        // Then
        verifyNothingVisible(USER_1);
        verifyDataVisible(url(QUERY_ENDPOINT), QUERY, u2, Duration.ZERO, 1);
        verifyDataVisible(url(QUERY_ENDPOINT), QUERY, admin, Duration.ZERO, 1);
    }

    @Test
    public void givenPopulatedData_whenPerformingDropAll_thenOnlyVisibleDataDropped() {
        // Given
        server = launchServer(SCG_CQRS_CONFIG);
        String u1 = LibTestsSCG.tokenForUser(USER_1, DATASET_NAME);
        String u2 = LibTestsSCG.tokenForUser(USER_2, DATASET_NAME);
        String admin = LibTestsSCG.tokenForUser(ADMIN, DATASET_NAME);
        executeSparqlUpdate(u1, INSERT_USER_1_TRIPLE, EMPLOYEE);
        executeSparqlUpdate(u2, INSERT_USER_2_TRIPLE, CONTRACTOR);
        verifyDataVisible(url(QUERY_ENDPOINT), QUERY, admin, 2);

        // When
        executeSparqlUpdate(u2, "DROP ALL", EMPLOYEE);

        // Then
        verifyDataVisible(url(QUERY_ENDPOINT), QUERY, u1, 1);
        verifyNothingVisible(USER_2, Duration.ZERO);
        verifyDataVisible(url(QUERY_ENDPOINT), QUERY, admin, Duration.ZERO, 1);
    }

    @Test
    public void givenPopulatedData_whenPerformingDropAllByUserWhoCanSeeAllData_thenAllDataDropped() {
        // Given
        server = launchServer(SCG_CQRS_CONFIG);
        String u1 = LibTestsSCG.tokenForUser(USER_1, DATASET_NAME);
        String u2 = LibTestsSCG.tokenForUser(USER_2, DATASET_NAME);
        String admin = LibTestsSCG.tokenForUser(ADMIN, DATASET_NAME);
        executeSparqlUpdate(u1, INSERT_USER_1_TRIPLE, EMPLOYEE);
        executeSparqlUpdate(u2, INSERT_USER_2_TRIPLE, CONTRACTOR);
        verifyDataVisible(url(QUERY_ENDPOINT), QUERY, admin, 2);

        // When
        executeSparqlUpdate(admin, "DROP ALL", EMPLOYEE);

        // Then
        verifyNothingVisible(USER_1);
        verifyNothingVisible(USER_2, Duration.ZERO);
        verifyNothingVisible(ADMIN, Duration.ZERO);
    }

    @Test
    public void givenEmptyDataset_whenUsingNamedGraphRoutingMode_thenUpdatesRequireDistributionId() {
        // Given
        Properties properties = new Properties();
        properties.put(DistributionLifecycleService.ROUTE_TO_NAMED_GRAPHS, true);
        Configurator.addSource(new PropertiesSource(properties));
        server = launchServer(SCG_CQRS_CONFIG);
        String u1 = LibTestsSCG.tokenForUser(USER_1, DATASET_NAME);

        // When and Then
        HttpException exception = Assertions.assertThrows(HttpException.class,
                                                          () -> executeSparqlUpdate(u1, INSERT_GENERIC_TRIPLE,
                                                                                    EMPLOYEE));
        Assertions.assertTrue(Strings.CI.contains(exception.getResponse(), TelicentHeaders.DISTRIBUTION_ID));
        verifyNothingVisible(USER_1);
    }

    @Test
    public void givenEmptyDataset_whenUsingNamedGraphRoutingModeAndDistributionLifecycle_thenUpdatesRequireDistributionIdToBeInKnownGoodState() {
        // Given
        Properties properties = new Properties();
        properties.put(DistributionLifecycleService.ROUTE_TO_NAMED_GRAPHS, true);
        properties.put(DistributionLifecycleConfiguration.DISTRIBUTION_LIFECYCLE_ENABLED, true);
        Configurator.addSource(new PropertiesSource(properties));
        server = launchServer(SCG_CQRS_CONFIG);
        String u1 = LibTestsSCG.tokenForUser(USER_1, DATASET_NAME);

        // When and Then
        HttpException exception = Assertions.assertThrows(HttpException.class,
                                                          () -> executeSparqlUpdate(u1, INSERT_GENERIC_TRIPLE,
                                                                                    EMPLOYEE, DISTRO_1));
        Assertions.assertTrue(Strings.CI.contains(exception.getResponse(), "unable to determine state"));
        verifyNothingVisible(USER_1);
    }

    @Test
    public void givenEmptyDataset_whenUsingNamedGraphRoutingModeAndDistributionLifecycle_thenUpdatesRequireDistributionLifecycleTrackerToBeRunning() {
        // Given
        Properties properties = new Properties();
        properties.put(DistributionLifecycleService.ROUTE_TO_NAMED_GRAPHS, true);
        properties.put(DistributionLifecycleConfiguration.DISTRIBUTION_LIFECYCLE_ENABLED, true);
        mockDistributionLifecycleTracker(null, false);
        Configurator.addSource(new PropertiesSource(properties));
        server = launchServer(SCG_CQRS_CONFIG);
        Assertions.assertFalse(DistributionLifecycleReadiness.getInstance().snapshot().ready(),
                               "An unavailable lifecycle tracker must leave the HTTP server running but unready");
        String u1 = LibTestsSCG.tokenForUser(USER_1, DATASET_NAME);

        // When and Then
        HttpException exception = Assertions.assertThrows(HttpException.class,
                                                          () -> executeSparqlUpdate(u1, INSERT_GENERIC_TRIPLE,
                                                                                    EMPLOYEE, DISTRO_1));
        Assertions.assertTrue(Strings.CI.contains(exception.getResponse(), "unable to determine state"));
        verifyNothingVisible(USER_1);
    }

    @Test
    public void givenEmptyDataset_whenUsingNamedGraphRoutingMode_thenUpdatesRoutedByDistributionId() {
        // Given
        Properties properties = new Properties();
        properties.put(DistributionLifecycleService.ROUTE_TO_NAMED_GRAPHS, true);
        Configurator.addSource(new PropertiesSource(properties));
        server = launchServer(SCG_CQRS_CONFIG);
        String u1 = LibTestsSCG.tokenForUser(USER_1, DATASET_NAME);

        // When
        executeSparqlUpdate(u1, INSERT_GENERIC_TRIPLE, EMPLOYEE, DISTRO_1);

        // Then
        verifyDataVisible(url(QUERY_ENDPOINT), NAMED_GRAPHS_QUERY, u1, 1);
    }

    private GraphServer launchServer(String configFile) {
        if (!DistributionLifecycleConfiguration.isEnabled()) {
            return io.telicent.TestSmartCacheGraphIntegration.launchServer(configFile);
        }
        // CQRS request validation reads the registry fixture. The asynchronous ingest path must receive the same
        // tracker/store, rather than trying to start a separate tracker against a lifecycle topic this test doesn't own.
        DistributionLifecycleTracker fixture = DistributionLifecycleTrackerRegistry.getInstance();
        DistributionLifecycleService lifecycle = new DistributionLifecycleService() {
            @Override
            DistributionLifecycleTracker createTracker(GraphServer server, String bootstrap, Properties properties,
                    String app, String topic, String dlq, String group, String stateFile) {
                if (fixture == null) {
                    throw new IllegalStateException("No lifecycle tracker supplied by the CQRS test fixture");
                }
                // The real factory only returns after a tracker has caught up with a usable state store.
                // An unavailable fixture must fail creation rather than publish a null store as ready.
                if (!fixture.isRunning() || fixture.getStateStore() == null) {
                    throw new IllegalStateException("CQRS test lifecycle tracker has no usable state");
                }
                return fixture;
            }
        };
        var modules = SmartCacheGraph.modules().stream().map(module -> {
            if (module instanceof GraphIngestionService) {
                return new GraphIngestionService(lifecycle);
            }
            if (module instanceof DistributionLifecycleService) {
                return lifecycle;
            }
            return module;
        }).toList();
        return io.telicent.TestSmartCacheGraphIntegration.launchServer(configFile,
                modules);
    }

    private static void mockDistributionLifecycleTracker(DistributionLifecycleStateStore stateStore,
                                                         boolean isRunning) {
        DistributionLifecycleTracker tracker = mock(DistributionLifecycleTracker.class);
        when(tracker.isRunning()).thenReturn(isRunning);
        when(tracker.getStateStore()).thenReturn(stateStore);
        DistributionLifecycleTrackerRegistry.setInstance(tracker);
    }

    private static DistributionLifecycleStateStore mockStateStore(DistributionLifecycleState state) {
        DistributionLifecycleStateStore stateStore = mock(DistributionLifecycleStateStore.class);
        when(stateStore.getLifecycleState(any())).thenReturn(state);
        return stateStore;
    }

    @Test
    public void givenEmptyDataset_whenUsingNamedGraphRoutingModeAndDistributionLifecycle_thenUpdatesRoutedByDistributionIdForValidDistribution() {
        // Given
        Properties properties = new Properties();
        properties.put(DistributionLifecycleService.ROUTE_TO_NAMED_GRAPHS, true);
        properties.put(DistributionLifecycleConfiguration.DISTRIBUTION_LIFECYCLE_ENABLED, true);
        Configurator.addSource(new PropertiesSource(properties));
        DistributionLifecycleStateStore stateStore = mockStateStore(DistributionLifecycleState.Active);
        mockDistributionLifecycleTracker(stateStore, true);
        server = launchServer(SCG_CQRS_CONFIG);
        String u1 = LibTestsSCG.tokenForUser(USER_1, DATASET_NAME);

        // When
        executeSparqlUpdate(u1, INSERT_GENERIC_TRIPLE, EMPLOYEE, DISTRO_1);
        executeSparqlUpdate(u1, INSERT_GENERIC_TRIPLE, EMPLOYEE, DISTRO_2);

        // Then
        verifyDataVisible(url(QUERY_ENDPOINT), NAMED_GRAPHS_QUERY, u1, 2);
    }

    @Test
    public void givenEmptyDataset_whenUsingNamedGraphRoutingModeAndDistributionLifecycle_thenUpdatesRejectedForDistributionIdInInvalidState() {
        // Given
        Properties properties = new Properties();
        properties.put(DistributionLifecycleService.ROUTE_TO_NAMED_GRAPHS, true);
        properties.put(DistributionLifecycleConfiguration.DISTRIBUTION_LIFECYCLE_ENABLED, true);
        Configurator.addSource(new PropertiesSource(properties));
        DistributionLifecycleStateStore stateStore = mockStateStore(DistributionLifecycleState.Unregistered);
        mockDistributionLifecycleTracker(stateStore, true);
        server = launchServer(SCG_CQRS_CONFIG);
        String u1 = LibTestsSCG.tokenForUser(USER_1, DATASET_NAME);

        // When and Then
        HttpException exception = Assertions.assertThrows(HttpException.class,
                                                          () -> executeSparqlUpdate(u1, INSERT_GENERIC_TRIPLE,
                                                                                    EMPLOYEE, DISTRO_1));
        Assertions.assertTrue(Strings.CI.contains(exception.getResponse(), "not acceptable for ingest"));
        verifyNothingVisible(USER_1);
    }

    @Test
    public void givenPopulatedData_whenPerformingDeleteInsertWhereViaCqrsUsingNamedGraphRoutingAndDistributionLifecycle_thenDataModified() {
        // Given
        Properties properties = new Properties();
        properties.put(DistributionLifecycleService.ROUTE_TO_NAMED_GRAPHS, true);
        properties.put(DistributionLifecycleConfiguration.DISTRIBUTION_LIFECYCLE_ENABLED, true);
        Configurator.addSource(new PropertiesSource(properties));
        DistributionLifecycleStateStore stateStore = mockStateStore(DistributionLifecycleState.Active);
        mockDistributionLifecycleTracker(stateStore, true);
        server = launchServer(SCG_CQRS_CONFIG);
        String token = LibTestsSCG.tokenForUser(USER_1, DATASET_NAME);
        executeSparqlUpdate(token, INSERT_JOHN_SMITH, EMPLOYEE, DISTRO_1);
        verifyDataVisible(url(QUERY_ENDPOINT), FIND_NAME_QUERY, token, 1);

        // When
        executeSparqlUpdate(token, DELETE_INSERT_WHERE, EMPLOYEE, DISTRO_1);

        // Then
        RowSetRewindable results = verifyDataVisible(url(QUERY_ENDPOINT), QUERY_ALL, token, 1);
        Assertions.assertEquals("Johnathon Frederick Smith", results.next().get("o").getLiteralLexicalForm());
    }

    @Test
    @SuppressWarnings("unchecked")
    public void givenServer_whenCheckingReadiness_thenKafkaPollThreadsReported() throws IOException,
            InterruptedException {
        // Given
        server = launchServer(SCG_CQRS_CONFIG);

        // When
        final HttpRequest request = HttpRequest.newBuilder()
                                               .uri(URI.create(server.getBaseUri() + "/" + "$/ready"))
                                               .header("Content-type", "application/json")
                                               .GET()
                                               .build();
        final HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

        // Then
        Assertions.assertEquals(HttpSC.OK_200, response.statusCode());
        Assertions.assertFalse(StringUtils.isBlank(response.body()), "Readiness probe response should not be blank");
        Map<String, Object> healthStatus = new ObjectMapper().readValue(response.body(), Map.class);
        Assertions.assertTrue(healthStatus.containsKey("config"));
        Map<String, Object> config = (Map<String, Object>) healthStatus.get("config");
        Assertions.assertTrue((Boolean) healthStatus.get("healthy"));
        Assertions.assertNotNull(config);
        Assertions.assertTrue(config.containsKey("launchedKafkaPollThreads"));
        Assertions.assertTrue(config.containsKey("failedKafkaPollThreads"));
        Assertions.assertTrue(config.containsKey("runningKafkaPollThreads"));
    }
}
