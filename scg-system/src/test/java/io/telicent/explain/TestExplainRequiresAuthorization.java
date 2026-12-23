package io.telicent.explain;

import io.telicent.LibTestsSCG;
import io.telicent.core.SmartCacheGraph;
import io.telicent.core.auth.SCG_AuthPolicy;
import io.telicent.jena.abac.ABAC;
import io.telicent.jena.abac.core.AttributesStoreLocal;
import io.telicent.jena.abac.fuseki.SysFusekiABAC;
import io.telicent.jena.abac.labels.Label;
import io.telicent.jena.abac.labels.Labels;
import io.telicent.smart.cache.configuration.Configurator;
import io.telicent.smart.cache.configuration.sources.PropertiesSource;
import io.telicent.smart.caches.configuration.auth.AuthConstants;
import org.apache.jena.fuseki.main.FusekiServer;
import org.apache.jena.fuseki.server.DataService;
import org.apache.jena.fuseki.server.Operation;
import org.apache.jena.sparql.core.DatasetGraphFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The endpoint reveals what hidden data exists, so is only served if who may call it is enforced
 */
public class TestExplainRequiresAuthorization {

    static {
        SysFusekiABAC.init();
    }

    private FusekiServer server;

    @AfterEach
    public void teardown() throws Exception {
        if (this.server != null) {
            this.server.stop();
        }
        LibTestsSCG.teardownAuthentication();
        Configurator.reset();
    }

    private static String adminToken() {
        return LibTestsSCG.tokenBuilder("the-admin")
                          .claim("roles", List.of("ADMIN_SYSTEM"))
                          .claim("permissions", List.of(SCG_AuthPolicy.explainPermission("ds")))
                          .compact();
    }

    /**
     * Asks the server to explain, starting it the first time
     *
     * @param token Token, {@code null} for none
     * @return Response status
     */
    private int call(String token) throws Exception {
        if (this.server == null) {
            start();
        }
        try (HttpClient http = HttpClient.newHttpClient()) {
            HttpRequest.Builder request =
                    HttpRequest.newBuilder(URI.create(this.server.serverURL() + "$/explain/ds"))
                               .header("Content-Type", "application/json")
                               .POST(HttpRequest.BodyPublishers.ofString(
                                       "{ \"username\": \"alice\", \"uri\": \"http://example/item\" }"));
            if (token != null) {
                request.header(LibTestsSCG.tokenHeader(), LibTestsSCG.tokenHeaderValue(token));
            }
            return http.send(request.build(), HttpResponse.BodyHandlers.ofString()).statusCode();
        }
    }

    private void start() {
        LibTestsSCG.disableInitialCompaction();
        DataService service = DataService.newBuilder(
                ABAC.authzDataset(DatasetGraphFactory.createTxnMem(), null, Labels.createLabelsStoreMem(),
                                  Label.fromText("!"), new AttributesStoreLocal())).addEndpoint(Operation.Query, "query")
                                         .build();
        this.server = SmartCacheGraph.serverBuilder().port(0).add("/ds", service).build().start();
    }

    @Test
    public void givenAuthenticationDisabled_whenExplainEnabled_thenNotServed() throws Exception {
        Properties properties = new Properties();
        properties.put(AuthConstants.ENV_JWKS_URL, AuthConstants.AUTH_DISABLED);
        properties.put(FMod_Explain.ENABLE_EXPLAIN, "true");
        Configurator.setSingleSource(new PropertiesSource(properties));

        // Was 200, with hidden data counts and labels, to anyone
        assertEquals(404, call(null));
    }

    @Test
    public void givenAuthorizationDisabled_whenExplainEnabled_thenNotServed() throws Exception {
        LibTestsSCG.setupAuthentication();
        Properties properties = LibTestsSCG.getAuthConfigurationProperties(false);
        properties.put(AuthConstants.FEATURE_FLAG_AUTHORIZATION, "false");
        properties.put(FMod_Explain.ENABLE_EXPLAIN, "true");
        Configurator.setSingleSource(new PropertiesSource(properties));

        // Anyone with a token could otherwise call it, administrator or not
        assertEquals(404, call(adminToken()));
    }

    @Test
    public void givenAuthorizationEnforced_whenExplainEnabled_thenServedToAdministrators() throws Exception {
        LibTestsSCG.setupAuthentication();
        Properties properties = LibTestsSCG.getAuthConfigurationProperties(false);
        properties.put(FMod_Explain.ENABLE_EXPLAIN, "true");
        Configurator.setSingleSource(new PropertiesSource(properties));

        assertEquals(401, call(null));
        assertEquals(200, call(adminToken()));
    }
}
