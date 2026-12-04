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

import io.telicent.servlet.auth.jwt.PathExclusion;
import io.telicent.smart.caches.configuration.auth.policy.Policy;
import io.telicent.smart.caches.configuration.auth.policy.TelicentPermissions;
import io.telicent.smart.caches.configuration.auth.policy.TelicentRoles;
import org.apache.commons.lang3.Strings;
import io.telicent.core.runtime.GraphLog;
import io.telicent.core.runtime.GraphDatasetHandle;
import io.telicent.core.runtime.GraphEndpoint;
import io.telicent.core.runtime.GraphOperation;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Helper class for generating authorization policies from a dynamically configured SCG instance
 */
public class SCG_AuthPolicy {

    // repeated policy literals
    private static final String PERMISSIONS = "permissions";
    private static final String COMPACTION_JOBS_PATH = "/$/compaction/jobs/";

    /**
     * Default roles policy applied to all recognised dataset endpoints
     */
    public static final Policy DEFAULT_ROLES = Policy.requireAny("roles", TelicentRoles.USER, TelicentRoles.ADMIN_SYSTEM);
    /**
     * Admin roles policy applied to admin only endpoints
     */
    public static final Policy ADMIN_ROLES = Policy.requireAny("roles", TelicentRoles.ADMIN_SYSTEM);
    /**
     * Permissions policy for backup related read-only endpoints
     */
    public static final Policy BACKUP_READ_ONLY = Policy.requireAll(PERMISSIONS, TelicentPermissions.Backup.READ);
    /**
     * Permissions policy for backup creation endpoint
     */
    public static final Policy BACKUP_CREATE = Policy.requireAll(PERMISSIONS, TelicentPermissions.Backup.WRITE);
    /**
     * Permissions policy for backup restore endpoint
     */
    public static final Policy BACKUP_RESTORE = Policy.requireAll(PERMISSIONS, TelicentPermissions.Backup.RESTORE);
    /**
     * Permissions policy for backup delete endpoint
     */
    public static final Policy BACKUP_DELETE = Policy.requireAll(PERMISSIONS, TelicentPermissions.Backup.DELETE);

    /**
     * Known SC Graph operations (either Core, or from Telicent modules) that are read-only operations
     */
    //@formatter:off
    public static final Set<GraphOperation> READ_OPERATIONS;
    static {
        Set<GraphOperation> ops = new HashSet<>(Set.of(GraphOperation.Query,
                   GraphOperation.GSP_R,
                   GraphOperation.GSP_Direct_R,
                   GraphOperation.PREFIXES_R,
                   GraphOperation.Shacl,
                   GraphOperation.GRAPHQL));
        READ_OPERATIONS = Set.copyOf(ops);
    }
    //@formatter:on
    /**
     * Known SC Graph operations (either Core, or from Telicent modules) that are read/write operations
     */
    //@formatter:off
    public static final Set<GraphOperation> READ_WRITE_OPERATIONS;
    static {
        Set<GraphOperation> ops = new HashSet<>(Set.of(GraphOperation.Update,
                   GraphOperation.GSP_RW,
                   GraphOperation.Upload,
                   GraphOperation.Patch,
                   CQRS.Vocab.operationUpdateCQRS));
        READ_WRITE_OPERATIONS = Set.copyOf(ops);
    }
    //@formatter:on

    /**
     * Private constructor as class only provides static helper methods
     */
    private SCG_AuthPolicy() {
    }

    /**
     * Generates the set of roles based authorization policies that should apply to the dataset represented by the given
     * data access point
     *
     * @param policies Policies to populate
     * @param dap      Data Access Point
     */
    public static void addDatasetRolesPolicy(Map<PathExclusion, Policy> policies, GraphDatasetHandle dap) {
        // Auto-generate policies based on configured endpoint operations
        addPolicies(policies, dap, SCG_AuthPolicy::rolesPolicyForOperation);

        // Also add policy for the custom /<dataset>/access/* endpoints AccessEndpoints adds
        addPolicy(policies, getPathPrefix(dap) + "access/*", DEFAULT_ROLES);

        // Labels Query - /$/labels/<dataset>
        // Default roles
        String datasetName = Strings.CI.removeStart(dap.getName(), "/");
        addPolicy(policies, "/$/labels/" + datasetName, DEFAULT_ROLES);

        // Compact endpoint for this dataset
        addPolicy(policies, "/$/compact/" + datasetName, ADMIN_ROLES);
        addPolicy(policies, COMPACTION_JOBS_PATH + datasetName, ADMIN_ROLES);
        addPolicy(policies, COMPACTION_JOBS_PATH + datasetName + "/*", ADMIN_ROLES);

        // SC Graph will also capture requests to the root dataset path and try to dynamically route them based on the
        // request method and body, allow this provided users have the default roles
        addPolicy(policies, "/" + datasetName, DEFAULT_ROLES);
        if(dap.getDataService().getOperations().contains(GraphOperation.GSP_Direct_R)) {
            addPolicy(policies, getPathPrefix(dap)+"*", DEFAULT_ROLES);
        }
    }

