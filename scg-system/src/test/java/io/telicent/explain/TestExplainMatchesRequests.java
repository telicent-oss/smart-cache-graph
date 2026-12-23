package io.telicent.explain;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.telicent.LibTestsSCG;
import io.telicent.core.SmartCacheGraph;
import io.telicent.core.auth.SCG_AuthPolicy;
import io.telicent.jena.abac.ABAC;
import io.telicent.jena.abac.AE;
import io.telicent.jena.abac.AttributeValueSet;
import io.telicent.jena.abac.attributes.Attribute;
import io.telicent.jena.abac.core.AttributesStore;
import io.telicent.jena.abac.core.AttributesStoreAuthServer;
import io.telicent.jena.abac.core.AttributesStoreLocal;
import io.telicent.jena.abac.core.DatasetGraphABAC;
import io.telicent.jena.abac.fuseki.SysFusekiABAC;
import io.telicent.jena.abac.labels.Label;
import io.telicent.jena.abac.labels.Labels;
import io.telicent.jena.abac.labels.LabelsStore;
import io.telicent.smart.cache.configuration.Configurator;
import io.telicent.smart.cache.configuration.sources.PropertiesSource;
import io.telicent.smart.cache.security.data.plugins.rdf.abac.distribution.RdfAbacDistributionLifecycleFilters;
import io.telicent.smart.caches.configuration.auth.AuthConstants;
import io.telicent.smart.caches.configuration.auth.policy.TelicentPermissions;
import org.apache.jena.fuseki.main.FusekiServer;
import org.apache.jena.fuseki.server.DataService;
import org.apache.jena.fuseki.server.Operation;
import org.apache.jena.sparql.core.DatasetGraphFactory;
import org.apache.jena.sparql.core.Quad;
import org.apache.jena.sparql.sse.SSE;
import org.apache.jena.system.Txn;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks explanations against what each user actually gets when they query, on a real server with authentication and
 * authorization on.
 * <p>
 * A stub stands in for the Auth Server. Like the real one, it answers from the user's account rather than their token,
 * serving both the {@code /userinfo} that Graph calls for each request and the {@code /users/userinfo} that
 * explanations look users up with, and refuses inactive users at {@code /userinfo}. That the real Auth Server returns
 * the same claims from both, derived attributes included, is tested in the Auth Server.
 * </p>
 */
public class TestExplainMatchesRequests {

