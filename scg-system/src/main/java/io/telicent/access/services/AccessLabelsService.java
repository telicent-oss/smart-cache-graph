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

package io.telicent.access.services;

import io.telicent.jena.abac.core.DatasetGraphABAC;
import io.telicent.jena.abac.labels.Label;
import io.telicent.labels.QuadLabels;
import io.telicent.labels.services.LabelsQueryService;
import io.telicent.smart.cache.security.data.DataAccessAuthorizer;
import io.telicent.smart.cache.security.data.labels.SecurityLabelsApplicator;
import io.telicent.smart.cache.security.data.plugins.DataSecurityPlugin;
import io.telicent.core.runtime.GraphRequest;
import org.apache.jena.graph.Node;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.sparql.core.Quad;
import org.apache.jena.system.Txn;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static io.telicent.labels.LabelsFinder.DENY_LABEL;
import static io.telicent.labels.LabelsFinder.findWithLabels;
import static io.telicent.utils.ServletUtils.requestContextFrom;

/**
 * Provides the labels of quads, restricted to the quads that the requesting user is permitted to see.
 * <p>
 * Unlike {@link LabelsQueryService}, every pattern, including fully concrete ones, is evaluated against the user's
 * filtered view of the dataset, so no label is ever returned for a quad that the user can't see. A quad that doesn't
 * exist and one that exists but isn't visible are indistinguishable in the results.
 * </p>
 */
public class AccessLabelsService {

    private final DatasetGraph datasetGraph;
    private final DataSecurityPlugin dataSecurityPlugin;

    public AccessLabelsService(DatasetGraph datasetGraph, DataSecurityPlugin dataSecurityPlugin) {
        this.datasetGraph = datasetGraph;
        this.dataSecurityPlugin = dataSecurityPlugin;
    }

    /**
     * Gets the visible quads, and their labels, matching the given patterns
     *
     * @param action   HTTP Action for the authenticated request
     * @param patterns Quad patterns, may contain {@link Node#ANY} wildcards
     * @return Visible quads and their labels, empty if nothing matches or nothing is visible
     */
    public List<QuadLabels> getLabels(final GraphRequest action, final List<Quad> patterns) {
        try (DataAccessAuthorizer authorizer = dataSecurityPlugin.prepareGraphAuthorizer(requestContextFrom(action))) {
            return Txn.calculateRead(datasetGraph, () -> {
                final Optional<DatasetGraph> datasetGraphForUser = io.telicent.utils.ServletUtils.authorisedDataset(authorizer,action,datasetGraph);
                if (datasetGraphForUser.isEmpty()) {
                    return List.of();
                }
                try (SecurityLabelsApplicator applicator = dataSecurityPlugin.prepareLabelsApplicator(
                        defaultLabel(), datasetGraph)) {
                    final Node labelsGraph = dataSecurityPlugin.labelsGraphName().orElse(null);
                    final List<QuadLabels> results = new ArrayList<>();
                    for (Quad pattern : patterns) {
                        findWithLabels(datasetGraphForUser.get(), pattern, applicator, labelsGraph, results);
                    }
                    return results;
                }
            });
        }
    }

    /**
     * Unlabelled quads are visible according to the dataset's default label (authz:tripleDefaultAttributes) so report
     * that, falling back to deny if the dataset has none
     */
    private byte[] defaultLabel() {
        if (datasetGraph instanceof DatasetGraphABAC datasetGraphABAC) {
            final Label label = datasetGraphABAC.getDefaultLabel();
            if (label != null) {
                return label.data();
            }
        }
        return DENY_LABEL.getBytes(StandardCharsets.UTF_8);
    }
}
