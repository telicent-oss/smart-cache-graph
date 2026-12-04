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
import io.telicent.jena.graphql.server.model.GraphQLOverHttp;
import io.telicent.jena.graphql.server.model.GraphQLRequest;
import io.telicent.jena.graphql.schemas.telicent.graph.TelicentGraphSchema;
import io.telicent.servlet.auth.jwt.JwtServletConstants;
import io.telicent.smart.cache.security.data.plugins.DataSecurityPluginLoader;
import io.telicent.utils.ServletUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.jena.query.ReadWrite;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;

/**
 * Keeps identity, authorised view and transaction alive through GraphQL result serialization.
 * <p>
 * Request validation, parsing, status selection and the response content type follow graphql-jena's Fuseki
 * {@code ActionGraphQL}, so clients see the same responses as from Fuseki-based Graph: {@code
 * application/graphql-response+json}, 400 when a result has errors and no data, and 400 with a plain-text message for
 * a request that can't be parsed.
 * </p>
 */
public final class ActionTelicentGraphQL implements GraphHandler {
    private final GraphQLOverDatasetExecutor executor;
    public ActionTelicentGraphQL(GraphQLOverDatasetExecutor executor) { this.executor=executor; }
    @Override public void execute(GraphRequest action) throws java.io.IOException {
        var http=action.getRequest();
        String method=http.getMethod();
        if(method.equals("GET")) {
            if(StringUtils.isBlank(http.getParameter(GraphQLOverHttp.PARAMETER_QUERY)))
                throw new GraphHttpException(400,"GET requests to GraphQL endpoints MUST have a non-empty query parameter");
        } else if(method.equals("POST")) {
            // As Fuseki: a missing Content-Type is treated as JSON, anything other than application/json is rejected
            String type=http.getContentType();
            if(StringUtils.isNotBlank(type) && !type.startsWith("application/json"))
                throw new GraphHttpException(400,"POST requests to GraphQL endpoints MUST use Content-Type: application/json");
        } else throw new GraphHttpException(405,"HTTP method not allowed: "+method);
        // Read the body outside the try, so the 413 for an oversized body isn't turned into a 400
        byte[] body=method.equals("POST") ? GraphProtocolServlet.body(http).getBytes(StandardCharsets.UTF_8) : new byte[0];
        GraphQLRequest request;
        try {
            request=GraphQLOverHttp.parseRequest(http,method,(r,name)->r.getParameter(name),r->new ByteArrayInputStream(body));
        } catch(RuntimeException e) { throw new GraphHttpException(400,e.getMessage()); }
        // Fuseki answers a JSON body without a query member with 500 "query can't be null"; a 400 is the honest status
        if(request.getQuery()==null) throw new GraphHttpException(400,"GraphQL query is required");
        if(request.getExtensions()==null) request.setExtensions(new HashMap<>());
        Object token=http.getAttribute(JwtServletConstants.REQUEST_ATTRIBUTE_RAW_JWT);
        if(token instanceof String) request.getExtensions().put(TelicentGraphSchema.EXTENSION_AUTH_TOKEN,token);
        var plugin=DataSecurityPluginLoader.load(); var base=action.getActiveDSG(); base.begin(ReadWrite.READ);
        try(var authorizer=plugin.prepareGraphAuthorizer(ServletUtils.requestContextFrom(action))) {
            var view=GraphProtocolServlet.authorisedView(plugin,authorizer,action,base);
            var result=executor.execute(view,request);
            var response=action.getResponse();
            response.setContentType(GraphQLOverHttp.CONTENT_TYPE_GRAPHQL_RESPONSE_JSON);
            response.setStatus(GraphQLOverHttp.selectHttpStatus(result));
            GraphQLOverHttp.write(result,response.getOutputStream());
        } finally { base.end(); }
    }
}
