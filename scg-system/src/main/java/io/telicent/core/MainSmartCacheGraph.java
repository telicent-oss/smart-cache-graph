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
import io.telicent.core.runtime.GraphServer;
import org.apache.jena.sys.JenaSystem;
/** Production entrypoint. Jena owns graph execution; Core owns HTTP. */
public final class MainSmartCacheGraph {
    private MainSmartCacheGraph() {}
    /**
     * Sends java.util.logging, which Grizzly and Jersey use, to SLF4J, so their messages follow the Logback configuration
     * and format instead of going to stderr in JUL's own format.
     */
    static void routeJavaUtilLogging() {
        if(!org.slf4j.bridge.SLF4JBridgeHandler.isInstalled()) {
            org.slf4j.bridge.SLF4JBridgeHandler.removeHandlersForRootLogger();
            org.slf4j.bridge.SLF4JBridgeHandler.install();
        }
    }
    public static GraphServer build(String... args) { JenaSystem.init(); return SmartCacheGraph.construct(args); }
    public static GraphServer buildAndRun(String... args) { return build(args).start(); }
    public static void main(String... args) throws InterruptedException {
        routeJavaUtilLogging();
        GraphServer server=build(args);
        // Registered before starting: startup (compaction, lifecycle catch-up) can take a long time, and a SIGTERM
        // during it must still stop the services in order rather than exit underneath them.
        Runtime.getRuntime().addShutdownHook(new Thread(server::stop,"sc-graph-shutdown"));
        server.start();
        if(server.isStopping()) return;
        new java.util.concurrent.CountDownLatch(1).await();
    }
}
