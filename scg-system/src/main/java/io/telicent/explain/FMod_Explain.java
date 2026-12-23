package io.telicent.explain;

import io.telicent.core.auth.FMod_JwtServletAuth;
import io.telicent.core.auth.SCG_AuthPolicy;
import io.telicent.jena.abac.core.DatasetGraphABAC;
import io.telicent.smart.cache.configuration.Configurator;
import io.telicent.smart.caches.configuration.auth.AuthConstants;
import io.telicent.smart.caches.configuration.auth.policy.TelicentRoles;
import io.telicent.smart.cache.security.data.plugins.DataSecurityPluginLoader;
import org.apache.commons.lang3.StringUtils;
import org.apache.jena.fuseki.main.FusekiServer;
import org.apache.jena.fuseki.main.sys.FusekiAutoModule;
import org.apache.jena.fuseki.server.DataAccessPoint;
import org.apache.jena.fuseki.server.DataAccessPointRegistry;
import org.apache.jena.graph.Node;
import org.apache.jena.rdf.model.Model;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Adds an admin only {@code /$/explain/<dataset>} endpoint for each ABAC dataset, that explains why a user can't see an
 * item. See {@link io.telicent.core.auth.SCG_AuthPolicy} for who may call it.
 */
public class FMod_Explain implements FusekiAutoModule {

    private static final Logger LOGGER = LoggerFactory.getLogger(FMod_Explain.class);

    /**
     * Configuration flag that enables the endpoint, it is disabled by default as it reveals that hidden data exists
     */
    public static final String ENABLE_EXPLAIN = "ENABLE_EXPLAIN";

    /**
     * URL of the Auth Server's {@code /users/userinfo} endpoint, which users are looked up from. If not set then users'
     * accounts, roles and permissions aren't checked, and users of a dataset that takes attributes from the Auth Server
     * can only be explained with supplied attributes.
     */
    public static final String EXPLAIN_USER_LOOKUP_URL = "EXPLAIN_USER_LOOKUP_URL";

    @Override
    public String name() {
        return "Explain Access Module";
    }

    @Override
    public void configured(FusekiServer.Builder serverBuilder, DataAccessPointRegistry dapRegistry,
                           Model configModel) {
        if (!Configurator.get(ENABLE_EXPLAIN, Boolean::parseBoolean, false)) {
            return;
        }
        if (!FMod_JwtServletAuth.isAuthorizationEnforced()) {
            // Only the authorization policies stop anyone who can reach the server from using it, see SCG_AuthPolicy
            LOGGER.error("{} is set but the endpoint has NOT been enabled: it needs the {} role and its own permission, "
                         + "which are only enforced when authentication is on and {} isn't false", ENABLE_EXPLAIN,
                         TelicentRoles.ADMIN_SYSTEM, AuthConstants.FEATURE_FLAG_AUTHORIZATION);
            return;
        }
        LOGGER.warn("{} is enabled: administrators can find out what data exists, and its security labels, "
                    + "regardless of their own attributes", ENABLE_EXPLAIN);
        final Node labelsGraph = DataSecurityPluginLoader.load().labelsGraphName().orElse(null);
        final String lookupUrl = Configurator.get(EXPLAIN_USER_LOOKUP_URL);
        final UserLookup userLookup = StringUtils.isNotBlank(lookupUrl) ? new UserLookup(lookupUrl) : null;
        for (DataAccessPoint dap : dapRegistry.accessPoints()) {
            if (dap.getDataService().getDataset() instanceof DatasetGraphABAC dataset) {
                if (userLookup == null && dataset.attributesStore() != null
                    && dataset.attributesStore().attributesFromRequest()) {
                    LOGGER.warn("{} takes users' attributes from the Auth Server but {} isn't set, so its explanations "
                                + "need the attributes to be supplied", dap.getName(), EXPLAIN_USER_LOOKUP_URL);
                }
                serverBuilder.addServlet("/$/explain" + dap.getName(),
                                         new ExplainServlet(dap.getName(), SCG_AuthPolicy.queryPath(dap),
                                                            new ExplainService(dataset, labelsGraph, userLookup)));
            }
        }
    }
}
