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

import io.telicent.servlet.auth.jwt.servlet5.AuthenticatedHttpServletRequest;
import io.telicent.smart.cache.security.data.DataAccessAuthorizer;
import io.telicent.smart.cache.security.data.plugins.DataSecurityPlugin;
import io.telicent.smart.cache.security.data.requests.MinimalRequestContext;
import io.telicent.smart.cache.security.data.requests.RequestContext;
import io.telicent.smart.caches.configuration.auth.UserInfo;
import jakarta.servlet.http.HttpServletRequest;
import io.telicent.core.runtime.GraphRequest;
import static io.telicent.utils.ServletUtils.requestContextFrom;
import org.apache.jena.graph.Graph;
import org.apache.jena.graph.Triple;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.system.Txn;

import java.util.List;
import java.util.Optional;

public class AccessQueryService {

    private final DatasetGraph datasetGraph;
    private final DataSecurityPlugin dataSecurityPlugin;

    public AccessQueryService(DatasetGraph datasetGraph, DataSecurityPlugin dataSecurityPlugin) {
        this.datasetGraph = datasetGraph;
        this.dataSecurityPlugin = dataSecurityPlugin;
    }

    public List<Triple> getTriples(final GraphRequest action, final Triple triple) {
        try (DataAccessAuthorizer authorizer = dataSecurityPlugin.prepareGraphAuthorizer(requestContextFrom(action))) {
            return Txn.calculateRead(datasetGraph, () -> {
                final Optional<DatasetGraph> datasetGraphForUser = io.telicent.utils.ServletUtils.authorisedDataset(authorizer,action,datasetGraph);
                if(datasetGraphForUser.isPresent()) {
                    return datasetGraphForUser.get().getDefaultGraph().find(triple).toList();
                } else {
                    return List.of();
                }
            });
        }
    }

    public int getVisibleTriplesCount(final GraphRequest action, final List<Triple> triples) {
        try (DataAccessAuthorizer authorizer = dataSecurityPlugin.prepareGraphAuthorizer(requestContextFrom(action))) {
            return Txn.calculateRead(datasetGraph, () -> {
                final Optional<DatasetGraph> datasetGraphForUser = io.telicent.utils.ServletUtils.authorisedDataset(authorizer,action,datasetGraph);
                if(datasetGraphForUser.isPresent()) {
                    final Graph defaultGraphForUser = datasetGraphForUser.get().getDefaultGraph();
                    int visibleCount = 0;
                    for (Triple triple : triples) {
                        if (defaultGraphForUser.contains(triple)) {
                            visibleCount++;
                        }
                    }
                    return visibleCount;
                } else {
                    return 0;
                }
            });
        }
    }

}
