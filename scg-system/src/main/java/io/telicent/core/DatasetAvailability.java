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

import io.telicent.core.runtime.GraphRequestPathFilter;

import com.fasterxml.jackson.databind.node.ObjectNode;

import io.telicent.utils.ServletUtils;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.FilterConfig;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.jena.atlas.lib.Version;
import org.apache.jena.atlas.logging.FmtLog;
import io.telicent.core.runtime.GraphLog;
import io.telicent.core.runtime.GraphServer;
import io.telicent.core.runtime.GraphLifecycle;
import io.telicent.core.runtime.GraphDatasetHandle;
import io.telicent.core.runtime.GraphDatasetRegistry;
import io.telicent.core.runtime.GraphService;
import io.telicent.core.runtime.GraphEndpointSet;
import io.telicent.core.runtime.GraphOperation;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.tdb2.store.DatasetGraphSwitchable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;

import static io.telicent.backup.utils.JsonFileUtils.OBJECT_MAPPER;

public class DatasetAvailability implements GraphLifecycle {

    /**
     * {@code Retry-After} (seconds) sent with the 503 for requests rejected while an RO Compaction switches over
     */
    static final String RETRY_AFTER_SWITCHING_SECONDS = "1";


    private static final String VERSION =
            Version.versionForClass(DatasetAvailability.class).orElse("<development>");
    private static final String LABELS_PREFIX = "/$/labels/";
    /**
     * First path segment, after the dataset name, of the custom access servlets e.g. {@code /<dataset>/access/query}
     */
    private static final String ACCESS_SEGMENT = "access";
    /**
     * The read-only access servlets. These are plain servlets rather than SC Graph endpoints, so cannot be classified via
     * the dataset's {@link GraphService}. This is deliberately an allow-list so any future access path defaults to being
     * treated as a write.
     */
    static final Set<String> READ_ONLY_ACCESS_PATHS = Set.of("query", "triples", "labels");
    // S3077: Publish immutable snapshots by replacing the volatile reference; do not mutate a published value.
    @SuppressWarnings("java:S3077")
    private volatile Set<String> datasetNames = Set.of();
    // S3077: Publish immutable snapshots by replacing the volatile reference; do not mutate a published value.
    @SuppressWarnings("java:S3077")
    private volatile Map<String, DatasetGraphSwitchable> datasetsByPath = Map.of();
    // S3077: Publish immutable snapshots by replacing the volatile reference; do not mutate a published value.
    @SuppressWarnings("java:S3077")
    private volatile Map<String, GraphService> servicesByPath = Map.of();

    /**
     * SC Graph operations that only read the dataset. GraphQL queries run in a read transaction and the GraphQL endpoint
     * has no mutations, so it is a read too.
     */
    static final Set<GraphOperation> READ_OPERATIONS =
            Set.of(GraphOperation.Query, GraphOperation.GSP_R, GraphOperation.GSP_Direct_R, GraphOperation.PREFIXES_R,
                   GraphOperation.GRAPHQL);

    @Override
    public String name() {
        return "Dataset Availability Filter";
    }

    @Override
    public void prepare(GraphServer.Builder serverBuilder, Set<String> datasetNames, Model configModel) {
        FmtLog.info(GraphLog.configLog, "Telicent Dataset Availability Filter Module (%s)", VERSION);
        this.datasetNames = Set.copyOf(new HashSet<>(datasetNames));
        serverBuilder.addFilter("/*", new DatasetAvailabilityFilter());
    }

