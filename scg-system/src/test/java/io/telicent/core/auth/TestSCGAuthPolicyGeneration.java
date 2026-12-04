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

import io.telicent.core.CQRS;
import io.telicent.core.runtime.GraphOperation;
import io.telicent.servlet.auth.jwt.PathExclusion;
import io.telicent.smart.caches.configuration.auth.policy.Policy;
import io.telicent.smart.caches.configuration.auth.policy.PolicyKind;
import io.telicent.smart.caches.configuration.auth.policy.TelicentPermissions;
import org.apache.commons.lang3.ArrayUtils;
import io.telicent.core.runtime.GraphDatasetHandle;
import io.telicent.core.runtime.GraphService;
import io.telicent.core.runtime.GraphEndpoint;
import io.telicent.core.runtime.GraphOperation;
import org.apache.jena.sys.JenaSystem;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class TestSCGAuthPolicyGeneration {

    static {
        JenaSystem.init();
    }

    protected static final GraphOperation CUSTOM_OP = GraphOperation.alloc("https.//example.org/custom-op", "custom", "custom");

    @Test
    void directGraphPermissionsDoNotWeakenFixedEndpointPolicies() {
        var dataset=org.apache.jena.query.DatasetFactory.createTxnMem();
        try {
            GraphService service=GraphService.newBuilder(dataset.asDatasetGraph())
                    .addEndpoint(GraphOperation.GSP_Direct_R)
                    .addEndpoint(GraphOperation.Upload,"upload")
                    .addEndpoint(CUSTOM_OP,"custom").build();
            GraphDatasetHandle dap=new GraphDatasetHandle("/knowledge",service);
            Map<PathExclusion,Policy> roles=new LinkedHashMap<>(), permissions=new LinkedHashMap<>();
            SCG_AuthPolicy.addDatasetRolesPolicy(roles,dap);
            SCG_AuthPolicy.addDatasetPermissionsPolicy(permissions,dap);
            verifyMatchingPolicy(permissions,"/knowledge/graphs/example",PolicyKind.REQUIRE_ALL,"api.knowledge.read");
            Assertions.assertEquals(1,findMatchingPolicy(permissions,"/knowledge/graphs/example").values().length);
            verifyMatchingPolicy(permissions,"/knowledge/upload",PolicyKind.REQUIRE_ALL,"api.knowledge.read","api.knowledge.write");
            Assertions.assertEquals(Policy.DENY_ALL,findMatchingPolicy(permissions,"/knowledge/custom"));
            Assertions.assertEquals(Policy.DENY_ALL,findMatchingPolicy(roles,"/knowledge/custom"));
            Assertions.assertEquals(SCG_AuthPolicy.DEFAULT_ROLES,findMatchingPolicy(roles,"/knowledge/graphs/example"));
        } finally { dataset.close(); }
    }

    public static GraphDatasetHandle mockDataset(String datasetName) {
        GraphDatasetHandle dap = mock(GraphDatasetHandle.class);
        when(dap.getName()).thenReturn(datasetName);
        List<GraphEndpoint> endpoints = new ArrayList<>();
        endpoints.add(GraphEndpoint.create(GraphOperation.Query, "query"));
        endpoints.add(GraphEndpoint.create(GraphOperation.Upload, "upload"));
        endpoints.add(GraphEndpoint.create(GraphOperation.GRAPHQL, "graphql"));
        endpoints.add(GraphEndpoint.create(CQRS.Vocab.operationUpdateCQRS, "cqrs"));
        endpoints.add(GraphEndpoint.create(CUSTOM_OP, "custom"));
        GraphService ds = mock(GraphService.class);
        when(ds.getEndpoints()).thenReturn(endpoints);
        when(dap.getDataService()).thenReturn(ds);
        return dap;
    }

    private void verifyPermissions(Map<PathExclusion, Policy> policies, String path, String... expected) {
        PathExclusion pathExclusion = new PathExclusion(path);
        Policy policy = policies.get(pathExclusion);
        Assertions.assertNotNull(policy, "Missing expected policy for path " + path);
        Assertions.assertEquals(PolicyKind.REQUIRE_ALL, policy.kind());
        for (String permission : expected) {
            Assertions.assertTrue(ArrayUtils.contains(policy.values(), permission),
                                  "Missing expected permission " + permission + " for path " + path);
        }
    }

    /**
     * Verifies the policy that applies to a concrete request path, which may come from a wildcard path pattern
     */
    private Policy findMatchingPolicy(Map<PathExclusion, Policy> policies, String path) {
        Policy policy = policies.entrySet()
                                .stream()
                                .filter(e -> e.getKey().matches(path))
                                .map(Map.Entry::getValue)
                                .findFirst()
                                .orElse(null);
        Assertions.assertNotNull(policy, "No policy matches path " + path);
        return policy;
    }

    private void verifyMatchingPolicy(Map<PathExclusion, Policy> policies, String path, PolicyKind kind,
                                      String... expected) {
        Policy policy = findMatchingPolicy(policies, path);
        Assertions.assertEquals(kind, policy.kind());
        for (String value : expected) {
            Assertions.assertTrue(ArrayUtils.contains(policy.values(), value),
                                  "Missing expected value " + value + " for path " + path);
        }
    }

    private void verifyNoPolicy(Map<PathExclusion, Policy> policies, String path) {
        PathExclusion pathExclusion = new PathExclusion(path);
        Policy policy = policies.get(pathExclusion);
        Assertions.assertNull(policy, "No policy expected for path " + path);
    }

    private void verifyDatasetPermissions(Map<PathExclusion, Policy> policies, String datasetName) {
        // Permissions available on a dataset
        String readPermission = TelicentPermissions.readPermission(datasetName);
        String writePermission = TelicentPermissions.writePermission(datasetName);
        String compactPermission = TelicentPermissions.compactPermission(datasetName);

        // Verify permissions generated for defined endpoints
        verifyPermissions(policies, "/" + datasetName + "/query", readPermission);
        verifyPermissions(policies, "/" + datasetName + "/upload", readPermission, writePermission);
        verifyPermissions(policies, "/" + datasetName + "/graphql", readPermission);
        verifyPermissions(policies, "/" + datasetName + "/cqrs", readPermission, writePermission);
        verifyNoPolicy(policies, "/" + datasetName + "/custom");
        verifyPermissions(policies, "/" + datasetName, readPermission, writePermission);

        // Verify permissions generated for Telicent custom endpoints
        verifyPermissions(policies, "/" + datasetName + "/access/*", readPermission);
        verifyMatchingPolicy(policies, "/" + datasetName + "/access/labels", PolicyKind.REQUIRE_ALL, readPermission);
        verifyPermissions(policies, "/$/labels/" + datasetName, readPermission);
        verifyPermissions(policies, "/$/compact/" + datasetName, compactPermission);
        verifyPermissions(policies, "/$/compaction/jobs/" + datasetName, compactPermission);
        verifyPermissions(policies, "/$/compaction/jobs/" + datasetName + "/*", compactPermission);
    }

    private void verifyRoles(Map<PathExclusion, Policy> policies, String path, String... expected) {
        PathExclusion pathExclusion = new PathExclusion(path);
        Policy policy = policies.get(pathExclusion);
        Assertions.assertNotNull(policy, "Missing expected policy for path " + path);
        Assertions.assertEquals(PolicyKind.REQUIRE_ANY, policy.kind());
        for (String role : expected) {
            Assertions.assertTrue(ArrayUtils.contains(policy.values(), role),
                                  "Missing expected role " + role + " for path " + path);
        }
    }

    private void verifyDatasetRoles(Map<PathExclusion, Policy> policies, String datasetName) {
        // Verify roles generated from defined endpoints
        verifyRoles(policies, "/" + datasetName + "/query", SCG_AuthPolicy.DEFAULT_ROLES.values());
        verifyRoles(policies, "/" + datasetName + "/upload", SCG_AuthPolicy.DEFAULT_ROLES.values());
        verifyRoles(policies, "/" + datasetName + "/graphql", SCG_AuthPolicy.DEFAULT_ROLES.values());
        verifyRoles(policies, "/" + datasetName + "/cqrs", SCG_AuthPolicy.DEFAULT_ROLES.values());
        verifyNoPolicy(policies, "/" + datasetName + "/custom");
        verifyRoles(policies, "/" + datasetName, SCG_AuthPolicy.DEFAULT_ROLES.values());

        // Verify roles generated for Telicent custom endpoints
        verifyRoles(policies, "/" + datasetName + "/access/*", SCG_AuthPolicy.DEFAULT_ROLES.values());
        verifyMatchingPolicy(policies, "/" + datasetName + "/access/labels", PolicyKind.REQUIRE_ANY,
                             SCG_AuthPolicy.DEFAULT_ROLES.values());
        verifyRoles(policies, "/$/labels/" + datasetName, SCG_AuthPolicy.DEFAULT_ROLES.values());
        verifyRoles(policies, "/$/compact/" + datasetName, SCG_AuthPolicy.ADMIN_ROLES.values());
        verifyRoles(policies, "/$/compaction/jobs/" + datasetName, SCG_AuthPolicy.ADMIN_ROLES.values());
        verifyRoles(policies, "/$/compaction/jobs/" + datasetName + "/*", SCG_AuthPolicy.ADMIN_ROLES.values());
    }

    @Test
    public void givenBasicDataset_whenGeneratingPolicy_thenExpectedPoliciesGenerated() {
        // Given
        GraphDatasetHandle dap = mockDataset("/knowledge");

        // When
        Map<PathExclusion, Policy> roles = new HashMap<>();
        Map<PathExclusion, Policy> perms = new HashMap<>();
        SCG_AuthPolicy.addDatasetRolesPolicy(roles, dap);
        SCG_AuthPolicy.addDatasetPermissionsPolicy(perms, dap);

        // Then
        verifyDatasetRoles(roles, "knowledge");
        verifyDatasetPermissions(perms, "knowledge");
        // NB - The /$/compactall permissions are dynamically built based upon all the registered datasets so in this
        //      case will only have one permission required
        verifyPermissions(perms, "/$/compactall", TelicentPermissions.compactPermission("knowledge"));
        verifyPermissions(perms, "/$/compaction/jobs/all", TelicentPermissions.compactPermission("knowledge"));
        verifyPermissions(perms, "/$/compaction/jobs/all/*", TelicentPermissions.compactPermission("knowledge"));
    }

    @Test
    public void givenMultipleDatasets_whenGeneratingPolicy_thenSeparatePoliciesGenerated() {
        // Given
        GraphDatasetHandle knowledge = mockDataset("/knowledge");
        GraphDatasetHandle catalog = mockDataset("/catalog");

        // When
        Map<PathExclusion, Policy> roles = new HashMap<>();
        Map<PathExclusion, Policy> perms = new HashMap<>();
        SCG_AuthPolicy.addDatasetRolesPolicy(roles, knowledge);
        SCG_AuthPolicy.addDatasetPermissionsPolicy(perms, knowledge);
        SCG_AuthPolicy.addDatasetRolesPolicy(roles, catalog);
        SCG_AuthPolicy.addDatasetPermissionsPolicy(perms, catalog);

        // Then
        verifyDatasetRoles(roles, "knowledge");
        verifyDatasetPermissions(perms, "knowledge");
        verifyDatasetRoles(roles, "catalog");
        verifyDatasetPermissions(perms, "catalog");
        // NB - The /$/compactall permissions are dynamically built based upon all the registered datasets
        verifyPermissions(perms, "/$/compactall", TelicentPermissions.compactPermission("knowledge"),
                          TelicentPermissions.compactPermission("catalog"));
        verifyPermissions(perms, "/$/compaction/jobs/all", TelicentPermissions.compactPermission("knowledge"),
                          TelicentPermissions.compactPermission("catalog"));
        verifyPermissions(perms, "/$/compaction/jobs/all/*", TelicentPermissions.compactPermission("knowledge"),
                          TelicentPermissions.compactPermission("catalog"));
    }

    @Test
    public void givenDatasetNameWithoutLeadingSlash_whenGeneratingPolicy_thenExpectedPoliciesGenerated() {
        // Given
        GraphDatasetHandle dap = mockDataset("knowledge");

        // When
        Map<PathExclusion, Policy> roles = new HashMap<>();
        Map<PathExclusion, Policy> perms = new HashMap<>();
        SCG_AuthPolicy.addDatasetRolesPolicy(roles, dap);
        SCG_AuthPolicy.addDatasetPermissionsPolicy(perms, dap);

        // Then
        verifyDatasetRoles(roles, "knowledge");
        verifyDatasetPermissions(perms, "knowledge");
    }

    @Test
    public void givenEmptyPolicies_whenGeneratingStaticTelicentPolicy_thenExpectedPoliciesGenerated() {
        // Given
        Map<PathExclusion, Policy> roles = new HashMap<>();
        Map<PathExclusion, Policy> perms = new HashMap<>();

        // When
        SCG_AuthPolicy.addTelicentEndpointPolicies(roles, perms);

        // Then
        Assertions.assertFalse(roles.isEmpty());
        Assertions.assertFalse(perms.isEmpty());
        verifyRoles(roles, "/$/compactall", SCG_AuthPolicy.ADMIN_ROLES.values());
        verifyRoles(roles, "/$/compaction/jobs/all", SCG_AuthPolicy.ADMIN_ROLES.values());
        verifyRoles(roles, "/$/compaction/jobs/all/*", SCG_AuthPolicy.ADMIN_ROLES.values());
        // NB - Permissions for /$/compactall are dynamically built based on the datasets so will be undefined in this
        //      case
        verifyNoPolicy(perms, "/$/compactall");
        verifyNoPolicy(perms, "/$/compaction/jobs/all");
        verifyNoPolicy(perms, "/$/compaction/jobs/all/*");
        verifyRoles(roles, "/$/backups/*", SCG_AuthPolicy.ADMIN_ROLES.values());
        verifyPermissions(perms, "/$/backups/create", SCG_AuthPolicy.BACKUP_CREATE.values());
        verifyPermissions(perms, "/$/backups/create/*", SCG_AuthPolicy.BACKUP_CREATE.values());
        verifyPermissions(perms, "/$/backups/delete", SCG_AuthPolicy.BACKUP_DELETE.values());
        verifyPermissions(perms, "/$/backups/delete/*", SCG_AuthPolicy.BACKUP_DELETE.values());
        verifyPermissions(perms, "/$/backups/restore", SCG_AuthPolicy.BACKUP_RESTORE.values());
        verifyPermissions(perms, "/$/backups/restore/*", SCG_AuthPolicy.BACKUP_RESTORE.values());
        verifyPermissions(perms, "/$/backups/*", SCG_AuthPolicy.BACKUP_READ_ONLY.values());
    }

    /**
     * The backup policies overlap - every one of them also matches the {@code /$/backups/*} catch all - and
     * {@link ServletAuthorizationEngine} resolves that by taking the first match from an insertion ordered map. This
     * pins down what that actually resolves to, in particular that the read-only restore state endpoints land on
     * {@code backup.read} rather than acquiring a stricter permission than the {@code /$/backups/jobs} endpoint that
     * reports the very same records.
     */
    @Test
    public void givenOverlappingBackupPolicies_whenResolvingAPath_thenTheMostSpecificOneWins() {
        Map<PathExclusion, Policy> roles = new LinkedHashMap<>();
        Map<PathExclusion, Policy> perms = new LinkedHashMap<>();

        SCG_AuthPolicy.addTelicentEndpointPolicies(roles, perms);

        Assertions.assertSame(SCG_AuthPolicy.BACKUP_RESTORE, firstMatch(perms, "/$/backups/restore/1/ds"));
        // The restore state endpoints are read-only, and report exactly what /$/backups/jobs reports, so they must
        // resolve to the same permission it does rather than a stricter one that would protect nothing
        Assertions.assertSame(SCG_AuthPolicy.BACKUP_READ_ONLY, firstMatch(perms, "/$/backups/restore-state"));
        Assertions.assertSame(SCG_AuthPolicy.BACKUP_READ_ONLY, firstMatch(perms, "/$/backups/restore-state/ds"));
        Assertions.assertSame(SCG_AuthPolicy.BACKUP_READ_ONLY, firstMatch(perms, "/$/backups/jobs"));
        Assertions.assertSame(SCG_AuthPolicy.BACKUP_READ_ONLY, firstMatch(perms, "/$/backups/list"));
    }

    private static Policy firstMatch(Map<PathExclusion, Policy> policies, String path) {
        return policies.entrySet()
                       .stream()
                       .filter(entry -> entry.getKey().matches(path))
                       .map(Map.Entry::getValue)
                       .findFirst()
                       .orElse(null);
    }
}
