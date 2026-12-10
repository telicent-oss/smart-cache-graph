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
import io.telicent.core.runtime.*;
import io.telicent.access.AccessEndpoints;
import io.telicent.backup.BackupEndpoints;
import io.telicent.core.auth.GraphAuthentication;
import io.telicent.graphql.GraphQlEndpoints;
import io.telicent.labels.LabelEndpoints;
import io.telicent.otel.GraphTelemetry;
import java.util.*;
/** Application wiring over Core HTTP and Jena datasets. */
public final class SmartCacheGraph {
    private SmartCacheGraph() {}
    public static final String VERSION=org.apache.jena.atlas.lib.Version.versionForClass(SmartCacheGraph.class).orElse("<development>");
    public static GraphServer.Builder smartCacheGraphBuilder() { return serverBuilder(); }
    public static GraphServer.Builder serverBuilder() { return GraphServer.create().services(modules()).enablePing(true); }
    public static GraphServer construct(String... args) { return serverBuilder().configure(args).build(); }
    public static List<GraphLifecycle> modules() {
        var lifecycle=new DistributionLifecycleService();
        var compaction=new CompactionService();
        var services=new ArrayList<GraphLifecycle>();
        services.add(new CqrsEndpoints());
        // Startup compaction runs before Kafka ingest starts, then again once ingest has caught up (see CompactionService)
        services.add(compaction.beforeIngest());
        if(!kafkaDisabled()) services.add(new GraphIngestionService(lifecycle));
        services.addAll(List.of(new GraphAuthentication(),new GraphTelemetry(),new MemoryReportingService(),
                new VersionInfoEndpoints(),new GraphQlEndpoints(),new RequestIdService(),
                new DatasetAvailability(),new ReadinessEndpoints(),lifecycle,
                new BackupEndpoints(),new LabelEndpoints(),new AccessEndpoints(),compaction));
        return List.copyOf(services);
    }
    /**
     * Whether Kafka ingest is switched off, as on main: the {@code scg.disable.kafka} configuration value (including the
     * {@code SCG_DISABLE_KAFKA} environment variable) or, failing that, the {@code -Dscg.disable.kafka} system property,
     * which the benchmarks and the migration doc use.
     */
    static boolean kafkaDisabled() {
        String disabled=io.telicent.smart.cache.configuration.Configurator.get("scg.disable.kafka");
        if(disabled==null) disabled=System.getProperty("scg.disable.kafka");
        return Boolean.parseBoolean(disabled);
    }
}
