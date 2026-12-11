package io.telicent.core.auth;

import io.telicent.servlet.auth.jwt.PathExclusion;
import io.telicent.servlet.auth.jwt.servlet5.AuthenticatedHttpServletRequest;
import io.telicent.smart.caches.configuration.auth.UserInfo;
import io.telicent.smart.caches.configuration.auth.policy.Policy;
import io.telicent.smart.caches.configuration.auth.policy.TelicentPermissions;
import io.telicent.smart.caches.configuration.auth.policy.TelicentRoles;
import io.telicent.smart.caches.server.auth.roles.AuthorizationResult;
import io.telicent.smart.caches.server.auth.roles.AuthorizationStatus;
import jakarta.servlet.http.HttpServletRequest;
import org.apache.jena.fuseki.server.DataAccessPoint;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class TestServletAuthorizationEngine {

    private static final Map<PathExclusion, Policy> ROLES = new LinkedHashMap<>();
    private static final Map<PathExclusion, Policy> PERMS = new LinkedHashMap<>();

    @BeforeAll
    public static void setup() {
        // Generate an example set of policies
        DataAccessPoint knowledge = TestSCGAuthPolicyGeneration.mockDataset("/knowledge");
        DataAccessPoint catalog = TestSCGAuthPolicyGeneration.mockDataset("/catalog");
        SCG_AuthPolicy.addTelicentEndpointPolicies(ROLES, PERMS);
        SCG_AuthPolicy.addDatasetRolesPolicy(ROLES, knowledge);
        SCG_AuthPolicy.addDatasetRolesPolicy(ROLES, catalog);
        SCG_AuthPolicy.addDatasetPermissionsPolicy(PERMS, knowledge);
        SCG_AuthPolicy.addDatasetPermissionsPolicy(PERMS, catalog);
    }

    private final class InspectableServletAuthorizationEngine extends ServletAuthorizationEngine {

        /**
         * Creates a new authorization engine
         *
         * @param rolesPolicies       Roles policy mappings
         * @param permissionsPolicies Permissions policy mappings
         * @param rolesFallback       Fallback roles policy, {@link Policy#ALLOW_ALL} if not set
         * @param permissionsFallback Fallback permissions policy, {@link Policy#ALLOW_ALL} if not set
         */
        InspectableServletAuthorizationEngine(Map<PathExclusion, Policy> rolesPolicies,
                                              Map<PathExclusion, Policy> permissionsPolicies, Policy rolesFallback,
                                              Policy permissionsFallback) {
            super(rolesPolicies, permissionsPolicies, rolesFallback, permissionsFallback);
        }

        public Policy findRoles(ServletAuthorizationContext context) {
            return super.getRolesPolicy(context);
        }

        public Policy findPermissions(ServletAuthorizationContext context) {
            return super.getPermissionsPolicy(context);
        }
    }

    private InspectableServletAuthorizationEngine createEngine() {
        return new InspectableServletAuthorizationEngine(ROLES, PERMS, Policy.DENY_ALL, Policy.DENY_ALL);
    }

    private static Stream<Arguments> protectedPaths() {
        //@formatter:off
        return Stream.of(
                // Various dataset endpoints
                Arguments.of("/knowledge/", "query"),
                Arguments.of("/knowledge/", "cqrs"),
                Arguments.of("/knowledge/access/query", null),
                Arguments.of("/knowledge/access/labels", null),
                Arguments.of("/$/labels/knowledge", null),
                Arguments.of("/knowledge", null),
                // Administrative endpoints
                Arguments.of("/$/backups/create", null),
                Arguments.of("/$/backups/create", "/named-backup"),
                Arguments.of("/$/backups/restore", null),
                Arguments.of("/$/backups/restore", "/25"),
                Arguments.of("/$/backups/delete", "/25"),
                Arguments.of("/$/compactall", null)
        );
        //@formatter:on
    }

    @ParameterizedTest
    @MethodSource("protectedPaths")
    public void givenRequestToProtectedPath_whenFindingPolicy_thenNonFallbackPolicyIsFound(String servletPath,
                                                                                           String pathInfo) {
        // Given
        ServletAuthorizationContext context = prepareContext(servletPath, pathInfo);
        InspectableServletAuthorizationEngine engine = createEngine();

        // When
        Policy roles = engine.findRoles(context);
        Policy permissions = engine.findPermissions(context);

        // Then
        Assertions.assertNotNull(roles);
        Assertions.assertNotNull(permissions);
        Assertions.assertNotEquals(Policy.DENY_ALL, roles);
        Assertions.assertNotEquals(Policy.DENY_ALL, permissions);
    }

    private static ServletAuthorizationContext prepareContext(String servletPath, String pathInfo) {
        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getServletPath()).thenReturn(servletPath);
        when(request.getPathInfo()).thenReturn(pathInfo);
        return new ServletAuthorizationContext(request);
    }

    private static Stream<Arguments> otherPaths() {
        //@formatter:off
        return Stream.of(
                // Health/version endpoints have no policy because in normal use they're excluded from Authentication
                // so AuthZ would never apply anyway
                Arguments.of("/$/ping", null),
                Arguments.of("/version-info", null),
                // Some random unrecognised paths
                Arguments.of(null, "/no-such-path"),
                Arguments.of(null, "/deeply/nested/path/to/nothing.txt"),
                // Blank endpoint under a dataset
                Arguments.of("/knowledge/", null),
                // Unknown endpoint under a dataset
                Arguments.of("/knowledge/", "unknown"));
        //@formatter:on
    }

    @ParameterizedTest
    @MethodSource("otherPaths")
    public void givenRequestToOtherPaths_whenFindingPolicy_thenFallbackPolicyIsFound(String servletPath,
                                                                                     String pathInfo) {
        // Given
        ServletAuthorizationContext context = prepareContext(servletPath, pathInfo);
        InspectableServletAuthorizationEngine engine = createEngine();

        // When
        Policy roles = engine.findRoles(context);
        Policy permissions = engine.findPermissions(context);

        // Then
        Assertions.assertNotNull(roles);
        Assertions.assertNotNull(permissions);
        Assertions.assertEquals(Policy.DENY_ALL, roles);
        Assertions.assertEquals(Policy.DENY_ALL, permissions);
    }

    @ParameterizedTest
    @ValueSource(strings = { "knowledge", "catalog" })
    public void givenAccessLabelsPath_whenFindingPolicy_thenDefaultRolesAndDatasetReadPermissionRequired(
            String datasetName) {
        // Given
        ServletAuthorizationContext context = prepareContext("/" + datasetName + "/access/labels", null);
        InspectableServletAuthorizationEngine engine = createEngine();

        // When
        Policy roles = engine.findRoles(context);
        Policy permissions = engine.findPermissions(context);

        // Then
        Assertions.assertEquals(SCG_AuthPolicy.DEFAULT_ROLES, roles);
        Assertions.assertArrayEquals(new String[] { TelicentPermissions.readPermission(datasetName) },
                                     permissions.values());
    }

    @Test
    public void givenSuffixedDeletePath_whenFindingPermissions_thenDeletePolicyIsFound() {
        // Given
        ServletAuthorizationContext context = prepareContext("/$/backups/delete", "/25");
        InspectableServletAuthorizationEngine engine = createEngine();

        // When
        Policy permissions = engine.findPermissions(context);

        // Then
        Assertions.assertArrayEquals(SCG_AuthPolicy.BACKUP_DELETE.values(), permissions.values());
    }

    private static ServletAuthorizationContext prepareAuthenticatedContext(String servletPath, String role,
                                                                           List<String> permissions) {
        AuthenticatedHttpServletRequest request = mock(AuthenticatedHttpServletRequest.class);
        when(request.getServletPath()).thenReturn(servletPath);
        when(request.getPathInfo()).thenReturn(null);
        when(request.isUserInRole(anyString())).thenReturn(false);
        when(request.isUserInRole(role)).thenReturn(true);
        when(request.getAttribute(UserInfo.class.getCanonicalName())).thenReturn(
                UserInfo.builder().permissions(permissions).build());
        return new ServletAuthorizationContext(request);
    }

    @ParameterizedTest
    @ValueSource(strings = { "knowledge", "catalog" })
    public void givenUserRoleOnly_whenAccessingLabelsQuery_thenDenied(String datasetName) {
        // Given
        ServletAuthorizationContext context =
                prepareAuthenticatedContext("/$/labels/" + datasetName, TelicentRoles.USER,
                                            List.of(TelicentPermissions.readPermission(datasetName)));
        InspectableServletAuthorizationEngine engine = createEngine();

        // When
        AuthorizationResult result = engine.authorize(context);

        // Then
        Assertions.assertEquals(AuthorizationStatus.DENIED, result.status());
    }

    @ParameterizedTest
    @ValueSource(strings = { "knowledge", "catalog" })
    public void givenAdminSystemRole_whenAccessingLabelsQuery_thenAllowed(String datasetName) {
        // Given
        ServletAuthorizationContext context =
                prepareAuthenticatedContext("/$/labels/" + datasetName, TelicentRoles.ADMIN_SYSTEM,
                                            List.of(TelicentPermissions.readPermission(datasetName)));
        InspectableServletAuthorizationEngine engine = createEngine();

        // When
        AuthorizationResult result = engine.authorize(context);

        // Then
        Assertions.assertEquals(AuthorizationStatus.ALLOWED, result.status());
    }

    @ParameterizedTest
    @ValueSource(strings = { "knowledge", "catalog" })
    public void givenAdminSystemRoleWithoutReadPermission_whenAccessingLabelsQuery_thenDenied(String datasetName) {
        // Given
        // Role and permission policies must both pass, so the admin role alone is not enough
        ServletAuthorizationContext context =
                prepareAuthenticatedContext("/$/labels/" + datasetName, TelicentRoles.ADMIN_SYSTEM, List.of());
        InspectableServletAuthorizationEngine engine = createEngine();

        // When
        AuthorizationResult result = engine.authorize(context);

        // Then
        Assertions.assertEquals(AuthorizationStatus.DENIED, result.status());
    }

    @ParameterizedTest
    @ValueSource(strings = { "knowledge", "catalog" })
    public void givenUserRoleOnly_whenAccessingAccessLabels_thenAllowed(String datasetName) {
        // Given
        ServletAuthorizationContext context =
                prepareAuthenticatedContext("/" + datasetName + "/access/labels", TelicentRoles.USER,
                                            List.of(TelicentPermissions.readPermission(datasetName)));
        InspectableServletAuthorizationEngine engine = createEngine();

        // When
        AuthorizationResult result = engine.authorize(context);

        // Then
        Assertions.assertEquals(AuthorizationStatus.ALLOWED, result.status());
    }
}
