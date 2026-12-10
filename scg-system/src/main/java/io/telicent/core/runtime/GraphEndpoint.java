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

import org.apache.jena.sparql.util.Context;
public final class GraphEndpoint {
    public static GraphEndpoint create(GraphOperation operation,String name) { return new GraphEndpoint(name,operation,new Context()); }
    private final String name;
    private final GraphOperation operation;
    private final Context context;
    private GraphHandler processor;
    private final java.util.concurrent.atomic.LongAdder succeeded=new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder failed=new java.util.concurrent.atomic.LongAdder();
    public void succeeded() { succeeded.increment(); }
    public void failed() { failed.increment(); }
    public long successfulRequests() { return succeeded.sum(); }
    public long failedRequests() { return failed.sum(); }
    public GraphEndpoint(String name, GraphOperation operation, Context context) {
        this.name = name; this.operation = operation; this.context = context;
    }
    public String getName() { return name; }
    public boolean isUnnamed() { return name.isEmpty(); }
    public GraphOperation getOperation() { return operation; }
    public Context getContext() { return context; }
    public void setProcessor(GraphHandler processor) { this.processor = processor; }
    public GraphHandler getProcessor() { return processor; }
}
