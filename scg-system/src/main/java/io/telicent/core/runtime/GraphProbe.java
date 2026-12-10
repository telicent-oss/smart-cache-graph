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

/**
 * A health probe answered on the server's network I/O thread instead of the worker pool, so Kubernetes gets an answer
 * even when every worker is busy with slow queries.
 * <p>
 * Implementations <strong>must not block</strong>: read in-memory state only, no I/O, no locks a request might hold.
 * Servlet filters (authentication, CORS, request IDs, request metrics) don't apply to probes.
 * </p>
 */
@FunctionalInterface
public interface GraphProbe {
    /** The response to a probe request */
    record Response(int status, String contentType, byte[] body) { }

    /** Evaluates the probe */
    Response evaluate();
}