    @Override
    public void configured(GraphServer.Builder serverBuilder, GraphDatasetRegistry dapRegistry, Model configModel) {
        Map<String, DatasetGraphSwitchable> datasets = new LinkedHashMap<>();
        Map<String, GraphService> services = new LinkedHashMap<>();
        if (dapRegistry != null) {
            for (GraphDatasetHandle dap : dapRegistry.accessPoints()) {
                services.put(dap.getName(), dap.getDataService());
                DatasetGraphSwitchable dsg = CompactionService.getTDB2(dap.getDataService().getDataset());
                if (dsg != null) {
                    datasets.put(dap.getName(), dsg);
                }
            }
        }
        this.datasetsByPath = Map.copyOf(datasets);
        this.servicesByPath = Map.copyOf(services);
        // Before anything is served, find out whether any of these datasets was left part way through a restore
        datasets.forEach((name, dsg) -> RestoreMarkerStore.recover(dsg, name));
    }

    static Optional<String> datasetNameForPath(String requestUri, Set<String> datasetNames) {
        if (requestUri == null || requestUri.isBlank() || "/".equals(requestUri)) {
            return Optional.empty();
        }

        if (requestUri.startsWith(LABELS_PREFIX)) {
            return datasetNameFromSuffix(requestUri.substring(LABELS_PREFIX.length()), datasetNames);
        }

        if (requestUri.startsWith("/$/")) {
            return Optional.empty();
        }

        return datasetNameFromSuffix(requestUri.substring(1), datasetNames);
    }

    static Optional<DatasetGraphSwitchable> datasetForPath(String requestUri,
                                                           Set<String> datasetNames,
                                                           Map<String, DatasetGraphSwitchable> datasetsByPath) {
        return datasetNameForPath(requestUri, datasetNames).map(datasetsByPath::get);
    }

    private static Optional<String> datasetNameFromSuffix(String suffix, Set<String> datasetNames) {
        String firstSegment = firstPathSegment(suffix);
        if (firstSegment == null) {
            return Optional.empty();
        }

        String datasetName = "/" + firstSegment;
        if (!datasetNames.contains(datasetName)) {
            return Optional.empty();
        }
        return Optional.of(datasetName);
    }

    private static String firstPathSegment(String path) {
        if (path == null || path.isBlank()) {
            return null;
        }

        int slash = path.indexOf('/');
        String segment = slash >= 0 ? path.substring(0, slash) : path;
        return segment.isBlank() ? null : segment;
    }

    /**
     * Decides whether a request to a dataset only reads it, so may proceed during an RO Compaction.
     * <p>
     * Reads are: GET, HEAD and OPTIONS requests; POSTs to an endpoint whose operations are all read-only (e.g. a SPARQL
     * query or GraphQL endpoint); label lookups; the read-only {@code /access/*} servlets; and SPARQL queries POSTed to the dataset itself. Anything else, including
     * operations this filter can't classify, is treated as a write.
     * </p>
     *
     * @param request     Request
     * @param datasetName Dataset name, e.g. {@code /knowledge}
     * @param service     The dataset's data service, if known
     * @return True if the request only reads the dataset
     */
    static boolean isReadRequest(HttpServletRequest request, String datasetName, GraphService service) {
        String method = request.getMethod();
        if ("GET".equals(method) || "HEAD".equals(method) || "OPTIONS".equals(method)) {
            return true;
        }
        if (!"POST".equals(method)) {
            return false;
        }
        String uri = GraphRequestPathFilter.routedPath(request);
        if (uri.startsWith(LABELS_PREFIX)) {
            // Label lookups read the labels store
            return true;
        }
        String rest = uri.length() > datasetName.length() ? uri.substring(datasetName.length() + 1) : "";
        String endpointName = firstPathSegment(rest);
        if (endpointName == null) {
            // POST to the dataset itself: only a SPARQL query reads
            String contentType = request.getContentType();
            return (contentType != null && contentType.toLowerCase().startsWith("application/sparql-query"))
                    || request.getParameter("query") != null;
        }
        if (ACCESS_SEGMENT.equals(endpointName)) {
            // The access servlets aren't GraphLog endpoints so the endpoint lookup below can't classify them
            String accessPath = firstPathSegment(rest.substring(endpointName.length()).replaceFirst("^/+", ""));
            return accessPath != null && READ_ONLY_ACCESS_PATHS.contains(accessPath);
        }
        if (service == null) {
            return false;
        }
        GraphEndpointSet endpoints = service.getEndpointSet(endpointName);
        return endpoints != null && !endpoints.isEmpty() && READ_OPERATIONS.containsAll(endpoints.operations());
    }

