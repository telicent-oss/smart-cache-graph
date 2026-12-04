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
import io.telicent.access.AccessQuery;
import io.telicent.access.AccessQueryResults;
import io.telicent.access.services.AccessQueryService;
import io.telicent.model.JsonTripleObject;
import io.telicent.utils.SmartCacheGraphException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.jena.datatypes.xsd.XSDDatatype;
import io.telicent.core.runtime.GraphRequest;

import org.apache.jena.graph.Node;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.graph.Triple;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import static io.telicent.backup.utils.JsonFileUtils.OBJECT_MAPPER;
import static io.telicent.utils.ServletUtils.handleError;
import static io.telicent.utils.ServletUtils.processResponse;

// S1948: The embedded server does not serialise these servlets or replicate their injected service state.
@SuppressWarnings("java:S1948")
public class AccessQueryServlet extends HttpServlet {

    private static final Logger LOG = LoggerFactory.getLogger(AccessQueryServlet.class);

    private final AccessQueryService queryService;

    public AccessQueryServlet(AccessQueryService queryService) {
        this.queryService = queryService;
    }

    @Override
    protected void doPost(HttpServletRequest request, HttpServletResponse response) {
        try (final InputStream inputStream = request.getInputStream()) {
            final AccessQuery query = OBJECT_MAPPER.readValue(inputStream, AccessQuery.class);
            final Triple accessQueryTriple = getAccessQueryTriple(query);
            final GraphRequest action = new GraphRequest(1L, LOG, request, response);
            final List<Triple> triples = queryService.getTriples(action, accessQueryTriple);
            final List<JsonTripleObject> results = new ArrayList<>();
            for (Triple triple : triples) {
                results.add(toJsonTripleObject(triple.getObject()));
            }
            final AccessQueryResults queryResults = new AccessQueryResults(query, (results.isEmpty() ? null : results));
            processResponse(response, OBJECT_MAPPER.valueToTree(queryResults));
        } catch (SmartCacheGraphException ex) {
            handleError(response, OBJECT_MAPPER.createObjectNode(), HttpServletResponse.SC_BAD_REQUEST, ex.getMessage());
        } catch (JsonProcessingException ex) {
            handleError(response, OBJECT_MAPPER.createObjectNode(), HttpServletResponse.SC_BAD_REQUEST, "Missing or invalid request body content");
        } catch (IOException ioex) {
            // Anything left is a transport-level failure reading the request body (for example the client
            // disconnecting mid-request), not malformed JSON - that is the JsonProcessingException above.
            // Report it as a bad request on a best-effort basis rather than letting it escape the servlet.
            LOG.warn("Failed to read request body", ioex);
            handleError(response, OBJECT_MAPPER.createObjectNode(), HttpServletResponse.SC_BAD_REQUEST,
                        "Unable to read request body");
        }
    }

    private static JsonTripleObject toJsonTripleObject(Node tripleObject) {
        if (tripleObject.isURI()) {
            return new JsonTripleObject(null, tripleObject.getURI());
        }
        if (tripleObject.isLiteral()) {
            return getJsonTripleObjectFromLiteralNode(tripleObject);
        }
        if (tripleObject.isBlank()) {
            final String blankNodeId = "_:" + tripleObject.getBlankNodeLabel();
            return new JsonTripleObject(null, blankNodeId);
        }
        return new JsonTripleObject(null, tripleObject.toString());
    }

    private static JsonTripleObject getJsonTripleObjectFromLiteralNode(Node tripleObject) {
        String datatypeUri = tripleObject.getLiteralDatatype() == null
                ? null
                : tripleObject.getLiteralDatatype().getURI();
        return new JsonTripleObject(
                XSDDatatype.XSDanyURI.equals(tripleObject.getLiteralDatatype())
                        ? XSDDatatype.XSDanyURI.getURI()
                        : datatypeUri,
                tripleObject.getLiteralLexicalForm());
    }

    private Triple getAccessQueryTriple(AccessQuery accessQuery) throws SmartCacheGraphException {
        try {
            final Node s = NodeFactory.createURI(Objects.requireNonNull(accessQuery.subject));
            final Node p = NodeFactory.createURI(Objects.requireNonNull(accessQuery.predicate));
            final Node o = Node.ANY;
            return Triple.create(s, p, o);
        } catch (NullPointerException npex) {
            throw new SmartCacheGraphException("Unable to process request as missing required values");
        }
    }

}
