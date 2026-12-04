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

import io.telicent.smart.cache.server.jaxrs.applications.Server;
import io.telicent.smart.cache.server.jaxrs.applications.ServerBuilder;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import org.apache.jena.assembler.Assembler;
import org.apache.jena.query.*;
import org.apache.jena.rdf.model.*;
import org.apache.jena.riot.RDFDataMgr;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.sparql.util.Context;
import org.apache.jena.sparql.util.Symbol;
import org.apache.jena.tdb2.TDB2Factory;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Owns HTTP, datasets and the application services; no Fuseki server is involved. */
public final class GraphServer implements AutoCloseable {
    private final Server http;
    private final GraphDatasetRegistry registry;
    private final List<GraphLifecycle> services;
    private final AtomicBoolean stopped = new AtomicBoolean();
    /**
     * Total time a shutdown may take, in milliseconds (default 25000, inside Kubernetes' default 30 s grace period).
     * Stopping Kafka ingest, draining HTTP and waiting for compaction, backup and restore jobs all come out of it.
     */
    public static final String SHUTDOWN_TIMEOUT = "SHUTDOWN_TIMEOUT";
    private volatile long shutdownDeadline = Long.MAX_VALUE;
    private final Set<String> datasetsLeftOpen = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private volatile String allDatasetsLeftOpen;
    private final InFlightRequests inFlight;
    private final Object httpLock = new Object();
    private GraphServer(Server http, GraphDatasetRegistry registry, List<GraphLifecycle> services, InFlightRequests inFlight) {
        this.http=http; this.registry=registry; this.services=services; this.inFlight=inFlight;
    }

    /**
     * Counts requests inside the servlet chain, including asynchronous ones until they complete. Grizzly's graceful
     * shutdown returns when its grace period ends even if a handler is still running, so shutdown uses this to know
     * whether a request may still be using a dataset. Once closing, new requests get 503 without reaching a dataset.
     */
    static final class InFlightRequests implements Filter {
        private final Object lock=new Object();
        private int active;
        private boolean closing;
        @Override public void doFilter(jakarta.servlet.ServletRequest request,jakarta.servlet.ServletResponse response,
                                       jakarta.servlet.FilterChain chain) throws java.io.IOException, jakarta.servlet.ServletException {
            synchronized(lock) {
                if(closing) { ((HttpServletResponse)response).sendError(503,"Server is shutting down"); return; }
                active++;
            }
            boolean async=false;
            try {
                chain.doFilter(request,response);
                if(request.isAsyncStarted()) {
                    request.getAsyncContext().addListener(new jakarta.servlet.AsyncListener() {
                        @Override public void onComplete(jakarta.servlet.AsyncEvent event) { finished(); }
                        @Override public void onTimeout(jakarta.servlet.AsyncEvent event) { }
                        @Override public void onError(jakarta.servlet.AsyncEvent event) { }
                        @Override public void onStartAsync(jakarta.servlet.AsyncEvent event) { }
                    });
                    async=true;
                }
            } finally {
                if(!async) finished();
            }
        }
        private void finished() { synchronized(lock) { if(--active==0) lock.notifyAll(); } }
        /** Stops admitting requests and waits up to {@code timeout} for running ones; returns how many still run. */
        int closeAndAwait(java.time.Duration timeout) {
            long deadline=System.nanoTime()+timeout.toNanos();
            synchronized(lock) {
                closing=true;
                try {
                    while(active>0) {
                        long left=deadline-System.nanoTime();
                        if(left<=0) break;
                        TimeUnit.NANOSECONDS.timedWait(lock,left);
                    }
                } catch(InterruptedException e) { Thread.currentThread().interrupt(); }
                return active;
            }
        }
    }
    /** Adapts a {@link GraphProbe} to a Grizzly handler that Core runs on the I/O thread */
    private static final class ProbeHandler extends org.glassfish.grizzly.http.server.HttpHandler {
        private final GraphProbe probe;
        private final ProbeCors cors;
        private ProbeHandler(GraphProbe probe,ProbeCors cors) { this.probe=probe; this.cors=cors; }
        @Override public void service(org.glassfish.grizzly.http.server.Request request,org.glassfish.grizzly.http.server.Response response) throws Exception {
            String method=request.getMethod().getMethodString();
            // Probes bypass the servlet filters, so apply the same CORS settings as the CORS filter here
            boolean preflight=cors.apply(request,response);
            if(method.equals("OPTIONS")) {
                if(!preflight) response.setHeader("Allow","GET, HEAD, POST, OPTIONS");
                response.setStatus(200); response.setContentLength(0); return;
            }
            // GET, HEAD and POST, as Fuseki's ping servlet
            if(!method.equals("GET") && !method.equals("HEAD") && !method.equals("POST")) {
                response.setStatus(405); response.setHeader("Allow","GET, HEAD, POST, OPTIONS"); return;
            }
            GraphProbe.Response result=probe.evaluate();
            response.setStatus(result.status());
            response.setContentType(result.contentType());
            response.setContentLength(result.body().length);
            if(!method.equals("HEAD")) response.getOutputStream().write(result.body());
        }
    }

