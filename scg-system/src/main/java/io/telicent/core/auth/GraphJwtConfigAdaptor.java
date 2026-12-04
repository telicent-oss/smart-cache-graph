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

package io.telicent.core.auth;

import io.telicent.smart.caches.configuration.auth.TelicentConfigurationAdaptor;
import io.telicent.core.runtime.GraphServer;

/**
 * A configuration adaptor between SC Graph runtime and the Telicent Core's variant of the JWT Servlet Auth library's
 * automatic configuration mechanism
 */
final class GraphJwtConfigAdaptor extends TelicentConfigurationAdaptor {

    private final GraphServer.Builder serverBuilder;

    /**
     * Creates a new configuration adaptor
     *
     * @param serverBuilder SC Graph Server builder
     */
    public GraphJwtConfigAdaptor(GraphServer.Builder serverBuilder) {
        this.serverBuilder = serverBuilder;
    }

    @Override
    public void setAttribute(String attribute, Object value) {
        this.serverBuilder.setServletAttribute(attribute, value);
    }

    @Override
    public Object getAttribute(String attribute) {
        return this.serverBuilder.getServletAttribute(attribute);
    }
}
