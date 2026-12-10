/*
 *  Copyright (c) Telicent Ltd.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed
 * under the License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR
 * CONDITIONS OF ANY KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations under the License.
 */
package io.telicent.core.runtime;

import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Bounds form bodies before servlet parameter parsing can consume them without a limit. */
final class GraphFormRequestFilter implements Filter {
    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        var http=(HttpServletRequest)request;
        String type=http.getContentType();
        if (!http.getMethod().equals("POST") || type==null
                || !type.split(";",2)[0].trim().equalsIgnoreCase("application/x-www-form-urlencoded")) {
            chain.doFilter(request,response);
            return;
        }
        HttpServletRequest bounded;
        try {
            byte[] body=GraphProtocolServlet.bodyBytes(http);
            bounded=new FormRequest(http,body);
        } catch(GraphHttpException e) {
            ((HttpServletResponse)response).sendError(e.getStatusCode(),e.getMessage());
            return;
        } catch(IllegalArgumentException e) {
            ((HttpServletResponse)response).sendError(400,"Invalid form encoding");
            return;
        }
        chain.doFilter(bounded,response);
    }

    private static final class FormRequest extends HttpServletRequestWrapper {
        private final Map<String,String[]> parameters;

        FormRequest(HttpServletRequest request,byte[] body) {
            super(request);
            Map<String,List<String>> values=new LinkedHashMap<>();
            parse(request.getQueryString(),values);
            parse(new String(body,StandardCharsets.UTF_8),values);
            Map<String,String[]> result=new LinkedHashMap<>();
            values.forEach((key,value) -> result.put(key,value.toArray(String[]::new)));
            parameters=Collections.unmodifiableMap(result);
        }

        private static void parse(String form,Map<String,List<String>> values) {
            if(form==null || form.isEmpty()) return;
            for(String field:form.split("&")) {
                if(field.isEmpty()) continue;
                String[] pair=field.split("=",2);
                String key=URLDecoder.decode(pair[0],StandardCharsets.UTF_8);
                String value=pair.length==1 ? "" : URLDecoder.decode(pair[1],StandardCharsets.UTF_8);
                values.computeIfAbsent(key,ignored -> new ArrayList<>()).add(value);
            }
        }

        @Override public String getParameter(String name) {
            String[] values=parameters.get(name);
            return values==null ? null : values[0];
        }
        @Override public String[] getParameterValues(String name) {
            String[] values=parameters.get(name);
            return values==null ? null : values.clone();
        }
        @Override public Enumeration<String> getParameterNames() { return Collections.enumeration(parameters.keySet()); }
        @Override public Map<String,String[]> getParameterMap() {
            Map<String,String[]> copy=new LinkedHashMap<>();
            parameters.forEach((key,value) -> copy.put(key,value.clone()));
            return Collections.unmodifiableMap(copy);
        }
    }
}
