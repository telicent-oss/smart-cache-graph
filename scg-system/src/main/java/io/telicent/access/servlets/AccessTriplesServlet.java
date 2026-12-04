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

package io.telicent.access.servlets;

import com.fasterxml.jackson.core.JsonProcessingException;
import io.telicent.access.AccessTriplesResults;
import io.telicent.access.services.AccessQueryService;
import io.telicent.model.JsonTriple;
import io.telicent.model.JsonTriples;
import io.telicent.model.TypedObject;
import io.telicent.utils.SmartCacheGraphException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import io.telicent.core.runtime.GraphRequest;

import org.apache.jena.graph.Node;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.graph.Triple;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import static io.telicent.backup.utils.JsonFileUtils.OBJECT_MAPPER;
import static io.telicent.utils.ServletUtils.handleError;
import static io.telicent.utils.ServletUtils.processResponse;

// S1948: The embedded server does not serialise these servlets or replicate their injected service state.
@SuppressWarnings("java:S1948")
public class AccessTriplesServlet extends HttpServlet {

    private static final Logger LOG = LoggerFactory.getLogger(AccessTriplesServlet.class);

    private final AccessQueryService queryService;

    public AccessTriplesServlet(AccessQueryService queryService) {
        this.queryService = queryService;
    }

    @Override
    protected void doPost(HttpServletRequest request, HttpServletResponse response) {
        boolean requireAllVisible = isAllVisibleRequired(request);
        try (final InputStream inputStream = request.getInputStream()) {
            final JsonTriples query = OBJECT_MAPPER.readValue(inputStream, JsonTriples.class);
            final List<Triple> requestedTriples = getTripleList(query);
            final GraphRequest action = new GraphRequest(1L, LOG, request, response);
            final int requestedTriplesCount = query.triples.size();
            final int visibleTriplesCount = queryService.getVisibleTriplesCount(action, requestedTriples);
            final int notVisibleCount = requestedTriplesCount - visibleTriplesCount;
            final boolean allVisible = notVisibleCount == 0
                    || (notVisibleCount < requestedTriplesCount && !requireAllVisible);
            createResponse(response, query, allVisible);
        } catch (SmartCacheGraphException ex) {
            handleError(response, OBJECT_MAPPER.createObjectNode(), HttpServletResponse.SC_BAD_REQUEST, ex.getMessage());
        } catch (JsonProcessingException jpex) {
            handleError(response, OBJECT_MAPPER.createObjectNode(), HttpServletResponse.SC_BAD_REQUEST, "Unable to interpret JSON request");
        } catch (IOException ioex) {
            // Anything left is a transport-level failure reading the request body (for example the client
            // disconnecting mid-request), not malformed JSON - that is the JsonProcessingException above.
            // Report it as a bad request on a best-effort basis rather than letting it escape the servlet.
            LOG.warn("Failed to read request body", ioex);
            handleError(response, OBJECT_MAPPER.createObjectNode(), HttpServletResponse.SC_BAD_REQUEST,
                        "Unable to read request body");
        }
    }

    private void createResponse(HttpServletResponse response, JsonTriples query, boolean hasVisibility) {
        final AccessTriplesResults results = new AccessTriplesResults(query.triples, hasVisibility);
        processResponse(response, OBJECT_MAPPER.valueToTree(results));
    }

    private boolean isAllVisibleRequired(HttpServletRequest request) {
        String allParam = request.getParameter("all");
        if (allParam == null || allParam.isEmpty()) {
            return true; // default value
        }
        return Boolean.parseBoolean(allParam);
    }

    // S3776: Keep URI, typed-literal and language-literal validation together when constructing triples.
    @SuppressWarnings("java:S3776")
    private List<Triple> getTripleList(JsonTriples triplesRequest) throws SmartCacheGraphException {
        try {
            final List<Triple> triples = new ArrayList<>();
            for (JsonTriple accessTriple : triplesRequest.triples) {
                final Node s = NodeFactory.createURI(Objects.requireNonNull(accessTriple.subject));
                final Node p = NodeFactory.createURI(Objects.requireNonNull(accessTriple.predicate));
                final Node o;
                if (accessTriple.object.value.isEmpty()) {
                    throw new SmartCacheGraphException("Triple object value cannot be empty");
                } else {
                    if (accessTriple.object.language == null || accessTriple.object.language.isEmpty()) {
                        // no language so either a typed literal or a URI
                        if (accessTriple.object.dataType == null || accessTriple.object.dataType.isEmpty()) {
                            // no datatype so value must be a URI
                            final URI objectUri = URI.create(Objects.requireNonNull(accessTriple.object.value));
                            o = NodeFactory.createURI(objectUri.toString());
                        } else {
                            // must be a typed literal (this could include a literal URI value)
                            final TypedObject typedObject = Objects.requireNonNull(TypedObject.from(accessTriple.object));
                            o = NodeFactory.createLiteralDT(typedObject.value, typedObject.datatype);
                        }
                    } else if (accessTriple.object.dataType == null || accessTriple.object.dataType.isEmpty()) {
                        final TypedObject typedObject = Objects.requireNonNull(TypedObject.from(accessTriple.object));
                        o = NodeFactory.createLiteralLang(typedObject.value, typedObject.language);
                    } else {
                        throw new SmartCacheGraphException("Cannot have both language and dataType in request object");
                    }
                }
                triples.add(Triple.create(s, p, o));
            }
            return triples;
        } catch (NullPointerException npex) {
            throw new SmartCacheGraphException("Unable to process request as missing required values");
        } catch (IllegalArgumentException iaex){
            throw new SmartCacheGraphException(iaex.getMessage());
        }
    }
}
