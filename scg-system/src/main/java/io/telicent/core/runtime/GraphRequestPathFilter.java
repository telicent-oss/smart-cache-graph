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

import jakarta.servlet.*;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;
import java.util.Locale;

/**
 * Rejects requests whose raw path is not already in normal form, before any other filter sees them.
 * <p>
 * Grizzly decodes and normalises the request path before it picks a servlet, but filters that look at the raw request
 * URI (authentication path exclusions, dataset availability, endpoint selection) would see something different. A
 * path such as {@code /$/stats/../backups/list} could then match an unauthenticated exclusion while being routed to
 * a protected servlet. Rather than make every such check normalise for itself, ambiguous paths are refused: dot
 * segments, empty segments, encoded dots/slashes/backslashes/NULs, backslashes and path parameters ({@code ;}). No
 * Graph endpoint needs any of these (graph names are passed as query parameters).
 * </p>
 */
public final class GraphRequestPathFilter implements Filter {

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        if (request instanceof HttpServletRequest http && !isNormalPath(http.getRequestURI())) {
            ((HttpServletResponse) response).sendError(400, "Invalid request path");
            return;
        }
        chain.doFilter(request, response);
    }

    /**
     * The decoded, normalised path the servlet container routed the request on (servlet path plus path info). Use
     * this, not {@link HttpServletRequest#getRequestURI()}, when deciding what a request is for: the raw URI may
     * percent-encode ordinary characters ({@code /%6bnowledge/query}) and so not match a dataset or endpoint name
     * that routing nevertheless matched.
     *
     * @param request Request
     * @return Decoded path
     */
    public static String routedPath(HttpServletRequest request) {
        String servletPath = request.getServletPath();
        String pathInfo = request.getPathInfo();
        return (servletPath == null ? "" : servletPath) + (pathInfo == null ? "" : pathInfo);
    }

    /**
     * Whether a raw (undecoded) request path is unambiguous
     *
     * @param rawPath Raw request path, without query string
     * @return True if the path can be used as-is
     */
    public static boolean isNormalPath(String rawPath) {
        if (rawPath == null || rawPath.isEmpty() || rawPath.charAt(0) != '/') {
            return false;
        }
        if (rawPath.indexOf('\\') >= 0 || rawPath.indexOf(';') >= 0 || rawPath.indexOf('\0') >= 0
                || rawPath.contains("//")) {
            return false;
        }
        String lower = rawPath.toLowerCase(Locale.ROOT);
        if (lower.contains("%2e") || lower.contains("%2f") || lower.contains("%5c") || lower.contains("%00")
                || lower.contains("%3b")) {
            return false;
        }
        for (String segment : rawPath.split("/", -1)) {
            if (segment.equals(".") || segment.equals("..")) {
                return false;
            }
        }
        return true;
    }
}
