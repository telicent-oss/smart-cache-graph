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

import jakarta.servlet.http.*;
import org.apache.jena.sparql.util.Context;
import org.apache.jena.sparql.core.DatasetGraph;
public final class GraphRequest {
    public final long id;
    public final org.slf4j.Logger log;
    private final HttpServletRequest request;
    private final HttpServletResponse response;
    private final Context context = new Context();
    private DatasetGraph dataset;
    private GraphDatasetHandle handle;
    public GraphRequest(long id, org.slf4j.Logger log, HttpServletRequest request, HttpServletResponse response) {
        this.id=id; this.log=log; this.request=request; this.response=response;
    }
    public HttpServletRequest getRequest() { return request; }
    public HttpServletResponse getResponse() { return response; }
    public String getRequestHeader(String name) { return request.getHeader(name); }
    public String getRequestParameter(String name) { return request.getParameter(name); }
    public Context getContext() { return context; }
    public DatasetGraph getActiveDSG() { return dataset; }
    public String getDatasetName() { return handle == null ? "" : handle.getName(); }
    public void dataset(GraphDatasetHandle handle) { this.handle=handle; this.dataset=handle.getDataService().getDataset(); }
}