    /**
     * Generates the set of permissions based authorization policies that should apply to the dataset represented by the
     * given data access point
     *
     * @param policies Policies to populate
     * @param dap      Data Access Point
     */
    public static void addDatasetPermissionsPolicy(Map<PathExclusion, Policy> policies, GraphDatasetHandle dap) {
        // Auto-generate policies based on configured endpoint operations
        addPolicies(policies, dap, SCG_AuthPolicy::permissionsPolicyForOperation);

        String datasetName = Strings.CI.removeStart(dap.getName(), "/");

        // Also add policy for the custom /<dataset>/access/* endpoints AccessEndpoints adds
        addPolicy(policies, getPathPrefix(dap) + "access/*", readPermissions(datasetName));

        // Labels Query - /$/labels/<dataset>
        // Dataset read permissions
        addPolicy(policies, "/$/labels/" + datasetName, readPermissions(datasetName));

        // Compact endpoints
        Policy compactPolicy =
                Policy.requireAll(PERMISSIONS, TelicentPermissions.compactPermission(datasetName));
        addPolicy(policies, "/$/compact/" + datasetName, compactPolicy);
        addPolicy(policies, COMPACTION_JOBS_PATH + datasetName, compactPolicy);
        addPolicy(policies, COMPACTION_JOBS_PATH + datasetName + "/*", compactPolicy);
        addOrUpdatePolicy(policies, "/$/compactall", compactPolicy);
        addOrUpdatePolicy(policies, "/$/compaction/jobs/all", compactPolicy);
        addOrUpdatePolicy(policies, "/$/compaction/jobs/all/*", compactPolicy);

        // SC Graph will also capture requests to the root dataset path and try to dynamically route them based on the
        // request method and body, since we won't know what kind of request is arriving in advance have to enforce both
        // read and write permissions for this
        addPolicy(policies, "/" + datasetName, readWritePermissions(datasetName));
        // Direct graph names may have arbitrary suffixes. Keep this fallback after the fixed endpoint policies.
        if(dap.getDataService().getOperations().contains(GraphOperation.GSP_Direct_R)) {
            addPolicy(policies, getPathPrefix(dap)+"*", readPermissions(datasetName));
        }
    }

    private static void addPolicies(Map<PathExclusion, Policy> policies, GraphDatasetHandle dap,
                                    PolicyGenerator generator) {
        String pathPrefix = getPathPrefix(dap);
        for (GraphEndpoint endpoint : dap.getDataService().getEndpoints()) {
            GraphOperation op = endpoint.getOperation();
            String epName = endpoint.getName();
            Policy policy = null;
            if (op != null) {
                policy = generator.generate(dap.getName(), op, epName);
            }
            if(policy==null && dap.getDataService().getOperations().contains(GraphOperation.GSP_Direct_R)) {
                // An unknown configured operation must not inherit the direct-read wildcard policy.
                policy=Policy.DENY_ALL;
            }

            if (policy != null) {
                addPolicy(policies, pathPrefix + epName, policy);
            }
        }
    }

    private static String getPathPrefix(GraphDatasetHandle dap) {
        String datasetName = dap.getName();
        StringBuilder prefix = new StringBuilder();
        if (!Strings.CI.startsWith(datasetName, "/")) {
            prefix.append("/");
        }
        prefix.append(datasetName);
        if (!Strings.CI.endsWith(datasetName, "/")) {
            prefix.append("/");
        }
        return prefix.toString();
    }

