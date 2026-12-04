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

import io.telicent.servlet.auth.jwt.JwtServletConstants;
import io.telicent.servlet.auth.jwt.PathExclusion;
import io.telicent.servlet.auth.jwt.configuration.AutomatedConfiguration;
import io.telicent.servlet.auth.jwt.verification.JwtVerifier;
import io.telicent.smart.cache.configuration.Configurator;
import io.telicent.smart.caches.configuration.auth.*;
import io.telicent.smart.caches.configuration.auth.policy.Policy;
import io.telicent.smart.caches.server.auth.roles.TelicentAuthorizationEngine;
import org.apache.commons.lang3.StringUtils;
import org.apache.jena.atlas.lib.Version;
import org.apache.jena.atlas.logging.FmtLog;
import io.telicent.core.runtime.GraphLog;
import java.lang.IllegalArgumentException;
import io.telicent.core.runtime.GraphServer;
import io.telicent.core.runtime.GraphLifecycle;
import io.telicent.core.runtime.GraphDatasetHandle;
import io.telicent.core.runtime.GraphDatasetRegistry;
import org.apache.jena.rdf.model.Model;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

public class GraphAuthentication implements GraphLifecycle {

    private static final String VERSION = Version.versionForClass(GraphAuthentication.class).orElse("<development>");

    @Override
    public String name() {
        return "JWT Servlet Authentication";
    }

    @Override
    public void prepare(GraphServer.Builder serverBuilder, Set<String> datasetNames, Model configModel) {
        FmtLog.info(GraphLog.configLog, "Telicent JWT Authentication Module (%s)", VERSION);

        String jwksUrl = Configurator.get(AuthConstants.ENV_JWKS_URL);
        if (Objects.equals(jwksUrl, AuthConstants.AUTH_DISABLED)) {
            GraphLog.configLog.warn(
                    "JWT Authentication explicitly disabled by configuration, no user authentication will be applied");
            return;
        }

        // Configure the JWT Verifier
        GraphJwtConfigAdaptor adaptor = new GraphJwtConfigAdaptor(serverBuilder);
        // Core also registers a JAX-RS engine provider. These mounted endpoints use servlet request/response
        // objects, so select their engine explicitly instead of relying on ServiceLoader priority.
        if (adaptor.getAttribute(JwtServletConstants.ATTRIBUTE_JWT_ENGINE) == null) {
            new io.telicent.servlet.auth.jwt.servlet5.Servlet5EngineProvider().configure(adaptor::getParameter,
                    engine -> adaptor.setAttribute(JwtServletConstants.ATTRIBUTE_JWT_ENGINE, engine));
        }
        AutomatedConfiguration.configure(adaptor);
        JwtVerifier jwtVerifier = (JwtVerifier) adaptor.getAttribute(JwtServletConstants.ATTRIBUTE_JWT_VERIFIER);

        if (jwtVerifier == null) {
            FmtLog.error(GraphLog.configLog,
                         "Failed to configure JWT Authentication, %s environment variable was missing or contained invalid value",
                         AuthConstants.ENV_JWKS_URL);
            throw new IllegalArgumentException("Failed to configure JWT Authentication");
        } else {
            FmtLog.info(GraphLog.configLog, "JWT Authentication engine is %s",
                        adaptor.getAttribute(JwtServletConstants.ATTRIBUTE_JWT_ENGINE));
            FmtLog.info(GraphLog.configLog, "JWT Authentication configured with verifier %s", jwtVerifier);
        }

        // Disable authentication for purely informative paths that are useful for health checks and metrics. These are
        // exact paths: the exclusions are matched against the raw request URI, so a prefix pattern such as
        // /$/stats/* would also match /$/stats/../<anything> (GraphRequestPathFilter now refuses such paths too).
        // Note some of these URLs aren't actually enabled for SCG currently but useful to future-proof our exclusions
        // should we enable these features in future
        serverBuilder.setServletAttribute(JwtServletConstants.ATTRIBUTE_PATH_EXCLUSIONS,
                                          PathExclusion.parsePathPatterns(
                                                  "/$/ping,/$/ready,/version-info,/$/metrics,/$/stats"));

        // Register the filter
        serverBuilder.addFilter(GraphServer.FilterStage.AUTH, "/*", new GraphJwtAuthFilter());

        // Register the necessary filters for roles and permissions based authorization
        if (Boolean.TRUE.equals(Configurator.get(AuthConstants.FEATURE_FLAG_AUTHORIZATION, Boolean::parseBoolean, true))) {
            // Create and register for User Info lookups
            String userInfoEndpoint = Configurator.get(AuthConstants.ENV_USERINFO_URL);
            if (StringUtils.isNotBlank(userInfoEndpoint)) {
                UserInfoLookup userInfoLookup = new RemoteUserInfoLookup(userInfoEndpoint);

                // Add user info caching, default is enabled
                int cacheSize = Configurator.get("USERINFO_CACHE_SIZE", Integer::parseInt, 10_000);
                Duration cacheDuration =
                        Configurator.get("USERINFO_CACHE_DURATION", Duration::parse, Duration.ofSeconds(60));
                if (cacheSize > 0) {
                    userInfoLookup = CachingUserInfoLookup.builder()
                                                          .delegate(userInfoLookup)
                                                          .cacheSize(cacheSize)
                                                          .cacheDuration(cacheDuration)
                                                          .build();
                }

                serverBuilder.addFilter(GraphServer.FilterStage.AUTH, "/*", new UserInfoFilter(userInfoLookup));
            }
            // Register an Authorization filter
            serverBuilder.addFilter(GraphServer.FilterStage.AUTH, "/*", new TelicentAuthorizationFilter());
        } else {
            GraphLog.configLog.warn(
                    "The Authorization Policy enforcement feature has been explicitly disabled via configuration variable {}.  If this was not intended please ensure that this feature flag is set to true in your environment.",
                    AuthConstants.FEATURE_FLAG_AUTHORIZATION);
        }
    }

    @Override
    public void configured(GraphServer.Builder serverBuilder, GraphDatasetRegistry dapRegistry, Model configModel) {
        Map<PathExclusion, Policy> roles = new LinkedHashMap<>();
        Map<PathExclusion, Policy> perms = new LinkedHashMap<>();

        // Generate fixed policies for Telicent mod provided endpoints
        SCG_AuthPolicy.addTelicentEndpointPolicies(roles, perms);

        // Generate dynamic policies for configured datasets
        for (GraphDatasetHandle dap : dapRegistry.accessPoints()) {
            SCG_AuthPolicy.addDatasetRolesPolicy(roles, dap);
            SCG_AuthPolicy.addDatasetPermissionsPolicy(perms, dap);
        }

        // Create and register our engine
        ServletAuthorizationEngine engine =
                new ServletAuthorizationEngine(roles, perms, Policy.DENY_ALL, Policy.DENY_ALL);
        serverBuilder.setServletAttribute(TelicentAuthorizationEngine.class.getCanonicalName(), engine);
    }
}