    private final class DatasetAvailabilityFilter implements Filter {

        @Override
        public void init(FilterConfig filterConfig) {
            FmtLog.debug(GraphLog.configLog, "Initiating Telicent Dataset Availability Filter Module");
        }

        @Override
        public void doFilter(ServletRequest servletRequest, ServletResponse servletResponse, FilterChain chain)
                throws IOException, ServletException {
            final var request = (HttpServletRequest) servletRequest;
            final var response = (HttpServletResponse) servletResponse;

            // The routed (decoded) path, not the raw URI: /%6bnowledge/query must be gated like /knowledge/query
            final String path = GraphRequestPathFilter.routedPath(request);
            final Optional<String> datasetName = datasetNameForPath(path, datasetNames);
            final DatasetGraphSwitchable dataset = datasetForPath(path, datasetNames, datasetsByPath)
                    .orElse(null);
            if (dataset == null || datasetName.isEmpty()) {
                chain.doFilter(servletRequest, servletResponse);
                return;
            }
            final Optional<RestoreMarker> incompleteRestore = RestoreMarkerStore.quarantine(dataset);
            if (incompleteRestore.isPresent()) {
                rejectIncompleteRestore(response, datasetName.get(), incompleteRestore.get());
                return;
            }
            final boolean read = isReadRequest(request, datasetName.get(), servicesByPath.get(datasetName.get()));
            try (DatasetMaintenanceRegistry.RequestAdmission admission =
                         DatasetMaintenanceRegistry.admitRequest(dataset, read)) {
                if (admission.allowed()) {
                    chain.doFilter(servletRequest, servletResponse);
                    return;
                }
                response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
                if (admission.switching()) {
                    // An RO Compaction switching to its compacted copy normally takes moments, so tell clients they can
                    // retry almost immediately. Other maintenance (e.g. a restore) can take far longer, so isn't given
                    // a Retry-After, which would only encourage clients to retry repeatedly.
                    response.setHeader("Retry-After", RETRY_AFTER_SWITCHING_SECONDS);
                }
                response.setContentType("application/json");
                response.setCharacterEncoding(StandardCharsets.UTF_8.name());
                response.getWriter().write("{\"error\":\"Dataset " + datasetName.get()
                        + " is temporarily unavailable while " + admission.rejection() + " is in progress.\"}");
            }
        }

        /**
         * Refuses a request to a dataset whose restore never finished
         * <p>
         * Such a dataset may have had some of its stores replaced and not others, so its security labels may no longer
         * describe its data. Serving it would hand out data under the wrong labels, silently, so it is withheld until
         * a restore puts it right. This is not a temporary condition, so no {@code Retry-After} is offered.
         * </p>
         *
         * @param response    Response
         * @param datasetName Dataset name
         * @param marker      The record of the restore that did not finish
         */
        private void rejectIncompleteRestore(HttpServletResponse response, String datasetName, RestoreMarker marker) {
            final ObjectNode body = OBJECT_MAPPER.createObjectNode();
            body.set("incomplete-restore", marker.toJson());
            ServletUtils.handleError(response, body, HttpServletResponse.SC_SERVICE_UNAVAILABLE,
                                     "Dataset " + datasetName + " is not being served: a restore of it did not "
                                             + "complete, so its data and its security labels may be inconsistent. "
                                             + "Restore the dataset again to return it to service.");
        }

        @Override
        public void destroy() {
            FmtLog.debug(GraphLog.configLog, "Destroying Telicent Dataset Availability Filter Module");
        }
    }
}
