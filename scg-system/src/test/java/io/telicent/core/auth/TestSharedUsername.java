package io.telicent.core.auth;

import io.telicent.LibTestsSCG;
import io.telicent.core.SmartCacheGraph;
import io.telicent.jena.abac.ABAC;
import io.telicent.jena.abac.AE;
import io.telicent.jena.abac.AttributeValueSet;
import io.telicent.jena.abac.attributes.Attribute;
import io.telicent.jena.abac.core.AttributeStoreCache;
import io.telicent.jena.abac.core.AttributesStore;
import io.telicent.jena.abac.core.AttributesStoreAuthServer;
import io.telicent.jena.abac.core.AttributesStoreLocal;
import io.telicent.jena.abac.core.DatasetGraphABAC;
import io.telicent.jena.abac.labels.Label;
import io.telicent.jena.abac.labels.Labels;
import io.telicent.jena.abac.labels.LabelsStore;
import io.telicent.smart.caches.configuration.auth.policy.TelicentPermissions;
import org.apache.jena.fuseki.main.FusekiServer;
import org.apache.jena.fuseki.server.DataService;
import org.apache.jena.fuseki.server.Operation;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.sparql.core.DatasetGraphFactory;
import org.apache.jena.sparql.core.Quad;
import org.apache.jena.sparql.exec.RowSet;
import org.apache.jena.sparql.exec.http.QueryExecHTTPBuilder;
import org.apache.jena.sparql.sse.SSE;
import org.apache.jena.system.Txn;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Usernames aren't unique, so tests that users who share one can't get each other's access, using a real server
 */
public class TestSharedUsername {

    private static final int REQUESTS = 500;

    private FusekiServer server;

    @BeforeEach
    public void setup() throws Exception {
        LibTestsSCG.setupAuthentication();
        LibTestsSCG.disableInitialCompaction();
    }

    @AfterEach
    public void teardown() throws Exception {
        if (this.server != null) {
            this.server.stop();
        }
        LibTestsSCG.teardownAuthentication();
    }

    /**
     * Creates a dataset with two triples, one labelled {@code clearance=O} and the other {@code clearance=TS}
     */
    private static DatasetGraph dataset(AttributesStore attributes) {
        LabelsStore labels = Labels.createLabelsStoreMem();
        DatasetGraphABAC dataset =
                ABAC.authzDataset(DatasetGraphFactory.createTxnMem(), null, labels, Label.fromText("!"), attributes);
        Txn.executeWrite(dataset, () -> {
            for (String level : List.of("O", "TS")) {
                Quad quad = SSE.parseQuad("(_ <http://example/s> <http://example/p> '" + level + "')");
                dataset.getData().add(quad);
                labels.add(Quad.create(Quad.defaultGraphIRI, quad.asTriple()), Label.fromText("clearance=" + level));
            }
        });
        return dataset;
    }

    private static DataService service(AttributesStore attributes) {
        return DataService.newBuilder(dataset(attributes)).addEndpoint(Operation.Query, "query").build();
    }

    private static String token(String id, String username, String clearance) {
        return LibTestsSCG.tokenBuilder("ignored@example.org")
                          .subject(id)
                          .claim("preferred_name", username)
                          .claim("roles", List.of("USER"))
                          .claim("permissions", List.of(TelicentPermissions.readPermission("auth"),
                                                        TelicentPermissions.readPermission("local")))
                          .claim("attributes", Map.of("clearance", clearance))
                          .compact();
    }

    private long visible(String dataset, String token) {
        RowSet rows = QueryExecHTTPBuilder.service(this.server.serverURL() + dataset + "/query")
                                          .query("SELECT * { ?s ?p ?o }")
                                          .httpHeader(LibTestsSCG.tokenHeader(), LibTestsSCG.tokenHeaderValue(token))
                                          .select();
        return rows.stream().count();
    }

    @Test
    public void givenUsersWithSameUsername_whenQueryingAtOnce_thenEachOnlyGetsTheirOwnAccess() throws Exception {
        this.server = SmartCacheGraph.serverBuilder()
                                     .port(0)
                                     .add("/auth", service(new AttributesStoreAuthServer(null)))
                                     .build()
                                     .start();
        String high = token("id-1", "sam", "TS");
        String low = token("id-2", "sam", "O");

        int highWrong = 0;
        int lowWrong = 0;
        try (ExecutorService executor = Executors.newFixedThreadPool(8)) {
            List<Future<Long>> highResults = new ArrayList<>();
            List<Future<Long>> lowResults = new ArrayList<>();
            for (int i = 0; i < REQUESTS; i++) {
                highResults.add(executor.submit(() -> visible("auth", high)));
                lowResults.add(executor.submit(() -> visible("auth", low)));
            }
            for (Future<Long> result : highResults) {
                highWrong += result.get() == 2 ? 0 : 1;
            }
            for (Future<Long> result : lowResults) {
                lowWrong += result.get() == 1 ? 0 : 1;
            }
        }

        assertEquals("0 high, 0 low", highWrong + " high, " + lowWrong + " low");
    }

    @Test
    public void givenLocalAndAuthServerDatasets_whenQuerying_thenEachUsesItsOwnAttributes() {
        this.server = SmartCacheGraph.serverBuilder()
                                     .port(0)
                                     .add("/auth", service(new AttributesStoreAuthServer(null)))
                                     .add("/local", service(localAttributes()))
                                     .build()
                                     .start();
        String token = token("id-1", "sam", "TS");

        assertEquals(2, visible("auth", token));
        assertEquals(1, visible("local", token));
    }

    @Test
    public void givenCachedAttributeStores_whenQuerying_thenEachUsesItsOwnAttributes() throws Exception {
        Duration ttl = Duration.ofMinutes(1);
        this.server = SmartCacheGraph.serverBuilder()
                                     .port(0)
                                     .add("/auth", service(new AttributeStoreCache(new AttributesStoreAuthServer(null), ttl, ttl)))
                                     .add("/local", service(new AttributeStoreCache(localAttributes(), ttl, ttl)))
                                     .build()
                                     .start();
        String high = token("id-1", "sam", "TS");
        String low = token("id-2", "sam", "O");

        // As with authz:cache true: the Auth Server attributes are used, per user, not a local lookup that fails
        assertEquals(2, visible("auth", high));
        assertEquals(1, visible("auth", low));
        assertEquals(2, visible("auth", high));
        assertEquals(1, visible("local", high));
    }

    /**
     * A local attribute store giving {@code sam} {@code clearance=O}, so a {@code clearance=TS} token is ignored
     */
    private static AttributesStoreLocal localAttributes() {
        AttributesStoreLocal local = new AttributesStoreLocal();
        local.addHierarchy(AttributesStoreAuthServer.getClassificationHierarchy(Attribute.create("clearance")));
        local.put("sam", AttributeValueSet.of(AE.parseAttrValueList("clearance=O")));
        return local;
    }
}