    /**
     * The CORS filter's behaviour (Jetty's {@code CrossOriginFilter} semantics, with preflights answered rather than
     * chained) for probe responses, which don't pass through servlet filters. Uses the server's effective CORS settings.
     */
    static final class ProbeCors {
        private final java.util.List<java.util.regex.Pattern> origins=new ArrayList<>();
        private final boolean anyOrigin;
        private final java.util.Set<String> methods;
        private final java.util.Set<String> headers;
        private final boolean anyHeader;
        private final String methodsValue, headersValue, exposed, maxAge;
        private final boolean credentials;
        ProbeCors(Map<String,String> params) {
            boolean any=false;
            for(String origin:list(params.getOrDefault("allowedOrigins","*"))) {
                if(origin.equals("*")) any=true;
                else origins.add(java.util.regex.Pattern.compile(java.util.regex.Pattern.quote(origin).replace("*","\\E.*\\Q")));
            }
            anyOrigin=any;
            methodsValue=String.join(",",list(params.getOrDefault("allowedMethods","GET,POST,HEAD")));
            methods=new java.util.HashSet<>(list(methodsValue));
            headersValue=String.join(",",list(params.getOrDefault("allowedHeaders","X-Requested-With,Content-Type,Accept,Origin")));
            anyHeader=headersValue.equals("*");
            headers=list(headersValue).stream().map(h -> h.toLowerCase(java.util.Locale.ROOT)).collect(java.util.stream.Collectors.toSet());
            exposed=String.join(",",list(params.getOrDefault("exposedHeaders","")));
            credentials=Boolean.parseBoolean(params.getOrDefault("allowCredentials","true"));
            maxAge=params.getOrDefault("preflightMaxAge","1800");
        }
        private static List<String> list(String csv) {
            return Arrays.stream(csv.split(",")).map(String::trim).filter(v -> !v.isEmpty()).toList();
        }
        /** Adds CORS headers if the request has an allowed Origin; returns true if it was a valid preflight */
        boolean apply(org.glassfish.grizzly.http.server.Request request,org.glassfish.grizzly.http.server.Response response) {
            String origin=request.getHeader("Origin");
            if(origin==null) return false;
            response.addHeader("Vary","Origin");
            if(!anyOrigin && origins.stream().noneMatch(p -> p.matcher(origin).matches())) return false;
            String requestMethod=request.getHeader("Access-Control-Request-Method");
            boolean isPreflight=request.getMethod().getMethodString().equals("OPTIONS") && requestMethod!=null;
            if(isPreflight) {
                if(!methods.contains(requestMethod.trim())) return false;
                String requested=request.getHeader("Access-Control-Request-Headers");
                if(requested!=null && !anyHeader) {
                    for(String header:list(requested)) if(!headers.contains(header.toLowerCase(java.util.Locale.ROOT))) return false;
                }
            }
            response.setHeader("Access-Control-Allow-Origin",origin);
            if(credentials) response.setHeader("Access-Control-Allow-Credentials","true");
            if(isPreflight) {
                response.setHeader("Access-Control-Allow-Methods",methodsValue);
                response.setHeader("Access-Control-Allow-Headers",headersValue);
                response.setHeader("Access-Control-Max-Age",maxAge);
            } else if(!exposed.isEmpty()) {
                response.setHeader("Access-Control-Expose-Headers",exposed);
            }
            return isPreflight;
        }
    }
    public static Builder create() { return new Builder(); }
    public GraphDatasetRegistry getDataAccessPointRegistry() { return registry; }
    public ServletContext getServletContext() { return http.getServletContext(); }
    public boolean isRunning() { return http.isRunning(); }
    public String datasetURL(String name) { return getBaseUri()+GraphDatasetHandle.canonical(name); }
    public int getPort() { return http.getPort(); }
    public String getBaseUri() { return http.getBaseUri().replaceAll("/+$", ""); }
    public GraphServer start() {
        try {
            // A shutdown can arrive while starting (startup compaction and lifecycle catch-up can take a long time):
            // stop() then owns the services, and startup goes no further.
            for (var service : services) { if (stopped.get()) return this; service.serverBeforeStarting(this); }
            // Checked under the lock stop() takes before stopping HTTP, so a stop() that lands here either sees HTTP
            // running and stops it, or startup sees the stop and never starts listening.
            synchronized (httpLock) {
                if (stopped.get()) return this;
                http.start();
            }
            for (var service : services) { if (stopped.get()) return this; service.serverAfterStarting(this); }
            return this;
        } catch (Exception | LinkageError failure) {
            if (stopped.get()) {
                GraphLog.configLog.info("Graph startup ended by shutdown ({})", failure.toString());
                return this;
            }
            stop();
            throw new IllegalStateException("Graph startup failed", failure);
        }
    }
    /** Whether {@link #stop()} has been called, including while the server is still starting. */
    public boolean isStopping() { return stopped.get(); }
    /** What is left of the shutdown budget ({@value #SHUTDOWN_TIMEOUT}), at most {@code limit}; zero once spent. */
    public java.time.Duration shutdownTimeLeft(java.time.Duration limit) {
        long left = shutdownDeadline - System.nanoTime();
        return left <= 0 ? java.time.Duration.ZERO : java.time.Duration.ofNanos(Math.min(left, limit.toNanos()));
    }
    /**
     * Leaves these datasets unclosed at shutdown, because something that could not be stopped in time may still write to
     * them. TDB2 and RocksDB recover an unclosed store on the next start; closing one under a live writer is not safe.
     */
    public void leaveDatasetsOpen(Collection<String> names, String reason) {
        names.forEach(name -> datasetsLeftOpen.add(GraphDatasetHandle.canonical(name)));
        GraphLog.configLog.error("Leaving datasets {} unclosed at shutdown: {}", names, reason);
    }
    /** As {@link #leaveDatasetsOpen(Collection, String)}, for work that may touch any dataset (compaction, restore). */
    public void leaveAllDatasetsOpen(String reason) {
        allDatasetsLeftOpen = reason;
        GraphLog.configLog.error("Leaving all datasets unclosed at shutdown: {}", reason);
    }
    public void stop() {
        if (!stopped.compareAndSet(false, true)) return;
        shutdownDeadline = System.nanoTime() + java.time.Duration.ofMillis(
                io.telicent.smart.cache.configuration.Configurator.get(SHUTDOWN_TIMEOUT, Long::parseLong, 25_000L)).toNanos();
        // Stop ingestion before its lifecycle store, then drain HTTP before closing producers and jobs.
        Set<GraphLifecycle> stoppedServices=Collections.newSetFromMap(new IdentityHashMap<>());
        for(var service:services) {
            if(service instanceof io.telicent.core.GraphIngestionService) {
                stopService(service); stoppedServices.add(service);
            }
        }
        // HTTP gets up to 10 s of the budget: Grizzly's graceful shutdown, then any handler still running. Grizzly
        // returns when its grace period ends even if a handler hasn't, so running requests are counted separately.
        long httpEnd = System.nanoTime() + shutdownTimeLeft(java.time.Duration.ofSeconds(10)).toNanos();
        try {
            long grace = Math.max(1, java.time.Duration.ofNanos(httpEnd - System.nanoTime()).toMillis());
            synchronized (httpLock) { if (http.isRunning()) http.stop(grace, TimeUnit.MILLISECONDS); }
        }
        catch (java.io.IOException | IllegalStateException e) { http.shutdownNow(); }
        int running = inFlight.closeAndAwait(java.time.Duration.ofNanos(Math.max(0, httpEnd - System.nanoTime())));
        if (running > 0) leaveAllDatasetsOpen(running + " HTTP request(s) still running when the HTTP shutdown time ran out");
        for (int i=services.size()-1; i>=0; i--) {
            var service=services.get(i);
            if(stoppedServices.add(service)) stopService(service);
        }
        // A store left open stays open under every name it is served as.
        Set<DatasetGraph> closed = Collections.newSetFromMap(new IdentityHashMap<>());
        for (var dataset : registry.accessPoints()) {
            if (allDatasetsLeftOpen != null || datasetsLeftOpen.contains(dataset.getName())) {
                closed.add(dataset.getDataService().getDataset());
                GraphLog.configLog.warn("Not closing dataset {}: {}", dataset.getName(),
                        allDatasetsLeftOpen != null ? allDatasetsLeftOpen : "it may still be written to");
            }
        }
        for (var dataset : registry.accessPoints()) {
            if (closed.add(dataset.getDataService().getDataset())) {
                try { dataset.getDataService().getDataset().close(); }
                catch(RuntimeException e) { GraphLog.configLog.error("Closing dataset {}",dataset.getName(),e); }
            }
        }
    }
    private void stopService(GraphLifecycle service) {
        try { service.serverStopped(this); }
        catch(RuntimeException e) { GraphLog.configLog.error("Stopping graph service {}",service.name(),e); }
    }
    @Override public void close() { stop(); }

