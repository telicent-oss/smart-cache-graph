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
import io.telicent.access.services.AccessLabelsService;
import io.telicent.labels.LabelsQueryParser;
import io.telicent.labels.LabelsQueryParser.ObjectMode;
import io.telicent.labels.QuadLabels;
import io.telicent.utils.SmartCacheGraphException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import io.telicent.core.runtime.GraphHttpException;
import io.telicent.core.runtime.GraphRequest;

import org.apache.jena.sparql.core.Quad;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;

import static io.telicent.backup.utils.JsonFileUtils.OBJECT_MAPPER;
import static io.telicent.utils.ServletUtils.handleError;
import static io.telicent.utils.ServletUtils.processResponse;

/**
 * Access controlled variant of the {@code /$/labels/<dataset>} endpoint, accepting the same request and returning the
 * same response format, but only for quads visible to the requesting user.
 */
// S1948: The embedded server does not serialise these servlets or replicate their injected service state.
@SuppressWarnings("java:S1948")
public class AccessLabelsServlet extends HttpServlet {

    private static final Logger LOG = LoggerFactory.getLogger(AccessLabelsServlet.class);

    private final AccessLabelsService labelsService;

    public AccessLabelsServlet(AccessLabelsService labelsService) {
        this.labelsService = labelsService;
    }

    @Override
    protected void doPost(HttpServletRequest request, HttpServletResponse response) {
        try (final InputStream inputStream = request.getInputStream()) {
            final List<Quad> patterns = LabelsQueryParser.parse(inputStream, ObjectMode.TYPED);
            final GraphRequest action = new GraphRequest(1L, LOG, request, response);
            final List<QuadLabels> results = labelsService.getLabels(action, patterns);
            processResponse(response, QuadLabels.toResultsNode(results));
        } catch (SmartCacheGraphException ex) {
            handleError(response, OBJECT_MAPPER.createObjectNode(), HttpServletResponse.SC_BAD_REQUEST, ex.getMessage());
        } catch (JsonProcessingException | IllegalArgumentException ex) {
            handleError(response, OBJECT_MAPPER.createObjectNode(), HttpServletResponse.SC_BAD_REQUEST, "Missing or invalid request body content");
        } catch (IOException ioex) {
            // Anything left is a transport-level failure reading the request body (for example the client
            // disconnecting mid-request), not malformed JSON - that is the JsonProcessingException above.
            // Report it as a bad request on a best-effort basis rather than letting it escape the servlet.
            LOG.warn("Failed to read request body", ioex);
            handleError(response, OBJECT_MAPPER.createObjectNode(), HttpServletResponse.SC_BAD_REQUEST,
                        "Unable to read request body");
        } catch (GraphHttpException ex) {
            // ABAC rejects requests it can't evaluate
            handleError(response, OBJECT_MAPPER.createObjectNode(), ex.getStatusCode(), ex.getMessage());
        }
    }
}
