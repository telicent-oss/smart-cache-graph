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

package io.telicent.access;

import io.telicent.access.services.AccessLabelsService;
import io.telicent.access.services.AccessQueryService;
import io.telicent.access.servlets.AccessLabelsServlet;
import io.telicent.access.servlets.AccessQueryServlet;
import io.telicent.access.servlets.AccessTriplesServlet;
import io.telicent.smart.cache.security.data.plugins.DataSecurityPlugin;
import io.telicent.smart.cache.security.data.plugins.DataSecurityPluginLoader;
import io.telicent.core.runtime.GraphServer;
import io.telicent.core.runtime.GraphLifecycle;
import io.telicent.core.runtime.GraphDatasetHandle;
import io.telicent.core.runtime.GraphDatasetRegistry;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.sparql.core.DatasetGraph;

public class AccessEndpoints implements GraphLifecycle {

    @Override
    public String name() {
        return "Access Query Module";
    }

    @Override
    public void configured(final GraphServer.Builder serverBuilder, final GraphDatasetRegistry dapRegistry, final Model configModel) {
        final DataSecurityPlugin plugin = DataSecurityPluginLoader.load();
        for (GraphDatasetHandle dap : dapRegistry.accessPoints()) {
            final DatasetGraph dsg = dap.getDataService().getDataset();
            final String datasetName = dap.getName();
            final AccessQueryService queryService = new AccessQueryService(dsg, plugin);
            serverBuilder.addServlet(datasetName + "/access/query", new AccessQueryServlet(queryService));
            serverBuilder.addServlet(datasetName + "/access/triples", new AccessTriplesServlet(queryService));
            serverBuilder.addServlet(datasetName + "/access/labels",
                                     new AccessLabelsServlet(new AccessLabelsService(dsg, plugin)));
        }
    }

}
