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

package io.telicent.core;

import jakarta.servlet.*;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.jena.atlas.lib.Version;
import org.apache.jena.atlas.logging.FmtLog;
import io.telicent.core.runtime.GraphLog;
import io.telicent.core.runtime.GraphServer;
import io.telicent.core.runtime.GraphLifecycle;
import org.apache.jena.rdf.model.Model;
import org.slf4j.MDC;

import java.io.IOException;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * FMod responsible for obtaining the Request ID from the incoming request.
 * Creating a new ID if it is missing.
 */
public class RequestIdService implements GraphLifecycle {
    private static final String VERSION = Version.versionForClass(RequestIdService.class).orElse("<development>");

    /**
     * HTTP Header, and Logger {@link MDC} key, used to specify the Request ID associated with an HTTP Request
     */
    public static final String REQUEST_ID = "Request-ID";

    /**
     * The maximum possible length of a client supplied Request ID, a Request ID above this length will be truncated to
     * this maximum.
     */
    public static final int MAX_CLIENT_REQUEST_ID_LENGTH = UUID.randomUUID().toString().length();

    /**
     * Use a unique starting point each time the server starts up so even if Clients are providing custom Request IDs
     * the server will continue to append unique suffixes to them
     */
    private static final AtomicLong CLIENT_ID_SUFFIX = new AtomicLong(System.currentTimeMillis());

    @Override
    public String name() {
        return "Request ID Capture ";
    }

    @Override
    public void prepare(GraphServer.Builder serverBuilder, Set<String> datasetNames, Model configModel) {
        FmtLog.info(GraphLog.configLog, "Telicent Request ID Filter Module (%s)", VERSION);
        // Before authentication, so 401/403 responses carry a Request-ID too
        serverBuilder.addFilter(io.telicent.core.runtime.GraphServer.FilterStage.PRE_AUTH, "/*", new RequestIdFilter());
    }

    private static final class RequestIdFilter implements Filter {

        @Override
        public void init(FilterConfig filterConfig) {
            // Do nothing
            // We explicitly configure the filter at the server setup level so no need to use the default filter
            // behaviour of trying to automatically configure itself from init parameters
            FmtLog.debug(GraphLog.configLog, "Initiating Telicent Request ID Filter Module");
        }

        @Override
        public void doFilter(ServletRequest servletRequest, ServletResponse servletResponse, FilterChain chain) throws
                IOException, ServletException {
            HttpServletRequest request = (HttpServletRequest) servletRequest;
            HttpServletResponse response = (HttpServletResponse) servletResponse;

            String requestId = request.getHeader(REQUEST_ID);
            if (isNotBlank(requestId)) {
                // If the Client provided their own Request ID we append a unique suffix each time.  This allows each
                // request to be uniquely identified while also allowing clients to use the same Request ID for a sequence
                // of related requests.  We impose a maximum length on the client provided ID to avoid them supplying
                // something ridiculous and effectively allowing them to DDoS the logging.
                if (requestId.length() > MAX_CLIENT_REQUEST_ID_LENGTH) {
                    requestId = requestId.substring(0, MAX_CLIENT_REQUEST_ID_LENGTH);
                }
                requestId = requestId + "/" + CLIENT_ID_SUFFIX.incrementAndGet();
            } else {
                requestId = UUID.randomUUID().toString();
            }
            response.addHeader(REQUEST_ID, requestId);

            // Place into the Logging MDC so logging patterns can include this if desired
            MDC.put(REQUEST_ID, requestId);
            try {
                chain.doFilter(servletRequest, servletResponse);
            } finally {
                MDC.remove(REQUEST_ID);
            }
        }

        @Override
        public void destroy() {
            // Do nothing
            FmtLog.debug(GraphLog.configLog, "Destroying Telicent Request ID Filter Module");
        }
    }

    public static boolean isNotBlank(String str) {
        return str != null && !str.trim().isEmpty();
    }
}