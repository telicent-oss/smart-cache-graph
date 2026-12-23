package io.telicent.explain;

import com.fasterxml.jackson.databind.JsonNode;
import io.telicent.core.auth.UserAuthorization;
import io.telicent.jena.abac.ABAC;
import io.telicent.jena.abac.AE;
import io.telicent.jena.abac.AttributeValueSet;
import io.telicent.jena.abac.Hierarchy;
import io.telicent.jena.abac.core.AttributesStore;
import io.telicent.jena.abac.core.AttributesStoreLocal;
import io.telicent.jena.abac.core.DatasetGraphABAC;
import io.telicent.jena.abac.labels.Label;
import io.telicent.jena.abac.labels.Labels;
import io.telicent.jena.abac.labels.LabelsStore;
import io.telicent.core.FMod_DistributionLifecycle;
import io.telicent.smart.cache.configuration.Configurator;
import io.telicent.smart.cache.configuration.sources.PropertiesSource;
import io.telicent.smart.cache.security.data.plugins.rdf.abac.distribution.RdfAbacDistributionLifecycleFilters;
import org.apache.jena.atlas.iterator.Iter;
import org.apache.jena.graph.Node;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.sparql.core.DatasetGraphFactory;
import org.apache.jena.sparql.core.Quad;
import org.apache.jena.sparql.sse.SSE;
import org.apache.jena.sys.JenaSystem;
import org.apache.jena.system.Txn;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class TestExplainService {

    static {
        JenaSystem.init();
    }

    static final String ITEM = "http://example/item";
    private static final String DIST = "http://example/dist";

    private final AttributesStoreLocal users = new AttributesStoreLocal();
    private final LabelsStore labels = Labels.createLabelsStoreMem();

    @AfterEach
    public void cleanup() {
        Configurator.reset();
    }

    /**
     * A dataset with its own attribute store, which gives alice {@code clearance=OS, nationality=GBR}
     */
    DatasetGraphABAC dataset(String accessAttributes) {
        this.users.put("alice", attributes("clearance=OS, nationality=GBR"));
        this.users.addHierarchy(Hierarchy.create("clearance", "O", "OS", "S", "TS"));
        return dataset(accessAttributes, this.users);
    }

    DatasetGraphABAC dataset(String accessAttributes, AttributesStore store) {
        return ABAC.authzDataset(DatasetGraphFactory.createTxnMem(), accessAttributes, this.labels,
                                 Label.fromText("!"), store);
    }

    private static AttributeValueSet attributes(String attributes) {
        return AttributeValueSet.of(AE.parseAttrValueList(attributes));
    }

    void add(DatasetGraphABAC dataset, String graph, String object, String label) {
        Quad quad = SSE.parseQuad("(" + graph + " <" + ITEM + "> <http://example/p> " + object + ")");
        Txn.executeWrite(dataset, () -> {
            dataset.getData().add(quad);
            if (label != null) {
                this.labels.add(quad.isDefaultGraph() ? Quad.create(Quad.defaultGraphIRI, quad.asTriple()) : quad,
                                Label.fromText(label));
            }
        });
    }

    /**
     * Stands in for Graph's authorization policies: not evaluated without roles and permissions, otherwise allowed
     * with the {@code USER} role and {@code api.ds.read} permission
     */
    static final ExplainService.DatasetAuthorizer AUTHORIZER = new ExplainService.DatasetAuthorizer() {
        @Override
        public UserAuthorization.Decision decide(Collection<String> roles, Collection<String> permissions) {
            if (roles == null || permissions == null) {
                return new UserAuthorization.Decision(UserAuthorization.Outcome.NOT_EVALUATED, List.of());
            }
            return roles.contains("USER") && permissions.contains("api.ds.read") ?
                   new UserAuthorization.Decision(UserAuthorization.Outcome.ALLOWED, List.of()) :
                   new UserAuthorization.Decision(UserAuthorization.Outcome.DENIED,
                                                  List.of("requires permission api.ds.read"));
        }

        @Override
        public String path() {
            return "/ds/query";
        }
    };

    private static JsonNode explain(DatasetGraphABAC dataset, String user, AttributeValueSet attributes) {
        return new ExplainService(dataset, null, null).explain(
                new ExplainRequest(user, List.of(ITEM), attributes), null, AUTHORIZER);
    }

    private static JsonNode item(JsonNode response) {
        assertEquals(1, response.get("items").size());
        return response.get("items").get(0);
    }

    private static void verify(JsonNode item, String verdict, int total, int visible) {
        assertEquals(verdict, item.get("visibility").asText(), item.toPrettyString());
        assertEquals(total, item.at("/triples/total").asInt(), item.toPrettyString());
        assertEquals(visible, item.at("/triples/visible").asInt(), item.toPrettyString());
    }

    private static void verifyReasons(JsonNode item, int denial, String... reasons) {
        List<String> actual = Iter.toList(Iter.map(item.at("/denials/" + denial + "/reasons").iterator(),
                                                   JsonNode::asText));
        assertEquals(List.of(reasons), actual, item.toPrettyString());
    }

    @Test
    public void givenMixedLabels_whenExplaining_thenPartialGroupedByLabelAndMatchesTheUsersView() {
        DatasetGraphABAC dataset = dataset(null);
        add(dataset, "_", "1", "clearance=O");
        add(dataset, "_", "2", "clearance=S");
        add(dataset, "_", "3", "clearance=S");
        add(dataset, "_", "4", "nationality=FRA");

        JsonNode item = item(explain(dataset, "alice", null));

        verify(item, "PARTIAL", 4, 1);
        assertEquals(2, item.get("denials").size());
        DatasetGraph view = ABAC.requestDataset(dataset, this.users.attributes("alice"), this.users);
        long seen = Txn.calculateRead(dataset, () -> Iter.count(view.find(Node.ANY, Node.ANY, Node.ANY, Node.ANY)));
        assertEquals(seen, item.at("/triples/visible").asLong());
    }

    @Test
    public void givenHiddenData_whenExplaining_thenValuesAndPredicatesNotDisclosed() {
        DatasetGraphABAC dataset = dataset(null);
        add(dataset, "_", "'hidden value'", "clearance=S");

        String response = explain(dataset, "alice", null).toString();

        assertFalse(response.contains("hidden value"), response);
        assertFalse(response.contains("http://example/p"), response);
    }

    @Test
    public void givenUnlabelledData_whenExplaining_thenDefaultLabelBlamed() {
        DatasetGraphABAC dataset = dataset(null);
        add(dataset, "_", "1", null);

        JsonNode item = item(explain(dataset, "alice", null));

        verify(item, "HIDDEN", 1, 0);
        assertTrue(item.at("/denials/0/defaultLabel").asBoolean());
        verifyReasons(item, 0, "LABEL_DENIED");
    }

    @Test
    public void givenMalformedLabel_whenExplaining_thenReported() {
        DatasetGraphABAC dataset = dataset(null);
        add(dataset, "_", "1", "clearance=&&");

        JsonNode item = item(explain(dataset, "alice", null));

        verify(item, "HIDDEN", 1, 0);
        verifyReasons(item, 0, "LABEL_INVALID");
    }

    @Test
    public void givenMalformedLabelBesideVisibleData_whenExplaining_thenUnevaluableCounted() {
        DatasetGraphABAC dataset = dataset(null);
        add(dataset, "_", "1", "clearance=O");
        add(dataset, "_", "2", "clearance=&&");

        JsonNode item = item(explain(dataset, "alice", null));

        // Filtering throws, so the user's queries fail rather than return the visible triple. Without an account lookup
        // the dataset checks aren't made, so that overrides FAILED here, see TestExplainMatchesRequests for FAILED
        verify(item, "PARTIAL", 2, 1);
        assertEquals("NOT_DETERMINED", item.get("access").asText(), item.toPrettyString());
        assertEquals(1, item.at("/triples/unevaluable").asInt());
        verifyReasons(item, 0, "LABEL_INVALID");
    }

    @Test
    public void givenRequest_whenExplaining_thenEvaluationTimeAndBasisReported() {
        DatasetGraphABAC dataset = dataset(null);
        add(dataset, "_", "1", "clearance=O");
        Instant now = Instant.parse("2026-12-18T10:15:30Z");

        JsonNode response = new ExplainService(dataset, null, null, 10, Clock.fixed(now, ZoneOffset.UTC)).explain(
                new ExplainRequest("alice", List.of(ITEM), null), null, AUTHORIZER);

        assertEquals(now.toString(), response.get("evaluatedAt").asText());
        assertFalse(response.get("hypothetical").asBoolean());
        // From the dataset's own attribute store, as alice's queries get them
        assertEquals("DATASET_STORE", response.get("attributesBasis").asText());
        assertEquals("dataset", response.at("/user/attributesSource").asText());
    }

    @Test
    public void givenNoData_whenExplaining_thenNotFound() {
        verify(item(explain(dataset(null), "alice", null)), "NOT_FOUND", 0, 0);
    }

    @Test
    public void givenUserUnknownToDatasetsStore_whenExplaining_thenDenied() {
        DatasetGraphABAC dataset = dataset(null);
        add(dataset, "_", "1", "clearance=O");

        JsonNode response = explain(dataset, "bob", null);

        // The dataset refuses all their requests, so this is known, unlike a user Graph merely hasn't seen lately
        assertEquals("DENIED", response.at("/checks/datasetAttributes/outcome").asText());
        assertEquals("USER_UNKNOWN_TO_DATASET", response.at("/checks/datasetAttributes/reasons/0").asText());
        assertEquals("UNKNOWN", item(response).get("visibility").asText());
        assertEquals("DENIED", item(response).get("access").asText());
    }

    @Test
    public void givenQueriesRoutedToNamedGraphs_whenDataInDefaultGraph_thenNotVisible() {
        Properties properties = new Properties();
        properties.put(FMod_DistributionLifecycle.ROUTE_TO_NAMED_GRAPHS, "true");
        Configurator.addSource(new PropertiesSource(properties));
        DatasetGraphABAC dataset = dataset(null);
        add(dataset, "_", "1", "clearance=O");
        add(dataset, "<" + DIST + ">", "2", "clearance=O");

        JsonNode item = item(explain(dataset, "alice", null));

        // Queries see the union of the named graphs, not the dataset's own default graph
        verify(item, "PARTIAL", 2, 1);
        verifyReasons(item, 0, "DEFAULT_GRAPH_NOT_QUERIED");
    }

    @Test
    public void givenSuppliedAttributes_whenExplaining_thenUsedInsteadOfKnownOnes() {
        DatasetGraphABAC dataset = dataset(null);
        add(dataset, "_", "1", "clearance=S");

        JsonNode response = explain(dataset, "alice", attributes("clearance=S"));

        assertEquals("request", response.at("/user/attributesSource").asText());
        verify(item(response), "VISIBLE", 1, 1);
        // Hypothetical, as nothing about the user themselves was checked
        assertTrue(response.get("hypothetical").asBoolean());
        assertEquals("SUPPLIED", response.get("attributesBasis").asText());
        assertEquals("NOT_EVALUATED", response.at("/checks/account/outcome").asText());
        assertEquals("NOT_EVALUATED", response.at("/checks/datasetAuthorisation/outcome").asText());
        assertEquals("NOT_DETERMINED", item(response).get("access").asText());
    }

    @Test
    public void givenDatasetAccessRule_whenUserFailsIt_thenReported() {
        DatasetGraphABAC dataset = dataset("employee");
        add(dataset, "_", "1", "*");

        JsonNode response = explain(dataset, "alice", null);

        assertEquals("DENIED", response.at("/checks/datasetAttributes/outcome").asText());
        assertEquals("DATASET_DENIED", response.at("/checks/datasetAttributes/reasons/0").asText());
        assertEquals(1, response.at("/checks/datasetAttributes/unmet").size());
        // Reported separately: what they would see once they meet the rule, and that for now they get nothing
        assertEquals("VISIBLE", item(response).get("visibility").asText());
        assertEquals("DENIED", item(response).get("access").asText());
    }

    @Test
    public void givenTooManyTriples_whenAllExaminedAgree_thenVerdictUnknown() {
        DatasetGraphABAC dataset = dataset(null);
        add(dataset, "_", "1", "*");
        add(dataset, "_", "2", "*");
        add(dataset, "_", "3", "*");

        JsonNode item = item(new ExplainService(dataset, null, null, 2, Clock.systemUTC()).explain(
                new ExplainRequest("alice", List.of(ITEM), null), null, AUTHORIZER));

        verify(item, "UNKNOWN", 2, 2);
        assertTrue(item.at("/triples/truncated").asBoolean());
    }

    @Test
    public void givenActiveDistributionsWithSameDeniedLabel_whenExplaining_thenGroupedByDistribution(
            @TempDir Path dir) throws Exception {
        Path state = dir.resolve("lifecycle.state");
        Files.writeString(state, """
                { "application": "test", "distributions": { "%s": "Active", "%s-other": "Active" } }"""
                .formatted(DIST, DIST));
        Properties properties = new Properties();
        properties.put("DISTRIBUTION_LIFECYCLE_STATE_FILE", state.toString());
        Configurator.addSource(new PropertiesSource(properties));
        DatasetGraphABAC dataset = dataset(null);
        assertTrue(new RdfAbacDistributionLifecycleFilters().installIfConfigured(dataset, null, state.toString()));
        verifyDistributionGrouping(dataset, true);
    }

    @Test
    public void givenNamedGraphsWithoutLifecycleFiltering_whenExplaining_thenGroupedByDistribution() {
        verifyDistributionGrouping(dataset(null), false);
    }

    private void verifyDistributionGrouping(DatasetGraphABAC dataset, boolean lifecycleEnabled) {
        add(dataset, "<" + DIST + ">", "1", "clearance=S");
        add(dataset, "<" + DIST + ">", "2", "clearance=S");
        add(dataset, "<" + DIST + "-other>", "3", "clearance=S");
        add(dataset, "_", "4", "clearance=S");

        JsonNode item = item(explain(dataset, "alice", null));

        verify(item, "HIDDEN", 4, 0);
        assertEquals(3, item.get("denials").size());
        Set<String> distributions = new HashSet<>();
        int defaultGraphGroups = 0;
        for (JsonNode denial : item.get("denials")) {
            assertEquals("clearance=S", denial.path("label").asText());
            assertEquals(1, denial.get("reasons").size());
            assertEquals("LABEL_DENIED", denial.at("/reasons/0").asText());
            if (denial.has("distribution")) {
                String id = denial.at("/distribution/id").asText();
                distributions.add(id);
                assertEquals(DIST.equals(id) ? 2 : 1, denial.path("triples").asInt());
                if (lifecycleEnabled) {
                    assertEquals("Active", denial.at("/distribution/state").asText());
                } else {
                    assertFalse(denial.get("distribution").has("state"));
                }
            } else {
                defaultGraphGroups++;
                assertEquals(1, denial.path("triples").asInt());
            }
        }
        assertEquals(Set.of(DIST, DIST + "-other"), distributions);
        assertEquals(1, defaultGraphGroups);
    }

    @Test
    public void givenInactiveDistributions_whenExplaining_thenEveryCauseReported(@TempDir Path dir) throws Exception {
        Path state = dir.resolve("lifecycle.state");
        Files.writeString(state, """
                { "application": "test", "distributions": { "%s": "Withdrawn", "%s-active": "Active" } }"""
                .formatted(DIST, DIST));
        Properties properties = new Properties();
        properties.put("DISTRIBUTION_LIFECYCLE_STATE_FILE", state.toString());
        Configurator.addSource(new PropertiesSource(properties));
        DatasetGraphABAC dataset = dataset(null);
        assertTrue(new RdfAbacDistributionLifecycleFilters().installIfConfigured(dataset, null, state.toString()));
        add(dataset, "<" + DIST + "-active>", "1", "clearance=O");
        add(dataset, "<" + DIST + ">", "2", "clearance=O");
        add(dataset, "<" + DIST + ">", "3", "clearance=S");
        add(dataset, "<" + DIST + "-never-seen>", "4", "clearance=O");

        JsonNode item = item(explain(dataset, "alice", null));

        verify(item, "PARTIAL", 4, 1);
        assertEquals(3, item.get("denials").size());
        for (JsonNode denial : item.get("denials")) {
            boolean unregistered = denial.at("/distribution/id").asText().endsWith("never-seen");
            assertEquals(unregistered ? "Unregistered" : "Withdrawn", denial.at("/distribution/state").asText());
            assertEquals("DISTRIBUTION_NOT_ACTIVE", denial.at("/reasons/0").asText());
            // Activating the distribution alone wouldn't be enough for the clearance=S triple
            assertEquals(denial.get("label").asText().contains("S") ? 2 : 1, denial.get("reasons").size());
        }
    }
}
