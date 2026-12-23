package io.telicent.explain;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.telicent.LibTestsSCG;
import io.telicent.core.auth.SCG_AuthPolicy;
import io.telicent.jena.abac.fuseki.SysFusekiABAC;
import io.telicent.smart.cache.configuration.Configurator;
import io.telicent.smart.cache.configuration.sources.PropertiesSource;
import io.telicent.smart.cache.sources.TelicentHeaders;
import io.telicent.smart.caches.configuration.auth.policy.TelicentPermissions;
import org.apache.commons.io.FileUtils;
import org.apache.jena.fuseki.main.FusekiServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.stream.IntStream;

import static io.telicent.LibTestsSCG.tokenHeader;
import static io.telicent.LibTestsSCG.tokenHeaderValue;
import static io.telicent.core.SmartCacheGraph.construct;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests the endpoint on a real server, with authentication on. User1 only has the {@code everyone} attribute, User2 has
 * {@code admin}, {@code census} and {@code europe}.
 */
public class TestExplainEndpoint {

    private static final String DATASET = "securedDataset1";
    private static final String LONDON = "http://dbpedia.org/resource/London";
    private static final String ROME = "http://dbpedia.org/resource/Rome";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static FusekiServer SERVER;
    private static HttpClient HTTP;

    @BeforeAll
    public static void beforeAll() throws Exception {
        SysFusekiABAC.init();
        LibTestsSCG.setupAuthentication();
        LibTestsSCG.disableInitialCompaction();
        Properties properties = new Properties();
        properties.put(FMod_Explain.ENABLE_EXPLAIN, "true");
        Configurator.addSource(new PropertiesSource(properties));
        HTTP = HttpClient.newHttpClient();
        SERVER = construct("--config", resource("config-labels-query-test.ttl").toString()).start();
        upload("test-data-labelled-1.trig", "!");
        upload("test-data-labelled-named-graph.trig", "europe");
    }

    @AfterAll
    public static void afterAll() throws Exception {
        if (SERVER != null) {
            SERVER.stop();
        }
        HTTP.close();
        LibTestsSCG.teardownAuthentication();
        LibTestsSCG.closeAndClearLabelsStores();
        Configurator.reset();
        FileUtils.deleteDirectory(new File("target/labels1"));
        FileUtils.deleteDirectory(new File("target/labels2"));
    }

    private static Path resource(String name) throws Exception {
        return Path.of(TestExplainEndpoint.class.getClassLoader().getResource(name).toURI());
    }

