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

package io.telicent.utils;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.telicent.servlet.auth.jwt.servlet5.AuthenticatedHttpServletRequest;
import io.telicent.smart.cache.security.data.requests.MinimalRequestContext;
import io.telicent.smart.cache.security.data.requests.RequestContext;
import io.telicent.smart.caches.configuration.auth.UserInfo;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import io.telicent.core.runtime.GraphRequest;
import org.apache.jena.riot.WebContent;

import java.io.IOException;

import static io.telicent.backup.utils.JsonFileUtils.OBJECT_MAPPER;

/**
 * Utility class for carrying out common servlet operations
 */
public class ServletUtils {

    private ServletUtils() {
        // Static utility class, not intended to be instantiated.
    }

    public static final String HTTP = "http://";
    public static final String HTTPS = "https://";

    /**
     * Populate an HTTP Response from given JSON Node
     *
     * @param response     Response to populate
     * @param jsonResponse Response data (in JSON form).
     */
    public static void processResponse(HttpServletResponse response, ObjectNode jsonResponse) {
        String jsonOutput;
        try (ServletOutputStream out = response.getOutputStream()) {
            jsonOutput = OBJECT_MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(jsonResponse);
            // Content-Length must count UTF-8 bytes, not Java characters; non-ASCII characters may use multiple bytes.
            response.setContentType(WebContent.contentTypeJSON);
            response.setCharacterEncoding(WebContent.charsetUTF8);
            out.write(jsonOutput.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (IOException ex) {
            response.setStatus(HttpServletResponse.SC_UNPROCESSABLE_CONTENT);
        }
    }

    /**
     * Populate an HTTP Response with error data
     *
     * @param response     Response to populate
     * @param jsonResponse Response data (in JSON form)
     * @param status       HTTP status code for response
     * @param message      Description of error encountered
     */
    public static void handleError(HttpServletResponse response, ObjectNode jsonResponse, int status, String message) {
        response.setStatus(status);
        jsonResponse.put("error", message);
        processResponse(response, jsonResponse);
    }

    /**
     *
     * @param action
     * @return
     */
    public static RequestContext requestContextFrom(GraphRequest action) {
        HttpServletRequest request = action.getRequest();
        AuthenticatedHttpServletRequest authenticated = authenticatedRequest(request);
        if (authenticated == null) {
            // Preserve the legacy development mode only when JWT verification was explicitly disabled.
            if ("disabled".equals(io.telicent.smart.cache.configuration.Configurator.get("JWKS_URL"))) {
                String user=UserUtils.userForRequest().apply(action);
                if(user!=null) return new RequestContext() {
                    public io.jsonwebtoken.Jws<io.jsonwebtoken.Claims> verifiedJwt() { return null; }
                    public String username() { return user; }
                    public UserInfo userInfo() { return null; }
                    public java.util.List<String> requestHeader(String name) { return java.util.Collections.list(request.getHeaders(name)); }
                    public java.net.URI requestUri() { return java.net.URI.create(request.getRequestURL().toString()); }
                    public String requestPath() { return request.getRequestURI(); }
                    public String requestMethod() { return request.getMethod(); }
                };
            }
            return null;
        }
        UserInfo userInfo = (UserInfo) request.getAttribute(UserInfo.class.getCanonicalName());
        return MinimalRequestContext.builder()
                .jwt(authenticated.getVerifiedJwt())
                .username(authenticated.getRemoteUser())
                .userInfo(userInfo)
                .build();
    }

    /**
     * Finds the authenticated request, which filters running after authentication (e.g. the form body filter) may have
     * wrapped
     *
     * @param request Request as the servlet received it
     * @return The authenticated request, or {@code null} if the request was not authenticated
     */
    static AuthenticatedHttpServletRequest authenticatedRequest(jakarta.servlet.ServletRequest request) {
        while (request != null) {
            if (request instanceof AuthenticatedHttpServletRequest authenticated) {
                return authenticated;
            }
            if (!(request instanceof jakarta.servlet.ServletRequestWrapper wrapper)) {
                return null;
            }
            request = wrapper.getRequest();
        }
        return null;
    }

    /** Maps a transport-independent authorizer rejection to the existing Graph API error contract. */
    public static java.util.Optional<org.apache.jena.sparql.core.DatasetGraph> authorisedDataset(
            io.telicent.smart.cache.security.data.DataAccessAuthorizer authorizer, GraphRequest action,
            org.apache.jena.sparql.core.DatasetGraph dataset) {
        try {
            return authorizer.decideDatasetForRequest(requestContextFrom(action),dataset);
        } catch(SecurityException denied) {
            throw new io.telicent.core.runtime.GraphHttpException(403,denied.getMessage());
        }
    }

}
