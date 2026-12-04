/*
 *  Copyright (c) Telicent Ltd.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package io.telicent.core.auth;

import io.telicent.servlet.auth.jwt.PathExclusion;
import io.telicent.smart.caches.configuration.auth.policy.Policy;
import io.telicent.smart.caches.configuration.auth.policy.TelicentPermissions;
import jakarta.servlet.http.HttpServletRequest;
import io.telicent.core.runtime.GraphDatasetHandle;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Stream;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class TestServletAuthorizationEngine {

    private static final Map<PathExclusion, Policy> ROLES = new LinkedHashMap<>();
    private static final Map<PathExclusion, Policy> PERMS = new LinkedHashMap<>();

    @BeforeAll
    public static void setup() {
        // Generate an example set of policies
        GraphDatasetHandle knowledge = TestSCGAuthPolicyGeneration.mockDataset("/knowledge");
        GraphDatasetHandle catalog = TestSCGAuthPolicyGeneration.mockDataset("/catalog");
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

    @Test
    void parentDirectReadPolicyCannotOverrideChildDatasetPermissions() {
        Map<PathExclusion,Policy> policies=new LinkedHashMap<>();
        policies.put(new PathExclusion("/knowledge/*"),Policy.requireAll("permissions","api.knowledge.read"));
        Policy childWrite=Policy.requireAll("permissions","api.child.read","api.child.write");
        policies.put(new PathExclusion("/knowledge/child/upload"),childWrite);
        Policy childRead=Policy.requireAll("permissions","api.child.read");
        policies.put(new PathExclusion("/knowledge/child/*"),childRead);
        var engine=new InspectableServletAuthorizationEngine(Map.of(),policies,Policy.DENY_ALL,Policy.DENY_ALL);
        var request=mock(HttpServletRequest.class);
        when(request.getServletPath()).thenReturn("/knowledge");
        when(request.getPathInfo()).thenReturn("/child/upload");
        Assertions.assertEquals(childWrite,engine.findPermissions(new ServletAuthorizationContext(request)));
        when(request.getPathInfo()).thenReturn("/child/graphs/example");
        Assertions.assertEquals(childRead,engine.findPermissions(new ServletAuthorizationContext(request)));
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
}
