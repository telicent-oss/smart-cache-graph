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

package io.telicent.smart.cache.graph;

import io.telicent.core.MainSmartCacheGraph;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Uses only production dependencies: the system module's historical fixture servers are not on this classpath. */
class TestNativeRuntime {
    @Test void productionGraphBuildsWithoutFusekiOrJetty() {
        for(String type:new String[]{"org.apache.jena.fuseki.main.FusekiServer",
                "org.apache.jena.fuseki.servlets.HttpAction","org.eclipse.jetty.server.Server"}) {
            assertThrows(ClassNotFoundException.class,()->Class.forName(type));
        }
        var properties=new java.util.Properties();
        properties.setProperty("JWKS_URL","disabled");
        properties.setProperty("scg.disable.kafka","true");
        io.telicent.smart.cache.configuration.Configurator.setSingleSource(
                new io.telicent.smart.cache.configuration.sources.PropertiesSource(properties));
        try (var server=MainSmartCacheGraph.build("--mem","/ds","--port","0","--localhost")) {
            assertNotNull(server.getDataAccessPointRegistry().get("/ds"));
        } finally {
            io.telicent.smart.cache.configuration.Configurator.reset();
        }
    }
}
