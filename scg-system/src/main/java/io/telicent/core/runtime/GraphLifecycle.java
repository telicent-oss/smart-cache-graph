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

import java.util.Set;
import org.apache.jena.rdf.model.Model;
/** Application services with explicit configuration, startup and shutdown ownership. */
public interface GraphLifecycle {
    default String name() { return getClass().getSimpleName(); }
    default void prepare(GraphServer.Builder builder, Set<String> names, Model model) {}
    default void configured(GraphServer.Builder builder, GraphDatasetRegistry registry, Model model) {
        registry.accessPoints().forEach(dataset -> configDataAccessPoint(dataset, model));
    }
    default void configDataAccessPoint(GraphDatasetHandle dataset, Model model) {}
    default void serverBeforeStarting(GraphServer server) {}
    default void serverAfterStarting(GraphServer server) {}
    default void serverStopped(GraphServer server) {}
}
