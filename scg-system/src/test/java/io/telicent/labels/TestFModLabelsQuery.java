package io.telicent.labels;

import io.telicent.smart.cache.configuration.Configurator;
import io.telicent.smart.cache.configuration.sources.PropertiesSource;
import io.telicent.smart.caches.configuration.auth.AuthConstants;
import io.telicent.smart.caches.configuration.auth.policy.TelicentRoles;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class TestFModLabelsQuery {

    @AfterEach
    public void cleanup() {
        Configurator.reset();
    }

    private static void configure(String jwksUrl) {
        Properties properties = new Properties();
        properties.put(AuthConstants.ENV_JWKS_URL, jwksUrl);
        Configurator.setSingleSource(new PropertiesSource(properties));
    }

    @Test
    public void givenAuthEnabled_whenBuildingStartupWarning_thenStatesAdminOnly() {
        // Given
        configure("https://example.org/jwks.json");

        // When
        String warning = FMod_LabelsQuery.startupWarning();

        // Then
        assertTrue(warning.contains("restricted to users with the " + TelicentRoles.ADMIN_SYSTEM + " role"), warning);
    }

    @Test
    public void givenJwtAuthDisabled_whenBuildingStartupWarning_thenStatesEndpointIsOpen() {
        // Given
        configure(AuthConstants.AUTH_DISABLED);

        // When
        String warning = FMod_LabelsQuery.startupWarning();

        // Then
        assertTrue(warning.contains("anyone who can reach the server"), warning);
        assertFalse(warning.contains(TelicentRoles.ADMIN_SYSTEM), warning);
    }
}
