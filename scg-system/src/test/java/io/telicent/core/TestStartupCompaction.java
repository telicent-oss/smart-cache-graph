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

import io.telicent.core.runtime.GraphLifecycle;
import io.telicent.core.runtime.GraphServer;
import io.telicent.backup.services.BackupJobManager;
import io.telicent.smart.cache.configuration.Configurator;
import org.apache.jena.sparql.core.DatasetGraphFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

class TestStartupCompaction {
    @AfterEach void reset() {
        CompactionService.ingestRemaining=io.telicent.core.runtime.KafkaRuntime::remaining;
        CompactionService.ingestLaunched=io.telicent.core.runtime.KafkaRuntime::launched;
        CompactionService.catchUpCheckInterval=Duration.ofSeconds(10);
        Configurator.reset();
    }
    private static GraphServer server(CompactionService compaction,GraphLifecycle... between) {
        var services=new ArrayList<GraphLifecycle>(); services.add(compaction.beforeIngest()); services.addAll(List.of(between)); services.add(compaction);
        return GraphServer.create().port(0).loopback(true).services(services).add("/ds",DatasetGraphFactory.createTxnMem()).build();
    }

    @Test void modulesCompactBeforeIngestThenAfter() {
        var modules=SmartCacheGraph.modules();
        int ingest=-1, compaction=-1, before=-1;
        for(int i=0;i<modules.size();i++) {
            var module=modules.get(i);
            if(module instanceof GraphIngestionService) ingest=i;
            else if(module instanceof CompactionService) compaction=i;
            else if(module.name().equals("Startup compaction before Kafka ingest")) before=i;
        }
        assertTrue(before>=0 && ingest>before && compaction>ingest,"before="+before+" ingest="+ingest+" after="+compaction);
    }

    @Test void firstPassRunsBeforeTheServicesAfterIt() {
        var compaction=new CompactionService();
        AtomicReference<Integer> passesSeenByIngest=new AtomicReference<>();
        GraphLifecycle ingest=new GraphLifecycle() {
            @Override public void serverAfterStarting(GraphServer server) { passesSeenByIngest.set(compaction.startupPasses.get()); }
        };
        CompactionService.ingestLaunched=() -> 0;
        try(var server=server(compaction,ingest).start()) {
            assertEquals(1,passesSeenByIngest.get(),"compacted before ingest started");
            assertEquals(1,compaction.startupPasses.get(),"no second pass without Kafka ingest");
        }
    }

    @Test void secondPassWaitsForIngestToCatchUp() {
        var compaction=new CompactionService();
        CompactionService.ingestLaunched=() -> 1;
        CompactionService.catchUpCheckInterval=Duration.ofMillis(20);
        Queue<Long> lag=new ConcurrentLinkedQueue<>(List.of(500L,0L,40L,0L));
        CompactionService.ingestRemaining=() -> { Long next=lag.poll(); return next==null ? 0L : next; };
        try(var server=server(compaction).start()) {
            assertEquals(1,compaction.startupPasses.get());
            await().atMost(Duration.ofSeconds(5)).until(() -> compaction.startupPasses.get()==2);
            assertTrue(lag.isEmpty(),"a single zero between non-zero readings isn't caught up");
        }
    }

    @Test void secondPassIsSkippedIfIngestNeverCatchesUp() throws Exception {
        var props=new Properties(); props.setProperty(CompactionService.COMPACTION_CATCHUP_TIMEOUT,"PT0.2S");
        Configurator.addSource(new io.telicent.smart.cache.configuration.sources.PropertiesSource(props));
        var compaction=new CompactionService();
        CompactionService.ingestLaunched=() -> 1;
        CompactionService.catchUpCheckInterval=Duration.ofMillis(20);
        CompactionService.ingestRemaining=() -> 1000L;
        try(var server=server(compaction).start()) {
            Thread.sleep(600);
            assertEquals(1,compaction.startupPasses.get());
        }
    }

    @Test void shutdownDoesNotWaitPastItsBudgetForARunningCompaction() throws Exception {
        var props=new Properties(); props.setProperty(GraphServer.SHUTDOWN_TIMEOUT,"500");
        Configurator.addSource(new io.telicent.smart.cache.configuration.sources.PropertiesSource(props));
        var compaction=new CompactionService();
        CompactionService.ingestLaunched=() -> 0;
        var closed=new java.util.concurrent.atomic.AtomicBoolean();
        var tracked=new org.apache.jena.sparql.core.DatasetGraphWrapper(DatasetGraphFactory.createTxnMem()) {
            @Override public void close() { closed.set(true); super.close(); }
        };
        var server=GraphServer.create().port(0).loopback(true).services(List.of(compaction.beforeIngest(),compaction)).add("/ds",tracked).build().start();
        CountDownLatch release=new CountDownLatch(1);
        compaction.jobExecutor().submit(() -> { try { release.await(); } catch(InterruptedException e) { Thread.currentThread().interrupt(); } });
        long started=System.nanoTime();
        server.stop();
        long took=TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-started);
        release.countDown();
        assertTrue(took<3000,"took "+took+" ms");
        assertFalse(closed.get(),"not closed under a running compaction");
    }

    @Test void backupJobManagerCloseIsBounded() {
        var manager=new BackupJobManager();
        CountDownLatch release=new CountDownLatch(1);
        manager.submit("Backup","/$/backups/jobs/",() -> { release.await(); return new io.telicent.backup.services.BackupOperationResponse(200,io.telicent.backup.utils.JsonFileUtils.OBJECT_MAPPER.createObjectNode()); });
        await().atMost(Duration.ofSeconds(5)).until(() -> manager.listJobs().toString().contains("RUNNING"));
        assertFalse(manager.close(Duration.ofMillis(200)));
        release.countDown();
        assertTrue(manager.close(Duration.ofSeconds(5)));
    }
}
