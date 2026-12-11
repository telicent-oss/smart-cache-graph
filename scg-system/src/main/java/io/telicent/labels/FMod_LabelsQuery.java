package io.telicent.labels;

import io.telicent.labels.services.LabelsQueryService;
import io.telicent.labels.servlets.LabelsQueryServlet;
import io.telicent.smart.cache.configuration.Configurator;
import io.telicent.smart.cache.security.data.plugins.DataSecurityPlugin;
import io.telicent.smart.cache.security.data.plugins.DataSecurityPluginLoader;
import io.telicent.smart.caches.configuration.auth.AuthConstants;
import io.telicent.smart.caches.configuration.auth.policy.TelicentRoles;
import org.apache.jena.fuseki.main.FusekiServer;
import org.apache.jena.fuseki.main.sys.FusekiAutoModule;
import org.apache.jena.fuseki.server.DataAccessPoint;
import org.apache.jena.fuseki.server.DataAccessPointRegistry;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.sparql.core.DatasetGraph;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

public class FMod_LabelsQuery implements FusekiAutoModule {

    private static final Logger LOG = LoggerFactory.getLogger(FMod_LabelsQuery.class);

    /**
     * Configuration flag to enable/disable functionality.
     */
    public static final String ENABLE_LABELS_QUERY = "ENABLE_LABELS_QUERY";

    private List<LabelsQueryService> getLabelsQueryService(DataAccessPointRegistry dapRegistry) {
        final List<LabelsQueryService> labelsQueryServices = new ArrayList<>();
        final DataSecurityPlugin dataSecurityPlugin = DataSecurityPluginLoader.load();

        for (DataAccessPoint dap : dapRegistry.accessPoints()) {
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
    public void configured(FusekiServer.Builder serverBuilder, DataAccessPointRegistry dapRegistry, Model configModel) {
        if (isLabelsQueryEnabled()) {
            LOG.warn(startupWarning());
            final List<LabelsQueryService> queryServices = getLabelsQueryService(dapRegistry);
            for(LabelsQueryService queryService : queryServices) {
                serverBuilder.addServlet("/$/labels" + queryService.getDatasetName(), new LabelsQueryServlet(queryService));
            }
        }
    }

    /**
     * Builds the warning logged at startup when the endpoint is enabled, stating who can actually reach it given the
     * current authentication and authorization configuration
     *
     * @return Warning message
     */
    @SuppressWarnings("removal")
    static String startupWarning() {
        String prefix = ENABLE_LABELS_QUERY + " is enabled: the /$/labels/<dataset> endpoint is live and returns raw "
                        + "security labels for all data without ABAC filtering. ";
        if (Objects.equals(Configurator.get(AuthConstants.ENV_JWKS_URL), AuthConstants.AUTH_DISABLED)) {
            return prefix + "JWT authentication is disabled (" + AuthConstants.ENV_JWKS_URL + "="
                   + AuthConstants.AUTH_DISABLED + "), so anyone who can reach the server can call it.";
        }
        if (!Configurator.get(AuthConstants.FEATURE_FLAG_AUTHORIZATION, Boolean::parseBoolean, true)) {
            return prefix + "Authorization policy enforcement is disabled (" + AuthConstants.FEATURE_FLAG_AUTHORIZATION
                   + "=false), so any authenticated user can call it.";
        }
        return prefix + "Access is restricted to users with the " + TelicentRoles.ADMIN_SYSTEM + " role.";
    }

    private static boolean isLabelsQueryEnabled() {
        return Configurator.get(ENABLE_LABELS_QUERY, Boolean::parseBoolean, false);
    }

}
