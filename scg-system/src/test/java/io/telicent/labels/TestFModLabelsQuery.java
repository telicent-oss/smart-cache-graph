package io.telicent.labels;

import io.telicent.LibTestsSCG;
import io.telicent.core.SmartCacheGraph;
import io.telicent.jena.abac.ABAC;
import io.telicent.jena.abac.core.AttributesStoreLocal;
import io.telicent.jena.abac.fuseki.SysFusekiABAC;
import io.telicent.jena.abac.labels.Label;
import io.telicent.jena.abac.labels.Labels;
import io.telicent.smart.cache.configuration.Configurator;
import io.telicent.smart.cache.configuration.sources.PropertiesSource;
import io.telicent.smart.caches.configuration.auth.AuthConstants;
import io.telicent.smart.caches.configuration.auth.policy.TelicentPermissions;
import io.telicent.smart.caches.configuration.auth.policy.TelicentRoles;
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
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The endpoint returns raw security labels, so is only served if who may call it is enforced
 */
public class TestFModLabelsQuery {

    static {
        SysFusekiABAC.init();
    }

    private FusekiServer server;

    @AfterEach
    public void cleanup() throws Exception {
        if (this.server != null) {
            this.server.stop();
        }
        LibTestsSCG.teardownAuthentication();
        Configurator.reset();
    }

    private static String token(String role) {
        return LibTestsSCG.tokenBuilder("someone")
                          .claim("roles", List.of(role))
                          .claim("permissions", List.of(TelicentPermissions.readPermission("ds")))
                          .compact();
    }

    /**
     * Asks the server for labels, starting it the first time
     *
     * @param token Token, {@code null} for none
     * @return Response status
     */
    private int call(String token) throws Exception {
        if (this.server == null) {
            LibTestsSCG.disableInitialCompaction();
            DataService service = DataService.newBuilder(
                                                     ABAC.authzDataset(DatasetGraphFactory.createTxnMem(), null,
                                                                       Labels.createLabelsStoreMem(), Label.fromText("!"),
                                                                       new AttributesStoreLocal()))
                                             .addEndpoint(Operation.Query, "query")
                                             .build();
            this.server = SmartCacheGraph.serverBuilder().port(0).add("/ds", service).build().start();
        }
        try (HttpClient http = HttpClient.newHttpClient()) {
            HttpRequest.Builder request =
                    HttpRequest.newBuilder(URI.create(this.server.serverURL() + "$/labels/ds"))
                               .header("Content-Type", "application/json")
                               .POST(HttpRequest.BodyPublishers.ofString("{ \"triples\": [] }"));
            if (token != null) {
                request.header(LibTestsSCG.tokenHeader(), LibTestsSCG.tokenHeaderValue(token));
            }
            return http.send(request.build(), HttpResponse.BodyHandlers.ofString()).statusCode();
        }
    }

    @Test
    public void givenAuthenticationDisabled_whenLabelsQueryEnabled_thenNotServed() throws Exception {
        Properties properties = new Properties();
        properties.put(AuthConstants.ENV_JWKS_URL, AuthConstants.AUTH_DISABLED);
        properties.put(FMod_LabelsQuery.ENABLE_LABELS_QUERY, "true");
        Configurator.setSingleSource(new PropertiesSource(properties));

        // Was 200, with raw labels, to anyone
        assertEquals(404, call(null));
    }

    @Test
    public void givenAuthorizationDisabled_whenLabelsQueryEnabled_thenNotServed() throws Exception {
        LibTestsSCG.setupAuthentication();
        Properties properties = LibTestsSCG.getAuthConfigurationProperties(false);
        properties.put(AuthConstants.FEATURE_FLAG_AUTHORIZATION, "false");
        properties.put(FMod_LabelsQuery.ENABLE_LABELS_QUERY, "true");
        Configurator.setSingleSource(new PropertiesSource(properties));

        // Anyone with a token could otherwise call it, administrator or not
        assertEquals(404, call(token(TelicentRoles.USER)));
    }

    @Test
    public void givenAuthorizationEnforced_whenLabelsQueryEnabled_thenServedToAdministratorsOnly() throws Exception {
        LibTestsSCG.setupAuthentication();
        Properties properties = LibTestsSCG.getAuthConfigurationProperties(false);
        properties.put(FMod_LabelsQuery.ENABLE_LABELS_QUERY, "true");
        Configurator.setSingleSource(new PropertiesSource(properties));

        assertEquals(401, call(null));
        assertEquals(403, call(token(TelicentRoles.USER)));
        assertEquals(200, call(token(TelicentRoles.ADMIN_SYSTEM)));
    }

    @Test
    public void givenEnabled_whenBuildingStartupWarning_thenStatesAdminOnly() {
        String warning = FMod_LabelsQuery.startupWarning();

        assertTrue(warning.contains("restricted to users with the " + TelicentRoles.ADMIN_SYSTEM + " role"), warning);
    }

    @Test
    public void givenNotEnforced_whenBuildingError_thenSaysNotEnabledAndWhy() {
        String error = FMod_LabelsQuery.notEnabledError();

        assertTrue(error.contains("NOT been enabled"), error);
        assertTrue(error.contains(AuthConstants.ENV_JWKS_URL), error);
        assertTrue(error.contains(AuthConstants.FEATURE_FLAG_AUTHORIZATION), error);
    }
}