    private static void upload(String file, String label) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(SERVER.serverURL() + DATASET + "/upload"))
                                         .header(tokenHeader(),
                                                 tokenHeaderValue(LibTestsSCG.tokenForUser("admin", DATASET)))
                                         .header(TelicentHeaders.SECURITY_LABEL, label)
                                         .header("Content-Type", "application/trig")
                                         .POST(HttpRequest.BodyPublishers.ofFile(resource(file)))
                                         .build();
        assertEquals(200, HTTP.send(request, HttpResponse.BodyHandlers.ofString()).statusCode());
    }

    private static String token(String role, String... permissions) {
        return LibTestsSCG.tokenBuilder("the-admin")
                          .claim("roles", List.of(role))
                          .claim("permissions", List.of(permissions))
                          .compact();
    }

    private static HttpResponse<String> call(String token, String body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(SERVER.serverURL() + "$/explain/" + DATASET))
                                                 .header("Content-Type", "application/json")
                                                 .POST(HttpRequest.BodyPublishers.ofString(body));
        if (token != null) {
            request.header(tokenHeader(), tokenHeaderValue(token));
        }
        return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> callAsAdmin(String body) throws Exception {
        return call(token("ADMIN_SYSTEM", SCG_AuthPolicy.explainPermission(DATASET)), body);
    }

    private static String request(String user, String uri) {
        return "{ \"username\": \"" + user + "\", \"uri\": \"" + uri + "\" }";
    }

    @Test
    public void givenPartlyVisibleItem_whenExplaining_thenMissingAttributesReported() throws Exception {
        HttpResponse<String> response = callAsAdmin(request("User1", LONDON));

        assertEquals(200, response.statusCode(), response.body());
        JsonNode item = MAPPER.readTree(response.body()).at("/items/0");
        assertEquals("PARTIAL", item.get("visibility").asText());
        assertEquals("admin && census", item.at("/denials/0/label").asText());
        assertEquals(2, item.at("/denials/0/unmet").size());
    }

    @Test
    public void givenItemInNamedGraph_whenExplaining_thenAgreesWithWhatEachUserSees() throws Exception {
        assertEquals("HIDDEN", MAPPER.readTree(callAsAdmin(request("User1", ROME)).body())
                                     .at("/items/0/visibility").asText());
        assertEquals("VISIBLE", MAPPER.readTree(callAsAdmin(request("User2", ROME)).body())
                                      .at("/items/0/visibility").asText());
    }

    @Test
    public void givenCallersWithoutRoleOrPermission_whenExplaining_thenRejected() throws Exception {
        String body = request("User1", LONDON);
        String explain = SCG_AuthPolicy.explainPermission(DATASET);

        assertEquals(401, call(null, body).statusCode());
        // Holds the permission but isn't an administrator
        assertEquals(403, call(token("USER", explain), body).statusCode());
        // An administrator who can read and write the dataset, but hasn't been granted this permission
        assertEquals(403, call(token("ADMIN_SYSTEM", TelicentPermissions.readPermission(DATASET),
                                     TelicentPermissions.writePermission(DATASET)), body).statusCode());
    }

    @Test
    public void givenInvalidRequests_whenExplaining_thenBadRequest() throws Exception {
        for (String body : List.of("", "[]", "not json", "{}", "{\"username\":\"u\"}", "{\"uri\":\"http://x\"}",
                                   "{\"username\":\"u\",\"uris\":[]}", "{\"username\":\"u\",\"uris\":\"x\"}",
                                   "{\"username\":\"u\",\"uri\":\"http://x\",\"uris\":[\"http://x\"]}",
                                   "{\"username\":\"u\",\"uri\":\"http://x\",\"attributes\":[]}")) {
            assertEquals(400, callAsAdmin(body).statusCode(), body);
        }
    }

    /**
     * Makes a request, returning the audit records written for it
     */
    private static List<JsonNode> audited(String body) throws Exception {
        return audited(body, 200);
    }

    private static List<JsonNode> audited(String body, int expectedStatus) throws Exception {
        Logger logger = (Logger) ExplainServlet.AUDIT;
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        // Logging is off in tests
        logger.setLevel(Level.INFO);
        logger.addAppender(appender);
        HttpResponse<String> response;
        try {
            response = callAsAdmin(body);
            assertEquals(expectedStatus, response.statusCode(), response.body());
        } finally {
            logger.detachAppender(appender);
            logger.setLevel(null);
        }
        List<JsonNode> records = new ArrayList<>();
        for (ILoggingEvent event : appender.list) {
            String message = event.getFormattedMessage();
            assertEquals(1, message.lines().count(), message);
            records.add(MAPPER.readTree(message.substring(message.indexOf('{'))));
        }
        if (expectedStatus == 400) {
            assertEquals(2, records.size(), body);
            assertEquals(MAPPER.readTree(response.body()), records.get(1).get("result"), body);
        }
        return records;
    }

    @Test
    public void givenInvalidRequests_whenRejected_thenReceiptAndErrorAreAudited() throws Exception {
        String tooManyUris = MAPPER.writeValueAsString(Map.of(
                "username", "User1", "uris", IntStream.rangeClosed(0, ExplainRequest.MAX_URIS)
                        .mapToObj(i -> "http://example/item/" + i).toList()));
        for (String body : List.of("not json", "{\"uri\":\"http://example/item\"}",
                                   "{\"username\":\"User1\",\"uris\":[]}", tooManyUris)) {
            List<JsonNode> records = audited(body, 400);
            JsonNode requested = records.get(0);
            JsonNode failed = records.get(1);
            assertEquals("requested", requested.path("event").asText(), body);
            assertEquals("the-admin", requested.path("requestedBy").asText(), body);
            assertEquals("/" + DATASET, requested.path("dataset").asText(), body);
            assertEquals("failed", failed.path("event").asText(), body);
            assertEquals(400, failed.path("status").asInt(), body);
            assertTrue(requested.hasNonNull("requestId"), body);
            assertEquals(requested.get("requestId"), failed.get("requestId"), body);
        }
    }

    @Test
    public void givenRequest_whenExplaining_thenAuditedOnOneLine() throws Exception {
        List<JsonNode> records = audited(request("User1\\nforged entry", LONDON));

        // One record before answering, and one with what was decided, linked by an ID
        assertEquals(2, records.size());
        JsonNode requested = records.get(0);
        JsonNode answered = records.get(1);
        assertEquals("requested", requested.get("event").asText());
        assertEquals("the-admin", requested.get("requestedBy").asText());
        assertEquals(LONDON, answered.at("/uris/0").asText());
        assertEquals("answered", answered.get("event").asText());
        assertEquals(requested.get("requestId"), answered.get("requestId"));
    }

    @Test
    public void givenAnswer_whenAudited_thenDecisionCanBeReconstructed() throws Exception {
        List<JsonNode> records = audited(request("User1", LONDON));

        JsonNode result = records.get(1).get("result");
        // When, from what attributes and on what basis, each check, and what was found for each item
        assertTrue(result.has("evaluatedAt"), result.toString());
        // This dataset has its own attribute store
        assertEquals("DATASET_STORE", result.get("attributesBasis").asText());
        assertTrue(result.at("/user/attributes").size() > 0, result.toString());
        assertEquals(3, result.get("checks").size(), result.toString());
        assertEquals("PARTIAL", result.at("/items/0/visibility").asText());
        assertEquals("admin && census", result.at("/items/0/denials/0/label").asText());
    }

    @Test
    public void givenSuppliedAttributes_whenAudited_thenRecordedAsSupplied() throws Exception {
        List<JsonNode> records = audited("{ \"username\": \"User1\", \"uri\": \"" + LONDON
                                         + "\", \"attributes\": { \"admin\": true } }");

        assertTrue(records.get(1).get("attributesSupplied").asBoolean());
        assertEquals("true", records.get(1).at("/suppliedAttributes/admin/0").asText());
        assertTrue(records.get(1).at("/result/hypothetical").asBoolean());
    }
}
