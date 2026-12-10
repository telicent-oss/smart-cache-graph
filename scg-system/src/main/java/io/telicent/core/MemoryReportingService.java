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

package io.telicent.core;

import io.telicent.smart.cache.configuration.Configurator;
import io.telicent.smart.cache.observability.RuntimeInfo;
import io.telicent.smart.cache.projectors.utils.PeriodicAction;
import org.apache.jena.atlas.lib.Version;
import org.apache.jena.atlas.logging.FmtLog;
import io.telicent.core.runtime.GraphLog;
import io.telicent.core.runtime.GraphServer;
import io.telicent.core.runtime.GraphLifecycle;
import org.apache.jena.rdf.model.Model;

import java.time.Duration;
import java.util.Set;

/**
 * A SC Graph module that periodically reports memory usage information to the logs
 */
public class MemoryReportingService implements GraphLifecycle {
    private PeriodicAction memoryReporter;

    private static final String VERSION = Version.versionForClass(MemoryReportingService.class).orElse("<development>");

    @Override
    public String name() {
        return "Memory Info Reporting Module";
    }

    @Override
    public void prepare(GraphServer.Builder serverBuilder, Set<String> datasetNames, Model configModel) {
        FmtLog.info(GraphLog.configLog, "Memory Info Reporting Module (%s)", VERSION);

        long interval = Configurator.get("MEMORY_INFO_INTERVAL", Long::parseLong, 5L);
        if (interval > 0) {
            FmtLog.info(GraphLog.configLog, "Configured to report memory information every %d minutes", interval);
            this.memoryReporter = new PeriodicAction(() -> RuntimeInfo.printMemoryInfo(GraphLog.configLog), Duration.ofMinutes(interval));
            serverBuilder.setServletAttribute(this.getClass().getCanonicalName(), memoryReporter);
            memoryReporter.autoTrigger();
        } else {
            GraphLog.configLog.info("Memory information reporting disabled, MEMORY_INFO_INTERVAL set to negative value");
        }
    }

    @Override
    public void serverStopped(GraphServer server) {
        PeriodicAction memoryReporter = this.memoryReporter;
        if(memoryReporter==null && server!=null) memoryReporter =
                (PeriodicAction) server.getServletContext().getAttribute(this.getClass().getCanonicalName());
        if (memoryReporter != null) {
            memoryReporter.cancelAutoTrigger();
        }
    }
}