    static {
        SysFusekiABAC.init();
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String DATASET = "ds";
    /** A dataset with its own attribute store, rather than the Auth Server's */
    private static final String LOCAL = "local";
    private static final String ITEM = "http://example/item";
    private static final String MISSING = "http://example/missing";
    /** Has a triple with a label that can't be evaluated, besides one the reader can see */
    private static final String BROKEN = "http://example/broken";
    private static final String DIST = "http://example/dist";

    /**
     * A user's account, as the Auth Server holds it
     */
    private record Account(String id, boolean active, List<String> roles, List<String> permissions,
                           Map<String, Object> attributes) {
    }

    private static final String READ = TelicentPermissions.readPermission(DATASET);
    private static final String READ_LOCAL = TelicentPermissions.readPermission(LOCAL);
    private static final Map<String, Account> ACCOUNTS = new LinkedHashMap<>();

    static {
        // Sees open data in active distributions only
        ACCOUNTS.put("reader", new Account("id-reader", true, List.of("USER"), List.of(READ, READ_LOCAL),
                                           Map.of("clearance", "O")));
        // ALLIANCE is a derived value, the Auth Server expands an attribute grouping into it
        ACCOUNTS.put("cleared", new Account("id-cleared", true, List.of("USER"), List.of(READ, READ_LOCAL),
                                            Map.of("clearance", "TS", "permitted_nationalities",
                                                   List.of("GBR", "ALLIANCE"))));
        // Would see everything that is active, but may not query the dataset
        ACCOUNTS.put("no-read", new Account("id-no-read", true, List.of("USER"), List.of(),
                                            Map.of("clearance", "TS")));
        ACCOUNTS.put("no-role", new Account("id-no-role", true, List.of(), List.of(READ),
                                            Map.of("clearance", "TS")));
        // Account disabled since their token was issued
        ACCOUNTS.put("leaver", new Account("id-leaver", false, List.of("USER"), List.of(READ),
                                           Map.of("clearance", "TS")));
    }

    private static final Map<String, Account> BY_TOKEN = new ConcurrentHashMap<>();
    private static HttpServer authServer;
    private static FusekiServer server;
    private static HttpClient http;
    private static Path stateFile;

    @BeforeAll
    public static void beforeAll() throws Exception {
        authServer = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        authServer.createContext("/userinfo", TestExplainMatchesRequests::userInfo);
        authServer.createContext("/users/userinfo", TestExplainMatchesRequests::lookup);
        authServer.start();
        String authServerUrl = "http://127.0.0.1:" + authServer.getAddress().getPort();

        stateFile = Files.createTempFile("explain-lifecycle", ".state");
        Files.writeString(stateFile, """
                { "application": "test", "distributions": { "%s": "Withdrawn", "%s-active": "Active" } }"""
                .formatted(DIST, DIST));

        LibTestsSCG.setupAuthentication();
        Properties properties = LibTestsSCG.getAuthConfigurationProperties(false);
        properties.put(AuthConstants.ENV_USERINFO_URL, authServerUrl + "/userinfo");
        // Graph's own cache of /userinfo results would otherwise hide changes between tests
        properties.put("USERINFO_CACHE_SIZE", "0");
        properties.put(FMod_Explain.ENABLE_EXPLAIN, "true");
        properties.put(FMod_Explain.EXPLAIN_USER_LOOKUP_URL, authServerUrl + "/users/userinfo");
        properties.put("DISTRIBUTION_LIFECYCLE_STATE_FILE", stateFile.toString());
        Configurator.setSingleSource(new PropertiesSource(properties));
        LibTestsSCG.disableInitialCompaction();

        // The local dataset clears reader to TS, where the Auth Server only clears them to O
        AttributesStoreLocal local = new AttributesStoreLocal();
        local.addHierarchy(AttributesStoreAuthServer.getClassificationHierarchy(Attribute.create("clearance")));
        local.put("reader", AttributeValueSet.of(AE.parseAttrValueList("clearance=TS")));
        server = SmartCacheGraph.serverBuilder()
                                .port(0)
                                .add("/" + DATASET, service(new AttributesStoreAuthServer(null)))
                                .add("/" + LOCAL, service(local))
                                .build()
                                .start();
        http = HttpClient.newHttpClient();
    }

    @AfterAll
    public static void afterAll() throws Exception {
        if (server != null) {
            server.stop();
        }
        if (authServer != null) {
            authServer.stop(0);
        }
        if (http != null) {
            http.close();
        }
        LibTestsSCG.teardownAuthentication();
        Configurator.reset();
        Files.deleteIfExists(stateFile);
    }

    /**
     * An item with five triples: open, secret and alliance-only data, and open data in a withdrawn and in an active
     * distribution
     */
    private static DataService service(AttributesStore attributes) {
        LabelsStore labels = Labels.createLabelsStoreMem();
        DatasetGraphABAC dataset = ABAC.authzDataset(DatasetGraphFactory.createTxnMem(), null, labels,
                                                     Label.fromText("!"), attributes);
        assertTrue(new RdfAbacDistributionLifecycleFilters().installIfConfigured(dataset, null, stateFile.toString()));
        Txn.executeWrite(dataset, () -> {
            add(dataset, labels, "_", "'open'", "clearance=O");
            add(dataset, labels, "_", "'secret'", "clearance=S");
            add(dataset, labels, "_", "'alliance'", "permitted_nationalities=ALLIANCE");
            add(dataset, labels, "<" + DIST + ">", "'withdrawn'", "clearance=O");
            add(dataset, labels, "<" + DIST + "-active>", "'active'", "clearance=O");
            add(dataset, labels, BROKEN, "_", "'open'", "clearance=O");
            add(dataset, labels, BROKEN, "_", "'broken'", "clearance=&&");
        });
        return DataService.newBuilder(dataset).addEndpoint(Operation.Query, "query").build();
    }

    private static void add(DatasetGraphABAC dataset, LabelsStore labels, String graph, String object, String label) {
        add(dataset, labels, ITEM, graph, object, label);
    }

    private static void add(DatasetGraphABAC dataset, LabelsStore labels, String item, String graph, String object,
                            String label) {
        Quad quad = SSE.parseQuad("(" + graph + " <" + item + "> <http://example/p> " + object + ")");
        dataset.getData().add(quad);
        labels.add(quad.isDefaultGraph() ? Quad.create(Quad.defaultGraphIRI, quad.asTriple()) : quad,
                   Label.fromText(label));
    }

    private static Map<String, Object> claims(String username, Account account) {
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("sub", account.id());
        claims.put("preferred_name", username);
        claims.put("roles", account.roles());
        claims.put("permissions", account.permissions());
        claims.put("attributes", account.attributes());
        claims.put("isActive", account.active());
        return claims;
    }

    private static String nameOf(Account account) {
        return ACCOUNTS.entrySet()
                       .stream()
                       .filter(e -> e.getValue() == account)
                       .map(Map.Entry::getKey)
                       .findFirst()
                       .orElse("the-admin");
    }

    /**
     * {@code /userinfo}: the claims of the account the token is for, refused if the account isn't active
     */
    private static void userInfo(HttpExchange exchange) throws IOException {
        String authorization = exchange.getRequestHeaders().getFirst("Authorization");
        Account account = authorization != null ? BY_TOKEN.get(authorization.substring("Bearer ".length())) : null;
        if (account == null || !account.active()) {
            respond(exchange, 401, "{}");
        } else {
            respond(exchange, 200, MAPPER.writeValueAsString(claims(nameOf(account), account)));
        }
    }

    /**
     * {@code /users/userinfo}: the same claims, for any account, looked up by name
     */
    private static void lookup(HttpExchange exchange) throws IOException {
        String query = exchange.getRequestURI().getRawQuery();
        String username = URLDecoder.decode(query.substring(query.indexOf('=') + 1), StandardCharsets.UTF_8);
        Account account = ACCOUNTS.get(username);
        if (account == null) {
            respond(exchange, 404, "{}");
        } else {
            respond(exchange, 200, MAPPER.writeValueAsString(claims(username, account)));
        }
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    /**
     * A token for a user, with the roles their account had when it was issued
     */
    private static String token(String username) {
        Account account = ACCOUNTS.get(username);
        String token = LibTestsSCG.tokenBuilder(username)
                                  .subject(account.id())
                                  .claim("preferred_name", username)
                                  .claim("roles", account.roles())
                                  .compact();
        BY_TOKEN.put(token, account);
        return token;
    }

    private static final Account ADMIN =
            new Account("id-admin", true, List.of("ADMIN_SYSTEM", "ADMIN_USER"),
                        List.of(SCG_AuthPolicy.explainPermission(DATASET), SCG_AuthPolicy.explainPermission(LOCAL),
                                TelicentPermissions.Users.READ), Map.of());

    private static String adminToken() {
        String token = LibTestsSCG.tokenBuilder("the-admin")
                                  .subject(ADMIN.id())
                                  .claim("roles", ADMIN.roles())
                                  .compact();
        BY_TOKEN.put(token, ADMIN);
        return token;
    }

    /**
     * What the user's own query about an item gets: {@code DENIED} if refused, {@code FAILED} if it fails, otherwise the
     * number of triples
     */
    private static Object query(String dataset, String username, String uri) throws Exception {
        String sparql = "SELECT * { { <" + uri + "> ?p ?o } UNION { GRAPH ?g { <" + uri + "> ?p ?o } } }";
        HttpRequest request =
                HttpRequest.newBuilder(URI.create(server.serverURL() + dataset + "/query"))
                           .header("Content-Type", "application/sparql-query")
                           .header("Accept", "application/sparql-results+json")
                           .header(LibTestsSCG.tokenHeader(), LibTestsSCG.tokenHeaderValue(token(username)))
                           .POST(HttpRequest.BodyPublishers.ofString(sparql))
                           .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() == 401 || response.statusCode() == 403) {
            return "DENIED";
        }
        if (response.statusCode() == 500) {
            return "FAILED";
        }
        assertEquals(200, response.statusCode(), response.body());
        return MAPPER.readTree(response.body()).at("/results/bindings").size();
    }

    private static JsonNode explain(String username, String uri) throws Exception {
        return explain(DATASET, username, uri);
    }

    private static JsonNode explain(String dataset, String username, String uri) throws Exception {
        HttpRequest request =
                HttpRequest.newBuilder(URI.create(server.serverURL() + "$/explain/" + dataset))
                           .header("Content-Type", "application/json")
                           .header(LibTestsSCG.tokenHeader(), LibTestsSCG.tokenHeaderValue(adminToken()))
                           .POST(HttpRequest.BodyPublishers.ofString(
                                   "{ \"username\": \"" + username + "\", \"uri\": \"" + uri + "\" }"))
                           .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), response.body());
        return MAPPER.readTree(response.body());
    }

    /**
     * Checks that an explanation's access for an item agrees with what the user's own query gets
     */
    private static JsonNode verifyAgrees(String username, String uri, String expectedAccess) throws Exception {
        return verifyAgrees(DATASET, username, uri, expectedAccess);
    }

    private static JsonNode verifyAgrees(String dataset, String username, String uri, String expectedAccess)
            throws Exception {
        JsonNode explanation = explain(dataset, username, uri);
        JsonNode item = explanation.at("/items/0");
        Object actual = query(dataset, username, uri);
        String context = dataset + " " + username + " " + uri + ": " + explanation.toPrettyString();

        assertEquals(expectedAccess, item.get("access").asText(), context);
        if ("DENIED".equals(expectedAccess) || "FAILED".equals(expectedAccess)) {
            assertEquals(expectedAccess, actual, context);
        } else {
            int total = item.at("/triples/total").asInt();
            int visible = item.at("/triples/visible").asInt();
            assertEquals(visible, actual, context);
            switch (expectedAccess) {
                case "VISIBLE" -> assertEquals(total, visible, context);
                case "PARTIAL" -> assertTrue(visible > 0 && visible < total, context);
                case "HIDDEN", "NOT_FOUND" -> assertEquals(0, visible, context);
                default -> throw new AssertionError("Unexpected access " + expectedAccess);
            }
        }
        return explanation;
    }

    @Test
    public void givenUserWithOpenClearance_whenExplaining_thenAgreesWithTheirQuery() throws Exception {
        JsonNode explanation = verifyAgrees("reader", ITEM, "PARTIAL");

        assertEquals(2, explanation.at("/items/0/triples/visible").asInt());
        assertEquals("ALLOWED", explanation.at("/checks/datasetAuthorisation/outcome").asText());
        assertEquals("/" + DATASET + "/query", explanation.at("/checks/datasetAuthorisation/path").asText());
    }

    @Test
    public void givenDatasetWithItsOwnAttributes_whenExplaining_thenAgreesWithTheirQuery() throws Exception {
        JsonNode explanation = verifyAgrees(LOCAL, "reader", ITEM, "PARTIAL");

        // Cleared to TS by the dataset, so open, secret and active, where the Auth Server's O would give 2
        assertEquals(3, explanation.at("/items/0/triples/visible").asInt());
        assertEquals("dataset", explanation.at("/user/attributesSource").asText());
        assertEquals("DATASET_STORE", explanation.get("attributesBasis").asText());
        // Account, roles and permissions still from the Auth Server
        assertEquals("id-reader", explanation.at("/user/id").asText());
        assertEquals("ALLOWED", explanation.at("/checks/datasetAuthorisation/outcome").asText());
    }

    @Test
    public void givenLabelThatCantBeEvaluated_whenExplaining_thenAgreesTheirQueryFails() throws Exception {
        JsonNode explanation = verifyAgrees("reader", BROKEN, "FAILED");

        // What they could see once the label is fixed, and which label is at fault
        JsonNode item = explanation.at("/items/0");
        assertEquals("PARTIAL", item.get("visibility").asText(), item.toPrettyString());
        assertEquals(1, item.at("/triples/unevaluable").asInt(), item.toPrettyString());
        assertEquals("LABEL_INVALID", item.at("/denials/0/reasons/0").asText(), item.toPrettyString());
    }

    @Test
    public void givenUserUnknownToDatasetsStore_whenExplaining_thenAgreesWithTheirQuery() throws Exception {
        // cleared may read the local dataset, but its own attribute store doesn't know them
        JsonNode explanation = verifyAgrees(LOCAL, "cleared", ITEM, "DENIED");

        assertEquals("ALLOWED", explanation.at("/checks/datasetAuthorisation/outcome").asText());
        assertEquals("USER_UNKNOWN_TO_DATASET", explanation.at("/checks/datasetAttributes/reasons/0").asText());
    }

    @Test
    public void givenUserWithDerivedAttribute_whenExplaining_thenAgreesWithTheirQuery() throws Exception {
        JsonNode explanation = verifyAgrees("cleared", ITEM, "PARTIAL");

        // Everything but the withdrawn distribution, including what only the derived value grants
        assertEquals(4, explanation.at("/items/0/triples/visible").asInt());
        JsonNode denial = explanation.at("/items/0/denials/0");
        assertEquals("DISTRIBUTION_NOT_ACTIVE", denial.at("/reasons/0").asText());
        assertEquals("Withdrawn", denial.at("/distribution/state").asText());
    }

    @Test
    public void givenUserWithoutReadPermission_whenExplaining_thenDeniedLikeTheirQuery() throws Exception {
        JsonNode explanation = verifyAgrees("no-read", ITEM, "DENIED");

        assertEquals("DENIED", explanation.at("/checks/datasetAuthorisation/outcome").asText());
        assertEquals("ALLOWED", explanation.at("/checks/account/outcome").asText());
        // What they would see once given the permission
        assertEquals("PARTIAL", explanation.at("/items/0/visibility").asText());
    }

    @Test
    public void givenUserWithoutRole_whenExplaining_thenDeniedLikeTheirQuery() throws Exception {
        JsonNode explanation = verifyAgrees("no-role", ITEM, "DENIED");

        assertEquals("DENIED", explanation.at("/checks/datasetAuthorisation/outcome").asText());
    }

    @Test
    public void givenInactiveUser_whenExplaining_thenDeniedLikeTheirQuery() throws Exception {
        JsonNode explanation = verifyAgrees("leaver", ITEM, "DENIED");

        assertEquals("DENIED", explanation.at("/checks/account/outcome").asText());
        assertEquals("USER_INACTIVE", explanation.at("/checks/account/reasons/0").asText());
    }

    @Test
    public void givenMissingItem_whenExplaining_thenAgreesWithTheirQuery() throws Exception {
        verifyAgrees("reader", MISSING, "NOT_FOUND");
    }

    @Test
    public void givenEveryUser_whenExplainingAtTheSameTime_thenEvaluationTimeAndBasisReported() throws Exception {
        for (String username : ACCOUNTS.keySet()) {
            JsonNode explanation = explain(username, ITEM);
            assertEquals("CURRENT_ACCOUNT", explanation.get("attributesBasis").asText(), username);
            assertTrue(explanation.hasNonNull("evaluatedAt"), username);
            assertEquals(false, explanation.get("hypothetical").asBoolean(), username);
        }
    }
}
