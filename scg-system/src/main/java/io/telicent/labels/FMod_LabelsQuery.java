package io.telicent.labels;

import io.telicent.core.auth.FMod_JwtServletAuth;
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
            if (!FMod_JwtServletAuth.isAuthorizationEnforced()) {
                // Only the authorization policies stop anyone who can reach the server from using it
                LOG.error(notEnabledError());
                return;
            }
            if (LOG.isWarnEnabled()) {
                LOG.warn(startupWarning());
            }
            final List<LabelsQueryService> queryServices = getLabelsQueryService(dapRegistry);
            for(LabelsQueryService queryService : queryServices) {
                serverBuilder.addServlet("/$/labels" + queryService.getDatasetName(), new LabelsQueryServlet(queryService));
            }
        }
    }

    /**
     * Builds the warning logged at startup when the endpoint is enabled
     *
     * @return Warning message
     */
    static String startupWarning() {
        return ENABLE_LABELS_QUERY + " is enabled: the /$/labels/<dataset> endpoint is live and returns raw security "
               + "labels for all data without ABAC filtering. Access is restricted to users with the "
               + TelicentRoles.ADMIN_SYSTEM + " role.";
    }

    /**
     * Builds the error logged at startup when the endpoint is enabled but who may call it can't be enforced, so it
     * hasn't been enabled
     *
     * @return Error message
     */
    static String notEnabledError() {
        return ENABLE_LABELS_QUERY + " is set but the /$/labels/<dataset> endpoint has NOT been enabled: it returns raw "
               + "security labels without ABAC filtering, so needs the " + TelicentRoles.ADMIN_SYSTEM + " role, which "
               + "is only enforced when authentication is on (" + AuthConstants.ENV_JWKS_URL + " isn't "
               + AuthConstants.AUTH_DISABLED + ") and " + AuthConstants.FEATURE_FLAG_AUTHORIZATION + " isn't false.";
    }

    private static boolean isLabelsQueryEnabled() {
        return Configurator.get(ENABLE_LABELS_QUERY, Boolean::parseBoolean, false);
    }

}
