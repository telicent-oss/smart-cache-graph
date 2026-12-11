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

    private static void configure(String jwksUrl, String authzFlag) {
        Properties properties = new Properties();
        properties.put(AuthConstants.ENV_JWKS_URL, jwksUrl);
        if (authzFlag != null) {
            //noinspection removal
            properties.put(AuthConstants.FEATURE_FLAG_AUTHORIZATION, authzFlag);
        }
        Configurator.setSingleSource(new PropertiesSource(properties));
    }

    @Test
    public void givenAuthEnabled_whenBuildingStartupWarning_thenStatesAdminOnly() {
        // Given
        configure("https://example.org/jwks.json", null);

        // When
        String warning = FMod_LabelsQuery.startupWarning();

        // Then
        assertTrue(warning.contains("restricted to users with the " + TelicentRoles.ADMIN_SYSTEM + " role"), warning);
    }

    @Test
    public void givenJwtAuthDisabled_whenBuildingStartupWarning_thenStatesEndpointIsOpen() {
        // Given
        configure(AuthConstants.AUTH_DISABLED, null);

        // When
        String warning = FMod_LabelsQuery.startupWarning();

        // Then
        assertTrue(warning.contains("anyone who can reach the server"), warning);
        assertFalse(warning.contains(TelicentRoles.ADMIN_SYSTEM), warning);
    }

    @Test
    public void givenAuthzDisabled_whenBuildingStartupWarning_thenStatesAnyAuthenticatedUser() {
        // Given
        configure("https://example.org/jwks.json", "false");

        // When
        String warning = FMod_LabelsQuery.startupWarning();

        // Then
        assertTrue(warning.contains("any authenticated user"), warning);
        assertFalse(warning.contains(TelicentRoles.ADMIN_SYSTEM), warning);
    }
}
