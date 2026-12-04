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

import io.telicent.smart.cache.configuration.Configurator;
import io.telicent.smart.cache.configuration.sources.PropertiesSource;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.sparql.core.DatasetGraphFactory;
import org.apache.jena.sparql.core.DatasetGraphWrapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.junit.jupiter.api.Assertions.*;

class TestGraphServerLifecycle {
    @AfterEach void reset() { Configurator.reset(); }

    /** Records whether it was closed. */
    static class Tracked extends DatasetGraphWrapper {
        final AtomicBoolean closed=new AtomicBoolean();
        Tracked() { super(DatasetGraphFactory.createTxnMem()); }
        @Override public void close() { closed.set(true); super.close(); }
    }
    private static GraphServer.Builder builder() { return GraphServer.create().port(0).loopback(true); }

    @Test void shutdownDuringStartupStopsStartupGoingFurther() throws Exception {
        CountDownLatch blocked=new CountDownLatch(1), release=new CountDownLatch(1);
        List<String> events=new CopyOnWriteArrayList<>();
        var tracked=new Tracked();
        GraphLifecycle slow=new GraphLifecycle() {
            @Override public void serverAfterStarting(GraphServer server) {
                events.add("slow started"); blocked.countDown();
                try { release.await(10,TimeUnit.SECONDS); } catch(InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            @Override public void serverStopped(GraphServer server) { events.add("slow stopped"); release.countDown(); }
        };
        GraphLifecycle later=new GraphLifecycle() {
            @Override public void serverAfterStarting(GraphServer server) { events.add("later started"); }
            @Override public void serverStopped(GraphServer server) { events.add("later stopped"); }
        };
        var server=builder().services(List.of(slow,later)).add("/ds",tracked).build();
        var starting=CompletableFuture.supplyAsync(server::start);
        assertTrue(blocked.await(10,TimeUnit.SECONDS));
        server.stop();  // as the shutdown hook would, from another thread
        assertSame(server,starting.get(10,TimeUnit.SECONDS));
        assertTrue(server.isStopping());
        assertFalse(events.contains("later started"),events.toString());
        assertTrue(events.containsAll(List.of("slow stopped","later stopped")),events.toString());
        assertTrue(tracked.closed.get());
    }

    @Test void datasetsLeftOpenAreNotClosedUnderAnyName() {
        var busy=new Tracked(); var idle=new Tracked();
        GraphLifecycle writer=new GraphLifecycle() {
            @Override public void serverStopped(GraphServer server) { server.leaveDatasetsOpen(List.of("busy"),"still writing"); }
        };
        var server=builder().services(List.of(writer)).add("/busy",busy).add("/alias",busy).add("/idle",idle).build().start();
        server.stop();
        assertFalse(busy.closed.get(),"left open, also under its other name");
        assertTrue(idle.closed.get());
    }

    @Test void allDatasetsCanBeLeftOpen() {
        var one=new Tracked(); var two=new Tracked();
        GraphLifecycle restore=new GraphLifecycle() {
            @Override public void serverStopped(GraphServer server) { server.leaveAllDatasetsOpen("restore running"); }
        };
        builder().services(List.of(restore)).add("/one",one).add("/two",two).build().start().stop();
        assertFalse(one.closed.get()); assertFalse(two.closed.get());
    }

    @Test void servicesShareOneShutdownBudget() {
        Properties config=new Properties(); config.setProperty(GraphServer.SHUTDOWN_TIMEOUT,"600");
        Configurator.addSource(new PropertiesSource(config));
        List<Duration> given=new CopyOnWriteArrayList<>();
        java.util.function.Supplier<GraphLifecycle> waiter=() -> new GraphLifecycle() {
            @Override public void serverStopped(GraphServer server) {
                Duration left=server.shutdownTimeLeft(Duration.ofSeconds(20)); given.add(left);
                try { Thread.sleep(left.toMillis()); } catch(InterruptedException e) { Thread.currentThread().interrupt(); }
            }
        };
        var server=builder().services(List.of(waiter.get(),waiter.get())).add("/ds",DatasetGraphFactory.createTxnMem()).build().start();
        long started=System.nanoTime();
        server.stop();
        long took=TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-started);
        assertEquals(2,given.size());
        assertTrue(given.get(0).toMillis()<=600,given.toString());
        assertTrue(given.get(1).toMillis()<50,"the first service used the budget: "+given);
        assertTrue(took<3000,"took "+took+" ms");
    }

    @Test void timeLeftIsUnboundedBeforeShutdownButCappedByTheLimit() {
        var server=builder().services(List.of()).add("/ds",DatasetGraphFactory.createTxnMem()).build();
        assertEquals(Duration.ofSeconds(3),server.shutdownTimeLeft(Duration.ofSeconds(3)));
        server.stop();
    }

    /** A servlet that holds a write transaction on the dataset until released, ignoring interrupts */
    private static jakarta.servlet.http.HttpServlet holdingWriter(DatasetGraph dataset,CountDownLatch inside,CountDownLatch release,List<String> events) {
        return new jakarta.servlet.http.HttpServlet() {
            @Override protected void doPost(jakarta.servlet.http.HttpServletRequest request,jakarta.servlet.http.HttpServletResponse response) {
                dataset.begin(org.apache.jena.query.ReadWrite.WRITE);
                try {
                    inside.countDown();
                    long until=System.nanoTime()+Duration.ofSeconds(10).toNanos();
                    while(release.getCount()>0 && System.nanoTime()<until) {
                        try { release.await(50,TimeUnit.MILLISECONDS); } catch(InterruptedException e) { /* ignores interruption, as a slow update might */ }
                    }
                    dataset.commit();
                } finally { dataset.end(); events.add("handler finished"); }
            }
        };
    }
    private static CompletableFuture<java.net.http.HttpResponse<String>> post(GraphServer server,String path) {
        return java.net.http.HttpClient.newHttpClient().sendAsync(
                java.net.http.HttpRequest.newBuilder(java.net.URI.create(server.getBaseUri()+path))
                        .POST(java.net.http.HttpRequest.BodyPublishers.noBody()).build(),
                java.net.http.HttpResponse.BodyHandlers.ofString());
    }

    @Test void datasetIsNotClosedWhileARequestStillUsesIt() throws Exception {
        Properties config=new Properties(); config.setProperty(GraphServer.SHUTDOWN_TIMEOUT,"500");
        Configurator.setSingleSource(new PropertiesSource(config));
        List<String> events=new CopyOnWriteArrayList<>();
        var tracked=new Tracked() { @Override public void close() { events.add("dataset closed"); super.close(); } };
        CountDownLatch inside=new CountDownLatch(1), release=new CountDownLatch(1);
        var server=builder().add("/ds",tracked).addServlet("/hold",holdingWriter(tracked,inside,release,events)).build().start();
        post(server,"/hold");
        assertTrue(inside.await(10,TimeUnit.SECONDS));
        try {
            server.stop();  // the handler outlives the HTTP shutdown time
            assertFalse(tracked.closed.get(),"closed under a running request: "+events);
        } finally { release.countDown(); }
    }

    @Test void shutdownWaitsForARunningRequestBeforeClosingDatasets() throws Exception {
        Properties config=new Properties(); config.setProperty(GraphServer.SHUTDOWN_TIMEOUT,"10000");
        Configurator.setSingleSource(new PropertiesSource(config));
        List<String> events=new CopyOnWriteArrayList<>();
        var tracked=new Tracked() { @Override public void close() { events.add("dataset closed"); super.close(); } };
        CountDownLatch inside=new CountDownLatch(1), release=new CountDownLatch(1);
        var server=builder().add("/ds",tracked).addServlet("/hold",holdingWriter(tracked,inside,release,events)).build().start();
        post(server,"/hold");
        assertTrue(inside.await(10,TimeUnit.SECONDS));
        // The handler finishes within the HTTP shutdown time: datasets close only after it has finished
        CompletableFuture.runAsync(() -> {
            try { Thread.sleep(1500); } catch(InterruptedException e) { Thread.currentThread().interrupt(); }
            release.countDown();
        });
        server.stop();
        assertTrue(tracked.closed.get());
        assertEquals(List.of("handler finished","dataset closed"),events);
    }
}