    /**
     * Adds all the policies for static Telicent endpoints that are not dataset specific
     *
     * @param roles Roles policies to populate
     * @param perms Permissions policies to populate
     */
    public static void addTelicentEndpointPolicies(Map<PathExclusion, Policy> roles, Map<PathExclusion, Policy> perms) {
        // NB - PathExclusion treats regex metacharacters as literals, so path patterns like "/$/..." are safe as-is.

        // Compact All - /$/compactall
        addPolicy(roles, "/$/compactall", ADMIN_ROLES);
        addPolicy(roles, "/$/compaction/jobs/all", ADMIN_ROLES);
        addPolicy(roles, "/$/compaction/jobs/all/*", ADMIN_ROLES);

        // Backup/Restore - /$/backups/*
        // All endpoints require an administrator role
        // Endpoints require either backup.read and backup.write permissions as appropriate
        addPolicy(roles, "/$/backups/*", ADMIN_ROLES);
        addPolicy(perms, "/$/backups/create", BACKUP_CREATE);
        addPolicy(perms, "/$/backups/create/*", BACKUP_CREATE);
        addPolicy(perms, "/$/backups/delete", BACKUP_DELETE);
        addPolicy(perms, "/$/backups/delete/*", BACKUP_DELETE);
        addPolicy(perms, "/$/backups/restore", BACKUP_RESTORE);
        addPolicy(perms, "/$/backups/restore/*", BACKUP_RESTORE);
        addPolicy(perms, "/$/backups/*", BACKUP_READ_ONLY);
    }

    /**
     * Adds a policy to the policies map, also logging what was added for debugging purposes
     *
     * @param policies    Policies
     * @param pathPattern Path pattern to which the policy applies
     * @param policy      Policy
     */
    private static void addPolicy(Map<PathExclusion, Policy> policies, String pathPattern, Policy policy) {
        PathExclusion key = new PathExclusion(pathPattern);
        policies.put(key, policy);
        GraphLog.configLog.info("Added {} policy for {}: {}", policy.source(), key.getPattern(), policy);
    }

    /**
     * Adds/updates a policy in the policies map, also logging what was added for debugging purposes
     *
     * @param policies    Policies
     * @param pathPattern Path pattern to which the policy applies
     * @param policy      Policy
     */
    private static void addOrUpdatePolicy(Map<PathExclusion, Policy> policies, String pathPattern, Policy policy) {
        PathExclusion key = new PathExclusion(pathPattern);
        Policy existing = policies.get(key);
        if (existing != null) {
            Policy updated = Policy.combine(existing, policy);
            policies.put(key, updated);
            GraphLog.configLog.info("Updated {} policy for {}: {}", policy.source(), key.getPattern(), policy);
        } else {
            addPolicy(policies, pathPattern, policy);
        }
    }

    /**
     * Helper interface for making policy generation logic reusable for both roles and permissions based policies
     */
    @FunctionalInterface
    private interface PolicyGenerator {
        /**
         * Generates a policy
         *
         * @param datasetName  Dataset name
         * @param operation    GraphOperation
         * @param endpointName GraphEndpoint name
         * @return Policy
         */
        Policy generate(String datasetName, GraphOperation operation, String endpointName);
    }

    /**
     * Gets the roles policy for a given operation
     *
     * @param datasetName  Dataset name
     * @param op           GraphOperation
     * @param endpointName GraphEndpoint name
     * @return Roles policy
     */
    static Policy rolesPolicyForOperation(String datasetName, GraphOperation op, String endpointName) {
        // If a known read-only or read/write operation then return default roles policy
        if (READ_OPERATIONS.contains(op) || READ_WRITE_OPERATIONS.contains(op)) {
            return DEFAULT_ROLES;
        }

        // Not a recognised operation so default to null policy which will ultimately drop through to whatever the
        // configured fallback policy is
        return null;
    }

    /**
     * Generates a policy that requires user to hold the {@code api.<dataset>.read} permission
     *
     * @param datasetName Dataset name
     * @return Policy
     */
    private static Policy readPermissions(String datasetName) {
        //@formatter:off
        return Policy.requireAll(PERMISSIONS,
                TelicentPermissions.readPermission(Strings.CI.removeStart(datasetName, "/")));
        //@formatter:on
    }

    /**
     * Generates a policy that requires users to hold both the {@code api.<dataset>.read} and
     * {@code api.<dataset>.write} permissions
     *
     * @param datasetName Dataset name
     * @return Policy
     */
    private static Policy readWritePermissions(String datasetName) {
        return Policy.requireAll(PERMISSIONS,
                                 TelicentPermissions.readWritePermissions(Strings.CI.removeStart(datasetName, "/")));
    }

    /**
     * Gets the permissions policy for a given operation
     *
     * @param datasetName  Dataset name
     * @param op           GraphOperation
     * @param endpointName GraphEndpoint name
     * @return Permissions policy
     */
    static Policy permissionsPolicyForOperation(String datasetName, GraphOperation op, String endpointName) {
        if (READ_OPERATIONS.contains(op)) {
            return readPermissions(datasetName);
        } else if (READ_WRITE_OPERATIONS.contains(op)) {
            return readWritePermissions(datasetName);
        }

        // Not a recognised operation so default to null policy which will ultimately drop through to whatever the
        // configured fallback policy is
        return null;
    }
}
