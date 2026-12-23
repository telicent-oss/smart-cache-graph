package io.telicent.explain;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import io.telicent.jena.abac.AttributeValueSet;
import io.telicent.jena.abac.attributes.AttributeValue;
import io.telicent.jena.abac.attributes.ValueTerm;
import io.telicent.jena.abac.core.AttributeStoreCache;
import io.telicent.jena.abac.core.AttributesStoreAuthServer;
import io.telicent.jena.abac.core.DatasetGraphABAC;
import io.telicent.jena.abac.attributes.Attribute;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests looking users up, against a stub of the Auth Server
 */
public class TestUserLookup {

    private HttpServer server;
    private String url;
    private volatile int status = 200;
    private volatile String body = "";
    private volatile String location;
    private final AtomicInteger requests = new AtomicInteger();
    private final AtomicReference<String> query = new AtomicReference<>();
    private final AtomicReference<String> authorization = new AtomicReference<>();

    @BeforeEach
    public void setup() throws IOException {
        this.server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        this.server.createContext("/", exchange -> {
            this.requests.incrementAndGet();
            this.query.set(exchange.getRequestURI().getRawQuery());
            this.authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            if (this.location != null) {
                exchange.getResponseHeaders().set("Location", this.location);
            }
            byte[] response = this.body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(this.status, response.length == 0 ? -1 : response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        this.server.start();
        this.url = "http://127.0.0.1:" + this.server.getAddress().getPort() + "/users/userinfo";
    }

    @AfterEach
    public void teardown() {
        this.server.stop(0);
    }

    private String failure() {
        return assertThrows(UserLookupException.class, () -> new UserLookup(this.url).lookup("alice", "t")).getMessage();
    }

    @Test
    public void givenUser_whenLookingUp_thenCallersTokenUsedAndAttributesConverted() throws Exception {
        this.body = """
                {"sub":"idp:1","isActive":true,"attributes":{"clearance":"S","nat":["GBR","NATO"],"flag":true,
                "text":"true","a":{"b":1}}}""";

        UserLookup.User user = new UserLookup(this.url).lookup("a b&username=c", "the-token");

        assertEquals("Bearer the-token", this.authorization.get());
        assertEquals("username=a+b%26username%3Dc", this.query.get());
        assertEquals("idp:1", user.id());
        assertTrue(user.active());
        assertEquals(2, user.attributes().get(Attribute.create("nat")).size());
        assertEquals(1, user.attributes().get(Attribute.create("a.b")).size());
        assertTrue(user.attributes().get(Attribute.create("flag")).iterator().next()
                       .isBoolean());
        // A string stays one even if it looks like a boolean, as it does for the user's own requests
        assertTrue(user.attributes().get(Attribute.create("text")).iterator().next()
                       .isString());
    }

    @Test
    public void givenErrors_whenLookingUp_thenReasonGiven() {
        this.status = 403;
        assertTrue(failure().contains("users.read"));
        this.status = 404;
        assertTrue(failure().contains("no such user"));
        this.status = 500;
        assertTrue(failure().contains("500"));
        this.status = 409;
        assertTrue(failure().contains("ID instead"));
        this.body = "{\"error_description\":\"shared by a, b\"}";
        assertEquals("shared by a, b", failure());
    }

    @Test
    public void givenUnexpectedBodies_whenLookingUp_thenFailsRatherThanNoAttributes() {
        for (String b : List.of("", "<html/>", "[]", "{}", "{\"sub\":\"1\",\"isActive\":true}",
                                "{\"sub\":\"1\",\"attributes\":{}}",
                                "{\"sub\":\"1\",\"isActive\":true,\"attributes\":{\"a\":null}}")) {
            this.body = b;
            assertTrue(failure().contains("not understood"), b);
        }
    }

    @Test
    public void givenRedirect_whenLookingUp_thenTokenNotSentOn() {
        this.status = 302;
        this.location = this.url;
        assertTrue(failure().contains("302"));
        assertEquals(1, this.requests.get());
    }

    @Test
    public void givenNoServerOrNoToken_whenLookingUp_thenFails() {
        this.server.stop(0);
        assertTrue(failure().contains("reached"));
        assertThrows(UserLookupException.class, () -> new UserLookup(this.url).lookup("alice", null));
    }

    /**
     * Explains what a user can see of an item labelled {@code clearance=S}, in a dataset that uses the Auth Server's
     * attributes
     */
    private JsonNode explain(String username) {
        TestExplainService data = new TestExplainService();
        return explain(data, data.dataset(null, new AttributesStoreAuthServer(null)), username);
    }

    private JsonNode explain(TestExplainService data, DatasetGraphABAC dataset, String username) {
        data.add(dataset, "_", "1", "clearance=S");
        return new ExplainService(dataset, null, new UserLookup(this.url)).explain(
                new ExplainRequest(username, List.of(TestExplainService.ITEM), null), "t",
                TestExplainService.AUTHORIZER);
    }

    @Test
    public void givenLookup_whenExplaining_thenUsersGraphHasNeverSeenAreExplained() {
        this.body = "{\"sub\":\"idp:1\",\"isActive\":true,\"attributes\":{\"clearance\":\"O\",\"email\":\"a@b\"},"
                    + "\"roles\":[\"USER\"],\"permissions\":[\"api.ds.read\"]}";

        JsonNode response = explain("never-seen");

        assertEquals("a@b", response.at("/user/attributes/email/0").asText());
        assertEquals("auth-server", response.at("/user/attributesSource").asText());
        assertEquals("idp:1", response.at("/user/id").asText());
        assertEquals("HIDDEN", response.at("/items/0/visibility").asText());
        assertEquals("LABEL_DENIED", response.at("/items/0/denials/0/reasons/0").asText());
        // Every check passed, so access is the visibility
        assertEquals("CURRENT_ACCOUNT", response.get("attributesBasis").asText());
        for (String check : List.of("account", "datasetAuthorisation", "datasetAttributes")) {
            assertEquals("ALLOWED", response.at("/checks/" + check + "/outcome").asText(), check);
        }
        assertEquals("HIDDEN", response.at("/items/0/access").asText());
    }

    @Test
    public void givenUserWithoutReadPermission_whenExplaining_thenVisibleButDenied() {
        this.body = "{\"sub\":\"idp:1\",\"isActive\":true,\"attributes\":{\"clearance\":\"TS\"},"
                    + "\"roles\":[\"USER\"],\"permissions\":[]}";

        JsonNode response = explain("reader");

        assertEquals("DENIED", response.at("/checks/datasetAuthorisation/outcome").asText());
        assertEquals("/ds/query", response.at("/checks/datasetAuthorisation/path").asText());
        assertEquals("VISIBLE", response.at("/items/0/visibility").asText());
        assertEquals("DENIED", response.at("/items/0/access").asText());
    }

    @Test
    public void givenNoRolesInResponse_whenExplaining_thenAuthorisationNotEvaluated() {
        this.body = "{\"sub\":\"idp:1\",\"isActive\":true,\"attributes\":{\"clearance\":\"TS\"}}";

        JsonNode response = explain("someone");

        assertEquals("NOT_EVALUATED", response.at("/checks/datasetAuthorisation/outcome").asText());
        assertEquals("VISIBLE", response.at("/items/0/visibility").asText());
        assertEquals("NOT_DETERMINED", response.at("/items/0/access").asText());
    }

    @Test
    public void givenDatasetWithItsOwnAttributes_whenExplaining_thenThoseUsedNotTheAuthServers() {
        // The Auth Server says O, but the dataset's own store, which alice's queries use, says OS
        this.body = "{\"sub\":\"idp:1\",\"isActive\":true,\"attributes\":{\"clearance\":\"O\"},"
                    + "\"roles\":[\"USER\"],\"permissions\":[\"api.ds.read\"]}";
        TestExplainService data = new TestExplainService();
        DatasetGraphABAC dataset = data.dataset(null);
        data.add(dataset, "_", "2", "clearance=OS");

        JsonNode response = explain(data, dataset, "alice");

        assertEquals("dataset", response.at("/user/attributesSource").asText());
        assertEquals("DATASET_STORE", response.get("attributesBasis").asText());
        assertEquals("OS", response.at("/user/attributes/clearance/0").asText());
        // Account, roles and permissions still come from the Auth Server
        assertEquals("idp:1", response.at("/user/id").asText());
        assertEquals("ALLOWED", response.at("/checks/datasetAuthorisation/outcome").asText());
        // Sees the OS triple but not the S one, as their queries do
        assertEquals("PARTIAL", response.at("/items/0/visibility").asText());
        assertEquals(1, response.at("/items/0/triples/visible").asInt());
    }

    @Test
    public void givenCachedAuthServerStore_whenExplaining_thenAuthServerAttributesUsed() {
        this.body = "{\"sub\":\"idp:1\",\"isActive\":true,\"attributes\":{\"clearance\":\"S\"},"
                    + "\"roles\":[\"USER\"],\"permissions\":[\"api.ds.read\"]}";
        TestExplainService data = new TestExplainService();
        Duration ttl = Duration.ofMinutes(1);
        DatasetGraphABAC dataset =
                data.dataset(null, new AttributeStoreCache(new AttributesStoreAuthServer(null), ttl, ttl));

        JsonNode response = explain(data, dataset, "someone");

        assertEquals("auth-server", response.at("/user/attributesSource").asText());
        assertEquals("VISIBLE", response.at("/items/0/visibility").asText());
    }

    @Test
    public void givenInactiveUser_whenExplaining_thenThatIsTheReason() {
        this.body = "{\"sub\":\"idp:1\",\"isActive\":false,\"attributes\":{\"clearance\":\"TS\"}}";

        JsonNode response = explain("leaver");

        assertEquals("DENIED", response.at("/checks/account/outcome").asText());
        assertEquals("USER_INACTIVE", response.at("/checks/account/reasons/0").asText());
        assertFalse(response.at("/user/active").asBoolean());
        assertEquals("VISIBLE", response.at("/items/0/visibility").asText());
        assertEquals("DENIED", response.at("/items/0/access").asText());
    }

    @Test
    @SuppressWarnings("deprecation")
    public void givenNoLookup_whenExplainingAuthServerDataset_thenUnknownEvenIfAttributesHeldByUsername() {
        // Usernames aren't unique (TC-872), so anything held under one must never stand in for the user's own
        String username = "shared-name-" + System.nanoTime();
        AttributesStoreAuthServer.addUserNameAndAttributes(username, AttributeValueSet.of(
                List.of(AttributeValue.of("clearance", ValueTerm.value("TS")))));
        TestExplainService data = new TestExplainService();
        DatasetGraphABAC dataset = data.dataset(null, new AttributesStoreAuthServer(null));
        data.add(dataset, "_", "1", "clearance=S");

        JsonNode response = new ExplainService(dataset, null, null).explain(
                new ExplainRequest(username, List.of(TestExplainService.ITEM), null), "t",
                TestExplainService.AUTHORIZER);

        assertEquals("USER_ATTRIBUTES_UNAVAILABLE", response.get("reason").asText());
        assertEquals("NONE", response.get("attributesBasis").asText());
        assertEquals("none", response.at("/user/attributesSource").asText());
        assertTrue(response.get("detail").asText().contains(FMod_Explain.EXPLAIN_USER_LOOKUP_URL));
        assertFalse(response.at("/user").has("attributes"));
        assertEquals("UNKNOWN", response.at("/items/0/visibility").asText());
        assertEquals("NOT_DETERMINED", response.at("/items/0/access").asText());
    }

    @Test
    public void givenFailedLookup_whenExplaining_thenUnknownEvenIfGraphHoldsAttributes() {
        this.status = 404;

        JsonNode response = explain("alice");

        assertEquals("USER_ATTRIBUTES_UNAVAILABLE", response.get("reason").asText());
        assertEquals("UNKNOWN", response.at("/items/0/visibility").asText());
        assertEquals("NOT_DETERMINED", response.at("/items/0/access").asText());
    }
}
