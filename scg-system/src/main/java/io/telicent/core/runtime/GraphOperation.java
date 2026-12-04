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

package io.telicent.core.runtime;

import java.util.*;
/** Product operations, independent of the HTTP server implementation. */
public record GraphOperation(String uri, String name, String description) {
    private static final Map<String, GraphOperation> OPERATIONS = new java.util.concurrent.ConcurrentHashMap<>();
    public static final String NS = "http://jena.apache.org/fuseki#";
    public static GraphOperation alloc(String uri, String name, String description) {
        return OPERATIONS.computeIfAbsent(uri, key -> new GraphOperation(key, name, description));
    }
    public static final GraphOperation Query = alloc(NS+"query", "query", "SPARQL query");
    public static final GraphOperation Update = alloc(NS+"update", "update", "SPARQL update");
    public static final GraphOperation GSP_R = alloc(NS+"gsp-r", "gsp-r", "Graph Store read");
    public static final GraphOperation GSP_RW = alloc(NS+"gsp-rw", "gsp-rw", "Graph Store write");
    public static final GraphOperation GSP_Direct_R = alloc(NS+"gsp-direct-r", "gsp-direct-r", "Direct Graph Store read");
    public static final GraphOperation PREFIXES_R = alloc(NS+"prefixes", "prefixes", "Prefixes");
    public static final GraphOperation Shacl = alloc(NS+"shacl", "shacl", "SHACL validation");
    public static final GraphOperation Upload = alloc(NS+"upload", "upload", "RDF upload");
    public static final GraphOperation Patch = alloc(NS+"patch", "patch", "RDF patch");
    public static final GraphOperation GRAPHQL = alloc("https://telicent.io/fuseki/modules/graphql#graphql", "graphql", "GraphQL query");
    public static GraphOperation forUri(String uri) { return OPERATIONS.get(uri); }
    public String getName() { return name; }
    public String getDescription() { return description; }
}
