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

package io.telicent.graphql;

import io.telicent.core.runtime.*;
import io.telicent.jena.graphql.execution.GraphQLOverDatasetExecutor;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.sparql.core.DatasetGraphFactory;
import org.apache.jena.sparql.util.Symbol;

/** Binds the existing Jena GraphQL executors to the native Graph transport. */
public final class GraphQlEndpoints implements GraphLifecycle {
    @Override public void configDataAccessPoint(GraphDatasetHandle dataset,Model model) {
        for(var endpoint:dataset.getDataService().getEndpoints(GraphOperation.GRAPHQL)) {
            String executor=endpoint.getContext().get(Symbol.create("graphql:executor"));
            if(executor==null || executor.isBlank()) throw new IllegalArgumentException("GraphQL executor is required");
            try {
                Class<? extends GraphQLOverDatasetExecutor> type=Class.forName(executor).asSubclass(GraphQLOverDatasetExecutor.class);
                endpoint.setProcessor(new ActionTelicentGraphQL(type.getConstructor(DatasetGraph.class).newInstance(DatasetGraphFactory.empty())));
            } catch(ReflectiveOperationException e) { throw new IllegalArgumentException("Cannot initialize GraphQL executor: "+executor,e); }
        }
    }
}
