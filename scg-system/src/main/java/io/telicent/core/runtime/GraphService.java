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
import org.apache.jena.sparql.core.DatasetGraph;
public final class GraphService {
    public static Builder newBuilder() { return new Builder(); }
    public static Builder newBuilder(DatasetGraph dataset) { return new Builder().dataset(dataset); }
    public static final class Builder {
        private DatasetGraph dataset;
        private final List<GraphEndpoint> endpoints = new ArrayList<>();
        public Builder dataset(DatasetGraph dataset) { this.dataset=dataset; return this; }
        public Builder addEndpoint(GraphOperation operation) { return addEndpoint(operation, ""); }
        public Builder addEndpoint(GraphOperation operation,String name) {
            endpoints.add(new GraphEndpoint(name,operation,new org.apache.jena.sparql.util.Context())); return this;
        }
        public GraphService build() { var service=new GraphService(dataset); endpoints.forEach(service::addEndpoint); return service; }
    }
    private final Map<String,java.util.concurrent.atomic.LongAdder> requests=new java.util.concurrent.ConcurrentHashMap<>();
    public void recordRequest(GraphOperation operation) { requests.computeIfAbsent(operation.name(),key -> new java.util.concurrent.atomic.LongAdder()).increment(); }
    public Map<String,Long> requestCounts() {
        Map<String,Long> snapshot=new LinkedHashMap<>(); requests.forEach((key,value) -> snapshot.put(key,value.sum())); return snapshot;
    }
    private final DatasetGraph dataset;
    private final List<GraphEndpoint> endpoints = new ArrayList<>();
    public GraphService(DatasetGraph dataset) { this.dataset = dataset; }
    public DatasetGraph getDataset() { return dataset; }
    public List<GraphEndpoint> getEndpoints() { return Collections.unmodifiableList(endpoints); }
    public List<GraphEndpoint> getEndpoints(GraphOperation operation) { return endpoints.stream().filter(e -> operation.equals(e.getOperation())).toList(); }
    public void forEachEndpoint(java.util.function.Consumer<GraphEndpoint> visitor) { endpoints.forEach(visitor); }
    public Set<GraphOperation> getOperations() { return endpoints.stream().map(GraphEndpoint::getOperation).collect(java.util.stream.Collectors.toSet()); }
    public GraphEndpointSet getEndpointSet(String name) { return new GraphEndpointSet(endpoints.stream().filter(e -> e.getName().equals(name)).toList()); }
    public void addEndpoint(GraphEndpoint endpoint) { endpoints.add(endpoint); }
}