    /** Stage of the servlet filter chain a filter runs in, see {@link Builder#addFilter(FilterStage,String,Filter)} */
    public enum FilterStage { PRE_AUTH, AUTH, APPLICATION }

    public static final class Builder {
        private final GraphDatasetRegistry registry = new GraphDatasetRegistry();
        private final List<GraphLifecycle> services = new ArrayList<>();
        private final Map<String, HttpServlet> servlets = new LinkedHashMap<>();
        private final Map<String, GraphProbe> probes = new LinkedHashMap<>();
        private final List<Map.Entry<String,Filter>> filters = new ArrayList<>();
        private final List<Map.Entry<String,Filter>> preAuthFilters = new ArrayList<>();
        private final List<Map.Entry<String,Filter>> authFilters = new ArrayList<>();
        private final Map<String,Object> attributes = new LinkedHashMap<>();
        private Model configuration;
        private int port=3030;
        private Integer maxThreads;
        private String host="0.0.0.0";
        private java.util.Properties corsProperties;
        public Builder port(int port) { this.port=port; return this; }
        public Builder loopback(boolean loopback) { if (loopback) host="127.0.0.1"; return this; }
        public Builder services(List<GraphLifecycle> services) { this.services.addAll(services); return this; }
        public Builder addServlet(String path,HttpServlet servlet) {
            if(probes.containsKey(path) || servlets.putIfAbsent(path, servlet)!=null) throw new IllegalArgumentException("Duplicate endpoint: "+path);
            return this;
        }
        /** Adds a health probe on an exact path, answered outside the worker pool; see {@link GraphProbe} */
        public Builder addProbe(String path,GraphProbe probe) {
            if(servlets.containsKey(path) || probes.putIfAbsent(path, probe)!=null) throw new IllegalArgumentException("Duplicate endpoint: "+path);
            return this;
        }
        public Builder addFilter(String path,Filter filter) { return addFilter(FilterStage.APPLICATION,path,filter); }
        /**
         * Adds a servlet filter at a stage of the chain. Whatever the order services register them in, the chain is:
         * request counting, request path checks, {@link FilterStage#PRE_AUTH}, {@link FilterStage#AUTH}, form body
         * reading, {@link FilterStage#APPLICATION}. Form bodies are therefore only read for authenticated requests.
         */
        public Builder addFilter(FilterStage stage,String path,Filter filter) {
            switch(stage) {
                case PRE_AUTH -> preAuthFilters.add(Map.entry(path,filter));
                case AUTH -> authFilters.add(Map.entry(path,filter));
                default -> filters.add(Map.entry(path,filter));
            }
            return this;
        }
        public Builder setServletAttribute(String name,Object value) { attributes.put(name,value); return this; }
        public Object getServletAttribute(String name) { return attributes.get(name); }
        public Builder enableMetrics(boolean enabled) {
            if(enabled) addServlet("/$/metrics", new HttpServlet() {
                @Override protected void service(HttpServletRequest request,HttpServletResponse response) throws java.io.IOException {
                    response.setContentType("text/plain; version=0.0.4; charset=utf-8");
                    response.getWriter().println("# TYPE smartcache_graph_requests_total counter");
                    for(var dataset:registry.accessPoints()) dataset.getDataService().requestCounts().forEach((operation,count) -> {
                        try { response.getWriter().printf("smartcache_graph_requests_total{dataset=\"%s\",operation=\"%s\"} %d%n",dataset.getName(),operation,count); }
                        catch(java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
                    });
                }
            });
            return this;
        }
        public Builder enableStats(boolean enabled) {
            if(enabled) {
                addServlet("/$/stats/*",new HttpServlet() {
                    @Override protected void service(HttpServletRequest request,HttpServletResponse response) throws java.io.IOException {
                        response.sendError(404);
                    }
                });
                addServlet("/$/stats", new HttpServlet() {
                @Override protected void doGet(HttpServletRequest request,HttpServletResponse response) throws java.io.IOException {
                    response.setContentType("application/json");
                    if(registry.accessPoints().isEmpty()) { response.getWriter().write("{ \"datasets\" : { } }"); return; }
                    var datasets=new java.util.LinkedHashMap<String,Object>();
                    for(var dataset:registry.accessPoints()) datasets.put(dataset.getName(),dataset.getDataService().requestCounts());
                    io.telicent.backup.utils.JsonFileUtils.OBJECT_MAPPER.writeValue(response.getOutputStream(),Map.of("datasets",datasets));
                }
            });
            }
            return this;
        }
        public Builder enablePing(boolean enabled) {
            if(enabled) {
                byte[] ok="OK\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                addProbe("/$/ping", () -> new GraphProbe.Response(200,"text/plain;charset=utf-8",ok));
            }
            return this;
        }
        public Builder add(String name,GraphService service) { registry.register(new GraphDatasetHandle(name,service)); return this; }
        public Builder parseConfigFile(String file) { loadConfiguration(file); return this; }
        public Builder numServerThreads(int minimum,int maximum) { this.maxThreads=maximum; return this; }
        public Builder add(String name,Dataset dataset) { return add(name,dataset.asDatasetGraph()); }
        public Builder add(String name,DatasetGraph dataset) {
            GraphService service=new GraphService(dataset);
            for(String endpoint: List.of("", "sparql", "query")) service.addEndpoint(new GraphEndpoint(endpoint,GraphOperation.Query,new Context()));
            service.addEndpoint(new GraphEndpoint("",GraphOperation.GSP_RW,new Context()));
            service.addEndpoint(new GraphEndpoint("",GraphOperation.Update,new Context()));
            service.addEndpoint(new GraphEndpoint("update",GraphOperation.Update,new Context()));
            service.addEndpoint(new GraphEndpoint("get",GraphOperation.GSP_R,new Context()));
            service.addEndpoint(new GraphEndpoint("data",GraphOperation.GSP_RW,new Context()));
            service.addEndpoint(new GraphEndpoint("upload",GraphOperation.Upload,new Context()));
            registry.register(new GraphDatasetHandle(name,service)); return this;
        }
        public Builder configure(String... arguments) {
            try { return configureArguments(arguments); }
            catch(org.apache.jena.riot.RiotNotFoundException e) { throw new org.apache.jena.cmd.CmdException(e.getMessage()); }
            catch(IllegalArgumentException | IndexOutOfBoundsException e) { throw new org.apache.jena.cmd.CmdException(e.getMessage()); }
        }
        /** Options that take a value, which may be given as {@code --option value} or {@code --option=value}. */
        private static final Set<String> VALUE_OPTIONS=Set.of("--config","--conf","--port","--mem","--loc","--CORS");
        private Builder configureArguments(String... arguments) {
            String location=null; String datasetName=null; boolean memory=false; boolean tdb=false; boolean empty=false;
            for(int i=0;i<arguments.length;i++) {
                // As Fuseki's command line: an option's value may follow it or be attached with '=' (--config=file).
                String option=arguments[i]; String inline=null;
                int equals=option.indexOf('=');
                if(option.startsWith("--") && equals>2 && VALUE_OPTIONS.contains(option.substring(0,equals))) {
                    inline=option.substring(equals+1); option=option.substring(0,equals);
                }
                if(option.equals("--CORS")) {
                    corsProperties=new java.util.Properties();
                    String file=inline!=null ? inline : arguments[++i];
                    try(var input=java.nio.file.Files.newInputStream(java.nio.file.Path.of(file))) { corsProperties.load(input); }
                    catch(java.io.IOException e) { throw new IllegalArgumentException("Cannot read CORS configuration",e); }
                    continue;
                }
                switch(option) {
                    case "--config", "--conf" -> loadConfiguration(inline!=null ? inline : arguments[++i]);
                    case "--port" -> port(Integer.parseInt(inline!=null ? inline : arguments[++i]));
                    case "--localhost" -> loopback(true);
                    case "--mem" -> { memory=true; datasetName=inline!=null ? inline : arguments[++i]; }
                    case "--tdb2" -> tdb=true;
                    case "--loc" -> location=inline!=null ? inline : arguments[++i];
                    case "--empty" -> empty=true;
                    case "--metrics" -> enableMetrics(true);
                    case "--stats" -> enableStats(true);
                    case "--modules=true", "--modules=false" -> { /* Services are explicitly wired by SC Graph. */ }
                    case "--ping" -> { /* enabled by SC Graph */ }
                    default -> {
                        if(arguments[i].startsWith("/")) datasetName=arguments[i];
                        else throw new IllegalArgumentException("Unsupported Graph option: "+arguments[i]);
                    }
                }
            }
            if(datasetName!=null) {
                if(tdb && location==null) throw new IllegalArgumentException("--tdb2 requires --loc");
                if(!memory && !tdb) throw new IllegalArgumentException("Choose --mem or --tdb2");
                add(datasetName,tdb ? TDB2Factory.connectDataset(location) : DatasetFactory.createTxnMem());
            } else if(memory || tdb) throw new IllegalArgumentException("Dataset path is required");
            if(registry.accessPoints().isEmpty() && !empty) throw new IllegalArgumentException("Configure at least one Graph dataset");
            return this;
        }
        private static final String NS="http://jena.apache.org/fuseki#";
        private static Property property(String local) { return ResourceFactory.createProperty(NS+local); }
        public Builder parseConfig(Model model) { configuration=model; assemble(); return this; }
        private void loadConfiguration(String file) {
            if(file.endsWith(".yaml") || file.endsWith(".yml")) {
                try {
                    var yaml=new io.telicent.jena.fuseki.config.yaml.YAMLConfigParser().runYAMLParser(file);
                    configuration=new io.telicent.jena.fuseki.config.yaml.RDFConfigGenerator().createRDFModel(yaml);
                    java.nio.file.Path directory=java.nio.file.Path.of(file).toAbsolutePath().getParent();
                    for(Statement statement:configuration.listStatements().toList()) {
                        if(statement.getObject().isURIResource()) {
                            String uri=statement.getResource().getURI();
                            if(uri.startsWith("file:") && !java.nio.file.Path.of(uri.substring(5)).isAbsolute()) {
                                configuration.remove(statement);
                                configuration.add(statement.getSubject(),statement.getPredicate(),
                                        configuration.createResource(directory.resolve(uri.substring(5)).normalize().toUri().toString()));
                            }
                        }
                    }
                } catch(RuntimeException e) { throw new IllegalArgumentException("Failure parsing the YAML config file: " + (e.getCause() == null ? e : e.getCause()),e); }
            } else configuration=RDFDataMgr.loadModel(file);
            assemble();
        }
        private void assemble() {
            Context serverContext=new Context();
            java.util.LinkedHashSet<Resource> definitions=new java.util.LinkedHashSet<>();
            boolean explicitServices=false;
            for(Resource server:configuration.listResourcesWithProperty(org.apache.jena.vocabulary.RDF.type,ResourceFactory.createResource(NS+"Server")).toList()) {
                org.apache.jena.sparql.core.assembler.AssemblerUtils.mergeContext(server,serverContext);
                if(server.hasProperty(property("services"))) {
                    explicitServices=true;
                    for(RDFNode node:server.getRequiredProperty(property("services")).getObject().as(RDFList.class).asJavaList()) {
                        definitions.add(node.asResource());
                    }
                }
            }
            if(!explicitServices) definitions.addAll(configuration.listResourcesWithProperty(property("dataset")).toList());
            Map<Resource,DatasetGraph> assembledDatasets=new HashMap<>();
            // These are Jena assembler definitions; retaining their RDF vocabulary preserves existing deployments.
            for(Resource definition: definitions) {
                Statement named=definition.getProperty(property("name"));
                if(named==null) throw new IllegalArgumentException("Dataset service has no name: "+definition);
                Resource assembler=definition.getRequiredProperty(property("dataset")).getResource();
                DatasetGraph graph=assembledDatasets.computeIfAbsent(assembler,resource -> {
                    Object assembled=Assembler.general().open(resource);
                    return assembled instanceof Dataset dataset ? dataset.asDatasetGraph() : (DatasetGraph)assembled;
                });
                GraphService service=new GraphService(graph);
                Context serviceContext=serverContext.copy();
                org.apache.jena.sparql.core.assembler.AssemblerUtils.mergeContext(definition,serviceContext);
                for(RDFNode node:definition.listProperties(property("endpoint")).mapWith(Statement::getObject).toList()) {
                    Resource endpoint=node.asResource();
                    String uri=endpoint.getRequiredProperty(property("operation")).getResource().getURI();
                    GraphOperation op=operation(uri);
                    String name=endpoint.hasProperty(property("name")) ? endpoint.getProperty(property("name")).getString() : "";
                    Context context=serviceContext.copy();
                    org.apache.jena.sparql.core.assembler.AssemblerUtils.mergeContext(endpoint,context);
                    service.addEndpoint(new GraphEndpoint(name,op,context));
                }
                for(var entry: Map.of("serviceQuery",GraphOperation.Query,"serviceUpdate",GraphOperation.Update,
                        "serviceReadGraphStore",GraphOperation.GSP_R,"serviceReadWriteGraphStore",GraphOperation.GSP_RW,
                        "serviceUpload",GraphOperation.Upload).entrySet()) {
                    for(var statement:definition.listProperties(property(entry.getKey())).toList()) service.addEndpoint(new GraphEndpoint(statement.getString(),entry.getValue(),serviceContext.copy()));
                }
                if(service.getEndpoints().isEmpty()) {
                    Context defaults=serviceContext.copy();
                    for(String name:List.of("", "query", "sparql")) service.addEndpoint(new GraphEndpoint(name,GraphOperation.Query,defaults.copy()));
                    service.addEndpoint(new GraphEndpoint("",GraphOperation.Update,defaults.copy()));
                    service.addEndpoint(new GraphEndpoint("",GraphOperation.GSP_RW,defaults.copy()));
                    service.addEndpoint(new GraphEndpoint("update",GraphOperation.Update,defaults.copy()));
                    service.addEndpoint(new GraphEndpoint("data",GraphOperation.GSP_RW,defaults.copy()));
                    service.addEndpoint(new GraphEndpoint("get",GraphOperation.GSP_R,defaults.copy()));
                    service.addEndpoint(new GraphEndpoint("upload",GraphOperation.Upload,defaults.copy()));
                }
                registry.register(new GraphDatasetHandle(named.getString(),service));
            }
        }
        private GraphOperation operation(String uri) {
            if(uri.equals("http://telicent.io/cqrs#update")) return GraphOperation.alloc(uri,"cqrs:update","CQRS update");
            if(uri.equals("http://telicent.io/security#upload")) return GraphOperation.Upload;
            if(uri.equals("http://telicent.io/security#query")) return GraphOperation.Query;
            if(uri.equals("http://telicent.io/security#gsp-r")) return GraphOperation.GSP_R;
            if(uri.equals("http://telicent.io/security#gsp-rw")) return GraphOperation.GSP_RW;
            GraphOperation operation=GraphOperation.forUri(uri);
            if(operation==null) throw new IllegalArgumentException("Unsupported Graph operation: "+uri);
            return operation;
        }
        /**
         * CORS as Fuseki configured it by default, so browsers calling Graph cross-origin see the same behaviour as on
         * Fuseki-based Graph: any origin, preflights answered by the CORS filter (they carry no token, so they must not
         * reach authentication), and Fuseki's allowed and exposed headers. A {@code --CORS} file overrides individual
         * settings.
         */
        static io.telicent.smart.cache.server.jaxrs.applications.CorsConfigurationBuilder fusekiCorsDefaults(
                io.telicent.smart.cache.server.jaxrs.applications.CorsConfigurationBuilder cors) {
            return cors.setAllowedOrigins("*")
                    .setAllowedMethods("GET","POST","DELETE","PUT","HEAD","OPTIONS","PATCH")
                    .setAllowedHeaders("X-Requested-With","Content-Type","Accept","Origin","Last-Modified","Authorization")
                    .setExposedHeaders("Cache-Control","Content-Language","Content-Length","Content-Type","Expires","Last-Modified","Pragma")
                    .allowCredentials(true).chainPreflight(false).preflightMaxAge(1800);
        }
        private String[] csv(String property) { return Arrays.stream(corsProperties.getProperty(property).split(",")).map(String::trim).toArray(String[]::new); }
        public GraphServer build() {
            try {
                for(var service:services) service.prepare(this,registry.keys(),configuration);
                for(var service:services) service.configured(this,registry,configuration);
                for(var dataset:registry.accessPoints()) {
                    var servlet=new GraphProtocolServlet(dataset);
                    addServlet(dataset.getName(),servlet);
                    addServlet(dataset.getName()+"/*",servlet);
                }
                ServerBuilder builder=ServerBuilder.create().hostname(host).port(port)
                        .application(GraphApplication.class).displayName("Smart Cache Graph").rootContextPath()
                        .withMaxThreads(maxThreads!=null ? maxThreads : io.telicent.smart.cache.configuration.Configurator.get("MAX_THREADS",Integer::parseInt,64));
                var cors=fusekiCorsDefaults(new io.telicent.smart.cache.server.jaxrs.applications.CorsConfigurationBuilder(false));
                if(corsProperties!=null) {
                    if(corsProperties.containsKey("allowedOrigins")) cors.setAllowedOrigins(csv("allowedOrigins"));
                    if(corsProperties.containsKey("allowedMethods")) cors.setAllowedMethods(csv("allowedMethods"));
                    if(corsProperties.containsKey("allowedHeaders")) cors.setAllowedHeaders(csv("allowedHeaders"));
                    if(corsProperties.containsKey("exposedHeaders")) cors.setExposedHeaders(csv("exposedHeaders"));
                    if(corsProperties.containsKey("allowCredentials")) cors.allowCredentials(Boolean.parseBoolean(corsProperties.getProperty("allowCredentials")));
                    if(corsProperties.containsKey("chainPreflight")) cors.chainPreflight(Boolean.parseBoolean(corsProperties.getProperty("chainPreflight")));
                    if(corsProperties.containsKey("preflightMaxAge")) cors.preflightMaxAge(Integer.parseInt(corsProperties.getProperty("preflightMaxAge")));
                }
                builder.withCors(cors);
                var probeCors=new ProbeCors(cors.buildInitParameters());
                attributes.forEach(builder::withContextAttribute);
                servlets.forEach(builder::withServlet);
                probes.forEach((path,probe) -> builder.withProbeHandler(path,new ProbeHandler(probe,probeCors)));
                // Count requests first, so shutdown knows whether any handler may still use a dataset.
                var inFlight=new InFlightRequests();
                builder.withFilter("/*",inFlight);
                // Refuse ambiguous raw paths before any filter compares the raw URI with a path pattern.
                builder.withFilter("/*",new GraphRequestPathFilter());
                preAuthFilters.forEach(entry -> builder.withFilter(entry.getKey(),entry.getValue()));
                authFilters.forEach(entry -> builder.withFilter(entry.getKey(),entry.getValue()));
                // Bound form bodies after authentication (so anonymous clients can't make us buffer them) and before
                // any application filter or dispatch code asks for parameters. The authentication filters don't read
                // request parameters.
                builder.withFilter("/*",new GraphFormRequestFilter());
                filters.forEach(entry -> builder.withFilter(entry.getKey(),entry.getValue()));
                return new GraphServer(builder.build(),registry,List.copyOf(services),inFlight);
            } catch(RuntimeException | LinkageError error) {
                for(var dataset:registry.accessPoints()) dataset.getDataService().getDataset().close();
                throw error;
            }
        }
    }
}
