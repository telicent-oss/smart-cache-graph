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

package io.telicent.labels;

import io.telicent.labels.services.LabelsQueryService;
import io.telicent.labels.servlets.LabelsQueryServlet;
import io.telicent.smart.cache.configuration.Configurator;
import io.telicent.smart.cache.security.data.plugins.DataSecurityPlugin;
import io.telicent.smart.cache.security.data.plugins.DataSecurityPluginLoader;
import io.telicent.core.runtime.GraphServer;
import io.telicent.core.runtime.GraphLifecycle;
import io.telicent.core.runtime.GraphDatasetHandle;
import io.telicent.core.runtime.GraphDatasetRegistry;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.sparql.core.DatasetGraph;

import java.util.ArrayList;
import java.util.List;

public class LabelEndpoints implements GraphLifecycle {

    /**
     * Configuration flag to enable/disable functionality.
     */
    public static final String ENABLE_LABELS_QUERY = "ENABLE_LABELS_QUERY";

    private List<LabelsQueryService> getLabelsQueryService(GraphDatasetRegistry dapRegistry) {
        final List<LabelsQueryService> labelsQueryServices = new ArrayList<>();
        final DataSecurityPlugin dataSecurityPlugin = DataSecurityPluginLoader.load();

        for (GraphDatasetHandle dap : dapRegistry.accessPoints()) {
            final DatasetGraph dsg = dap.getDataService().getDataset();
            final String datasetName = dap.getName();
            labelsQueryServices.add(new LabelsQueryService(dataSecurityPlugin, dsg, datasetName));
        }
        return labelsQueryServices;
    }

    @Override
    public String name() {
        return "Labels Query Module";
    }

    @Override
    public void configured(GraphServer.Builder serverBuilder, GraphDatasetRegistry dapRegistry, Model configModel) {
        if (isLabelsQueryEnabled()) {
            final List<LabelsQueryService> queryServices = getLabelsQueryService(dapRegistry);
            for(LabelsQueryService queryService : queryServices) {
                serverBuilder.addServlet("/$/labels" + queryService.getDatasetName(), new LabelsQueryServlet(queryService));
            }
        }
    }

    private static boolean isLabelsQueryEnabled() {
        return Configurator.get(ENABLE_LABELS_QUERY, Boolean::parseBoolean, false);
    }

}
