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

import org.apache.jena.query.DatasetFactory;
import org.apache.jena.tdb2.TDB2Factory;
import io.telicent.smart.cache.configuration.Configurator;
import io.telicent.smart.cache.configuration.sources.PropertiesSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;
import static org.junit.jupiter.api.Assertions.*;

class TestGraphProtocol {
    private static final HttpClient HTTP=HttpClient.newHttpClient();
    private static final String INSERT="INSERT DATA { <urn:s> <urn:p> \"value\" . GRAPH <urn:g> { <urn:n> <urn:p> 42 } }";
    @Test void queryFormatsUpdatesAndGraphStore() throws Exception {
        try(var server=start(null)) {
            assertEquals(204,post(server,"/ds/update","application/sparql-update",INSERT,"*/*").statusCode());
            var rows=query(server,"SELECT ?o WHERE { <urn:s> <urn:p> ?o }","application/sparql-results+json");
            assertEquals(200,rows.statusCode()); assertTrue(rows.body().contains("value"));
            assertTrue(query(server,"ASK { GRAPH <urn:g> { <urn:n> <urn:p> 42 } }","application/sparql-results+xml").body().contains("<boolean>true</boolean>"));
            assertTrue(query(server,"CONSTRUCT { ?s ?p ?o } WHERE { ?s ?p ?o }","text/turtle").body().contains("value"));
            assertEquals(200,query(server,"DESCRIBE <urn:s>","text/turtle").statusCode());
            assertEquals(201,post(server,"/ds/data?graph=urn:new","text/turtle","<urn:x> <urn:p> 1 .","*/*").statusCode());
            assertTrue(get(server,"/ds/data?graph=urn:new","text/turtle").body().contains("urn:x"));
            assertEquals(200,post(server,"/ds/query","application/x-www-form-urlencoded","query="+encode("ASK {}"),"*/*").statusCode());
            var dataset=get(server,"/ds/data","application/n-quads");
            assertEquals(200,dataset.statusCode()); assertTrue(dataset.body().contains("urn:g"));
            String multipart="--boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"data.ttl\"\r\nContent-Type: text/turtle\r\n\r\n<urn:multipart> <urn:p> 7 .\r\n--boundary--\r\n";
            assertEquals(200,post(server,"/ds/upload","multipart/form-data; boundary=boundary",multipart,"*/*").statusCode());
            assertTrue(query(server,"ASK { <urn:multipart> <urn:p> 7 }","*/*").body().contains("true"));

        }
    }
    @Test void rejectsInvalidInputsAndHonoursDatasetSelection() throws Exception {
        try(var server=start(null)) {
            assertEquals(400,query(server,"invalid","*/*").statusCode());
            assertEquals(400,get(server,"/ds/query","*/*").statusCode());
            // As Fuseki: nothing acceptable falls back to XML results rather than a 406.
            var fallback=query(server,"ASK {}","image/png");
            assertEquals(200,fallback.statusCode()); assertTrue(fallback.body().contains("<boolean>true</boolean>"));
            assertEquals(400,get(server,"/ds/query?query="+encode("ASK {}")+"&query="+encode("ASK {}"),"*/*").statusCode());
            assertEquals(415,post(server,"/ds/query","image/png","ASK {}","*/*").statusCode());
            assertEquals(204,post(server,"/ds/update","application/sparql-update",INSERT,"*/*").statusCode());
            assertTrue(get(server,"/ds/query?query="+encode("ASK { <urn:n> <urn:p> 42 }")+"&default-graph-uri=urn:g","*/*").body().contains("true"));
        }
    }
    @Test void persistentDataSurvivesRestart(@TempDir Path directory) throws Exception {
        try(var server=start(directory.toString())) {
            assertEquals(204,post(server,"/ds/update","application/sparql-update",INSERT,"*/*").statusCode());
        }
        try(var server=start(directory.toString())) {
            assertTrue(query(server,"ASK { GRAPH <urn:g> { <urn:n> <urn:p> 42 } }","*/*").body().contains("true"));
        }
    }
    @Test void failedMultiOperationUpdateRollsBack() throws Exception {
        try(var server=start(null)) {
            var failed=post(server,"/ds/update","application/sparql-update","INSERT DATA { <urn:s> <urn:p> 1 }; LOAD <file:///nonexistent-scg-rollback.ttl>","*/*");
            assertEquals(500,failed.statusCode());
            assertTrue(query(server,"ASK { <urn:s> <urn:p> 1 }","*/*").body().contains("false"));
            assertEquals(204,post(server,"/ds/update","application/sparql-update",INSERT,"*/*").statusCode());
        }
    }
    @Test void configurationHonoursExplicitServicesAndServerContext() {
        String turtle="""
                PREFIX f: <http://jena.apache.org/fuseki#>
                PREFIX ja: <http://jena.hpl.hp.com/2005/11/Assembler#>
                PREFIX : <urn:test:>
                [] a f:Server; f:services (:visible); ja:context [ja:cxtName "arq:httpServiceAllowed"; ja:cxtValue "false"] .
                :visible a f:Service; f:name "/visible"; f:dataset :data; f:endpoint [f:operation f:query] .
                :hidden a f:Service; f:name "/hidden"; f:dataset :data; f:endpoint [f:operation f:query] .
                :data a ja:MemoryDataset .
                """;
        try(var server=GraphServer.create().port(0).parseConfig(org.apache.jena.riot.RDFParser.create().fromString(turtle)
                .lang(org.apache.jena.riot.Lang.TURTLE).toModel()).build()) {
            assertNull(server.getDataAccessPointRegistry().get("/hidden"));
            var endpoint=server.getDataAccessPointRegistry().get("/visible").getDataService().getEndpoints().getFirst();
            assertEquals("false",endpoint.getContext().getAsString(org.apache.jena.query.ARQ.httpServiceAllowed));
        }
    }
    @Test void uploadRejectsReadsAndDestructiveMethods() throws Exception {
        try(var server=start(null)) {
            assertEquals(200,post(server,"/ds/upload","text/turtle","<urn:kept> <urn:p> 1 .","*/*").statusCode());
            for(String method:List.of("GET","HEAD","PUT","DELETE","PATCH")) {
                var request=HttpRequest.newBuilder(URI.create(server.datasetURL("ds")+"/upload"))
                        .header("Content-Type","text/turtle")
                        .method(method,method.equals("PUT") ? HttpRequest.BodyPublishers.ofString("<urn:replacement> <urn:p> 2 .") : HttpRequest.BodyPublishers.noBody()).build();
                assertEquals(405,HTTP.send(request,HttpResponse.BodyHandlers.ofString()).statusCode(),method);
            }
            var options=HTTP.send(HttpRequest.newBuilder(URI.create(server.datasetURL("ds")+"/upload"))
                    .method("OPTIONS",HttpRequest.BodyPublishers.noBody()).build(),HttpResponse.BodyHandlers.ofString());
            assertEquals("POST, OPTIONS",options.headers().firstValue("Allow").orElseThrow());
            assertTrue(query(server,"ASK { <urn:kept> <urn:p> 1 }","*/*").body().contains("true"));
            assertTrue(query(server,"ASK { <urn:replacement> <urn:p> 2 }","*/*").body().contains("false"));
        }
    }
    @Test void boundsFormsBeforeFiltersAndDispatchIncludingChunkedBodies() throws Exception {
        Properties config=new Properties(); config.setProperty("MAX_REQUEST_BYTES","128");
        Configurator.addSource(new PropertiesSource(config));
        try(var server=GraphServer.create().port(0).loopback(true).add("ds",DatasetFactory.createTxnMem())
                .addFilter("/*",(request,response,chain) -> {
                    // Dataset availability and other filters can inspect form parameters before protocol dispatch.
                    request.getParameter("query"); chain.doFilter(request,response);
                }).build().start()) {
            String padding=" #"+"x".repeat(512);
            for(String endpoint:List.of("query","update")) {
                String text=endpoint.equals("query") ? "ASK {}" : "INSERT DATA { <urn:oversized> <urn:p> 1 }";
                byte[] body=(endpoint+"="+encode(text+padding)).getBytes(StandardCharsets.UTF_8);
                for(boolean chunked:List.of(false,true)) {
                    var publisher=chunked ? HttpRequest.BodyPublishers.ofInputStream(() -> new java.io.ByteArrayInputStream(body))
                            : HttpRequest.BodyPublishers.ofByteArray(body);
                    var request=HttpRequest.newBuilder(URI.create(server.datasetURL("ds")+"/"+endpoint))
                            .header("Content-Type","application/x-www-form-urlencoded").POST(publisher).build();
                    assertEquals(413,HTTP.send(request,HttpResponse.BodyHandlers.ofString()).statusCode(),endpoint+" chunked="+chunked);
                }
            }
            assertEquals(200,post(server,"/ds/query","application/x-www-form-urlencoded","query="+encode("ASK {}"),"*/*").statusCode());
            // As Fuseki: an HTML form update gets 200 and a success page rather than 204
            var formUpdate=post(server,"/ds/update","application/x-www-form-urlencoded","update="+encode("INSERT DATA { <urn:small> <urn:p> 1 }"),"*/*");
            assertEquals(200,formUpdate.statusCode());
            assertTrue(contentType(formUpdate).startsWith("text/html"),contentType(formUpdate));
            assertTrue(formUpdate.body().contains("Update succeeded"),formUpdate.body());
            assertEquals(400,post(server,"/ds/query?query="+encode("ASK {}"),"application/x-www-form-urlencoded","query="+encode("ASK {}"),"*/*").statusCode());
            assertTrue(query(server,"ASK { <urn:oversized> <urn:p> 1 }","*/*").body().contains("false"));
        } finally { Configurator.reset(); }
    }
    @Test void legacyEndpointsInheritServiceContextAndModernEndpointsOverrideIt() {
        String turtle="""
                PREFIX f: <http://jena.apache.org/fuseki#>
                PREFIX ja: <http://jena.hpl.hp.com/2005/11/Assembler#>
                [] a f:Server; ja:context [ja:cxtName "arq:queryTimeout"; ja:cxtValue "1000"] .
                [] f:name "ds"; f:dataset [a ja:MemoryDataset];
                   ja:context [ja:cxtName "arq:httpServiceAllowed"; ja:cxtValue "false"],
                              [ja:cxtName "arq:queryTimeout"; ja:cxtValue "2000"];
                   f:serviceQuery "query"; f:serviceUpdate "update"; f:serviceReadGraphStore "get";
                   f:serviceReadWriteGraphStore "data"; f:serviceUpload "upload";
                   f:endpoint [f:name "modern"; f:operation f:query;
                               ja:context [ja:cxtName "arq:queryTimeout"; ja:cxtValue "3000"]] .
                """;
        try(var server=GraphServer.create().port(0).parseConfig(org.apache.jena.riot.RDFParser.create().fromString(turtle)
                .lang(org.apache.jena.riot.Lang.TURTLE).toModel()).build()) {
            var endpoints=server.getDataAccessPointRegistry().get("ds").getDataService().getEndpoints();
            assertEquals(6,endpoints.size());
            for(var endpoint:endpoints) {
                assertEquals("false",endpoint.getContext().getAsString(org.apache.jena.query.ARQ.httpServiceAllowed));
                assertEquals(endpoint.getName().equals("modern") ? "3000" : "2000",
                        endpoint.getContext().getAsString(org.apache.jena.query.ARQ.queryTimeout));
            }
        }
    }
    @Test void directGraphStoreReadsUseTheRequestUriAndRemainReadOnly() throws Exception {
        String turtle="""
                PREFIX f: <http://jena.apache.org/fuseki#>
                PREFIX ja: <http://jena.hpl.hp.com/2005/11/Assembler#>
                [] f:name "ds"; f:dataset [a ja:MemoryDataset];
                   f:endpoint [f:operation f:gsp-direct-r], [f:name "query";f:operation f:query],
                              [f:name "update";f:operation f:update] .
                """;
        try(var server=GraphServer.create().port(0).loopback(true).parseConfig(org.apache.jena.riot.RDFParser.create().fromString(turtle)
                .lang(org.apache.jena.riot.Lang.TURTLE).toModel()).build().start()) {
            String graph=server.datasetURL("ds")+"/graphs/example";
            assertEquals(204,post(server,"/ds/update","application/sparql-update",
                    "INSERT DATA { GRAPH <"+graph+"> { <urn:direct> <urn:p> 1 } }","*/*").statusCode());
            var response=get(server,"/ds/graphs/example","text/turtle");
            assertEquals(200,response.statusCode()); assertTrue(response.body().contains("urn:direct"));
            var head=HTTP.send(HttpRequest.newBuilder(URI.create(graph)).method("HEAD",HttpRequest.BodyPublishers.noBody()).build(),HttpResponse.BodyHandlers.ofString());
            assertEquals(200,head.statusCode()); assertEquals("",head.body());
            assertEquals(404,get(server,"/ds/graphs/missing","text/turtle").statusCode());
            assertEquals(400,get(server,"/ds/graphs/example?graph=urn:other","text/turtle").statusCode());
            assertEquals(400,get(server,"/ds","text/turtle").statusCode());
            for(String method:List.of("POST","PUT","DELETE","PATCH")) {
                var request=HttpRequest.newBuilder(URI.create(graph)).method(method,HttpRequest.BodyPublishers.noBody()).build();
                assertEquals(405,HTTP.send(request,HttpResponse.BodyHandlers.ofString()).statusCode(),method);
            }
            assertTrue(get(server,"/ds/graphs/example","text/turtle").body().contains("urn:direct"));
        }
    }
    @Test void directGraphStoreReadsKeepAbacFilteringAndDenyMissingIdentity() throws Exception {
        Properties config=new Properties(); config.setProperty("JWKS_URL","disabled");
        Configurator.addSource(new PropertiesSource(config));
        var labels=io.telicent.jena.abac.labels.Labels.createLabelsStoreMem();
        var attributes=new io.telicent.jena.abac.core.AttributesStoreLocal();
        attributes.put("alice",io.telicent.jena.abac.AttributeValueSet.of("PERMIT"));
        attributes.put("bob",io.telicent.jena.abac.AttributeValueSet.EMPTY);
        var secured=io.telicent.jena.abac.ABAC.authzDataset(DatasetFactory.createTxnMem().asDatasetGraph(),
                io.telicent.jena.abac.attributes.syntax.AEX.strALLOW,labels,io.telicent.jena.abac.SysABAC.denyLabel,attributes);
        var service=GraphService.newBuilder(secured).addEndpoint(GraphOperation.GSP_Direct_R).build();
        try(var server=GraphServer.create().port(0).loopback(true).add("ds",service).build().start()) {
            String graph=server.datasetURL("ds")+"/private";
            var quad=org.apache.jena.sparql.core.Quad.create(org.apache.jena.graph.NodeFactory.createURI(graph),
                    org.apache.jena.graph.NodeFactory.createURI("urn:private"),org.apache.jena.graph.NodeFactory.createURI("urn:p"),
                    org.apache.jena.graph.NodeFactory.createLiteralString("secret"));
            org.apache.jena.system.Txn.executeWrite(secured,() -> {
                secured.add(quad); labels.add(quad,io.telicent.jena.abac.labels.Label.fromText("PERMIT"));
            });
            for(String user:List.of("alice","bob")) {
                var request=HttpRequest.newBuilder(URI.create(graph)).header("Accept","text/turtle")
                        .header("Authorization","Bearer user:"+user).GET().build();
                var response=HTTP.send(request,HttpResponse.BodyHandlers.ofString());
                assertTrue(response.statusCode()==200 || response.statusCode()==404);
                assertEquals(user.equals("alice"),response.body().contains("secret"));
            }
            assertEquals(403,get(server,"/ds/private","text/turtle").statusCode());
        } finally { Configurator.reset(); }
    }
    @Test void deniedServiceIsA422InEveryResultFormat() throws Exception {
        String turtle="""
                PREFIX f: <http://jena.apache.org/fuseki#>
                PREFIX ja: <http://jena.hpl.hp.com/2005/11/Assembler#>
                PREFIX : <urn:test:>
                [] a f:Server; f:services (:svc); ja:context [ja:cxtName "arq:httpServiceAllowed"; ja:cxtValue "false"] .
                :svc a f:Service; f:name "/svc"; f:dataset :data; f:endpoint [f:operation f:query; f:name "query"] .
                :data a ja:MemoryDataset .
                """;
        try(var server=GraphServer.create().port(0).loopback(true).parseConfig(org.apache.jena.riot.RDFParser.create().fromString(turtle)
                .lang(org.apache.jena.riot.Lang.TURTLE).toModel()).build().start()) {
            String query="SELECT * { SERVICE <http://example.invalid/sparql> { ?s ?p ?o } }";
            for(String accept:List.of("application/sparql-results+json","application/sparql-results+xml","text/csv","text/tab-separated-values")) {
                var response=get(server,"/svc/query?query="+encode(query),accept);
                assertEquals(422,response.statusCode(),accept);
                assertTrue(response.body().contains("SERVICE"),accept);
            }
        }
    }
    @Test void firstRowTimeoutIsA503() throws Exception {
        Properties config=new Properties(); config.setProperty("QUERY_TIMEOUT","100");
        Configurator.addSource(new PropertiesSource(config));
        org.apache.jena.sparql.function.FunctionRegistry.get().put("urn:test:slowFalse",SlowFalse.class);
        try(var server=start(null)) {
            assertEquals(204,post(server,"/ds/update","application/sparql-update","INSERT DATA { <urn:a> <urn:p> 1 . <urn:b> <urn:p> 2 . <urn:c> <urn:p> 3 }","*/*").statusCode());
            var response=query(server,"SELECT ?o { ?s <urn:p> ?o FILTER(<urn:test:slowFalse>(?o)) }","application/sparql-results+json");
            assertEquals(503,response.statusCode(),response.body());
        } finally { org.apache.jena.sparql.function.FunctionRegistry.get().remove("urn:test:slowFalse"); Configurator.reset(); }
    }
    @Test void timeoutAfterRowsAreSentIsNotACleanSuccess() throws Exception {
        // First-row timeout 10 s, overall 300 ms: the first rows stream out with a 200, then the overall timeout fires.
        String turtle="""
                PREFIX f: <http://jena.apache.org/fuseki#>
                PREFIX ja: <http://jena.hpl.hp.com/2005/11/Assembler#>
                PREFIX : <urn:test:>
                [] a f:Server; f:services (:svc) .
                :svc a f:Service; f:name "/svc"; f:dataset :data;
                    f:endpoint [f:operation f:query; f:name "query"; ja:context [ja:cxtName "arq:queryTimeout"; ja:cxtValue "10000,300"]];
                    f:endpoint [f:operation f:update; f:name "update"] .
                :data a ja:MemoryDataset .
                """;
        org.apache.jena.sparql.function.FunctionRegistry.get().put("urn:test:slowTrue",SlowTrue.class);
        try(var server=GraphServer.create().port(0).loopback(true).parseConfig(org.apache.jena.riot.RDFParser.create().fromString(turtle)
                .lang(org.apache.jena.riot.Lang.TURTLE).toModel()).build().start()) {
            StringBuilder insert=new StringBuilder("INSERT DATA {");
            for(int i=0;i<5000;i++) insert.append(" <urn:s").append(i).append("> <urn:p> \"").append("x".repeat(100)).append(i).append("\" .");
            assertEquals(204,post(server,"/svc/update","application/sparql-update",insert.append(" }").toString(),"*/*").statusCode());
            String url=server.getBaseUri()+"/svc/query?query="+encode("SELECT ?o { ?s <urn:p> ?o FILTER(<urn:test:slowTrue>(?o)) }");
            var request=HttpRequest.newBuilder(URI.create(url)).timeout(java.time.Duration.ofSeconds(20)).header("Accept","application/sparql-results+json").GET().build();
            // The 200 and the first rows are on the wire when the timeout fires: the client must see a broken response,
            // not a cleanly terminated short result.
            var error=assertThrows(java.io.IOException.class,() -> HTTP.send(request,HttpResponse.BodyHandlers.ofString()));
            assertNotNull(error);
            // The server is still usable afterwards
            assertEquals(200,get(server,"/svc/query?query="+encode("ASK {}"),"*/*").statusCode());
        } finally { org.apache.jena.sparql.function.FunctionRegistry.get().remove("urn:test:slowTrue"); }
    }
    /** Takes longer than the test's query timeout and rejects every row, so the timeout fires before the first row. */
    public static class SlowFalse extends org.apache.jena.sparql.function.FunctionBase1 {
        @Override public org.apache.jena.sparql.expr.NodeValue exec(org.apache.jena.sparql.expr.NodeValue value) {
            try { Thread.sleep(300); } catch(InterruptedException e) { Thread.currentThread().interrupt(); }
            return org.apache.jena.sparql.expr.NodeValue.FALSE;
        }
    }
    /** Accepts every row, 1 ms each, so a 5,000 row query outlasts a 300 ms overall timeout. */
    public static class SlowTrue extends org.apache.jena.sparql.function.FunctionBase1 {
        @Override public org.apache.jena.sparql.expr.NodeValue exec(org.apache.jena.sparql.expr.NodeValue value) {
            try { Thread.sleep(1); } catch(InterruptedException e) { Thread.currentThread().interrupt(); }
            return org.apache.jena.sparql.expr.NodeValue.TRUE;
        }
    }
    private static final String CONFIG_PREFIXES="""
            PREFIX f: <http://jena.apache.org/fuseki#>
            PREFIX ja: <http://jena.hpl.hp.com/2005/11/Assembler#>
            PREFIX graphql: <https://telicent.io/fuseki/modules/graphql#>
            PREFIX : <urn:test:>
            """;
    private static GraphServer startConfig(String turtle,List<GraphLifecycle> services) {
        return GraphServer.create().port(0).loopback(true).services(services).parseConfig(org.apache.jena.riot.RDFParser.create()
                .fromString(CONFIG_PREFIXES+turtle).lang(org.apache.jena.riot.Lang.TURTLE).toModel()).build().start();
    }
    private static HttpResponse<String> getWithoutAccept(GraphServer server,String path) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(URI.create(server.getBaseUri()+path)).timeout(java.time.Duration.ofSeconds(10)).GET().build(),HttpResponse.BodyHandlers.ofString());
    }
    private static String contentType(HttpResponse<?> response) { return response.headers().firstValue("Content-Type").orElse(""); }

    @Test void relativeIrisResolveAgainstFusekiParseBaseNotTheWorkingDirectory() throws Exception {
        try(var server=start(null)) {
            assertEquals(204,post(server,"/ds/update","application/sparql-update","INSERT DATA { <thing> <urn:p> \"relative\" }","*/*").statusCode());
            var stored=query(server,"SELECT ?s { ?s <urn:p> \"relative\" }","application/sparql-results+json");
            assertTrue(stored.body().contains("http://server/unset-base/thing"),stored.body());
            assertFalse(stored.body().contains("file:"),stored.body());
            // A relative IRI in a query resolves the same way, so it finds what a relative update wrote.
            assertTrue(query(server,"ASK { <thing> <urn:p> \"relative\" }","application/sparql-results+json").body().contains("true"));
            var bound=query(server,"SELECT ?x { BIND(<other> AS ?x) }","application/sparql-results+json");
            assertTrue(bound.body().contains("http://server/unset-base/other"),bound.body());
            // An explicit BASE still wins.
            var based=query(server,"BASE <http://example.org/> SELECT ?x { BIND(<other> AS ?x) }","application/sparql-results+json");
            assertTrue(based.body().contains("http://example.org/other"),based.body());
        }
    }
    @Test void resultFormatsFollowFusekiNegotiation() throws Exception {
        try(var server=start(null)) {
            assertEquals(204,post(server,"/ds/update","application/sparql-update",INSERT,"*/*").statusCode());
            String select="/ds/query?query="+encode("SELECT ?o { <urn:s> <urn:p> ?o }");
            var none=getWithoutAccept(server,select);
            assertEquals(200,none.statusCode()); assertTrue(contentType(none).startsWith("application/sparql-results+xml"),contentType(none));
            var any=get(server,select,"*/*");
            assertTrue(contentType(any).startsWith("application/sparql-results+json"),contentType(any)); assertTrue(any.body().contains("\"bindings\""));
            var json=get(server,select,"application/json");
            assertEquals(200,json.statusCode()); assertTrue(contentType(json).startsWith("application/json"),contentType(json)); assertTrue(json.body().contains("\"bindings\""));
            var xml=get(server,select,"application/xml");
            assertEquals(200,xml.statusCode()); assertTrue(xml.body().contains("<sparql"),xml.body());
            var text=get(server,select,"text/plain");
            assertEquals(200,text.statusCode()); assertTrue(text.body().contains("| o"),text.body());
            var format=get(server,select+"&format=json","application/sparql-results+xml");
            assertTrue(contentType(format).startsWith("application/sparql-results+json"),contentType(format));
            var output=get(server,select+"&output=csv","*/*");
            assertTrue(contentType(output).startsWith("text/csv"),contentType(output)); assertTrue(output.body().startsWith("o"));
            assertEquals(200,get(server,select,"application/sparql-results+thrift").statusCode());
            // ASK isn't offered in Thrift: the Accept header falls back to XML, an explicit ?format= is refused.
            assertTrue(query(server,"ASK {}","application/sparql-results+thrift").body().contains("<boolean>true</boolean>"));
            assertEquals(400,get(server,"/ds/query?query="+encode("ASK {}")+"&format=thrift","*/*").statusCode());
            assertEquals(400,get(server,select+"&format=image/png","*/*").statusCode());
            String construct="/ds/query?query="+encode("CONSTRUCT { ?s ?p ?o } WHERE { ?s ?p ?o }");
            assertEquals("text/turtle",contentType(getWithoutAccept(server,construct)));
            assertTrue(contentType(get(server,construct,"image/png")).startsWith("text/turtle"));
            for(String quads:List.of("application/trig","application/n-quads")) {
                var response=get(server,construct,quads);
                assertEquals(200,response.statusCode(),quads); assertTrue(response.body().contains("value"),quads);
                assertEquals(quads,contentType(response),quads);
            }
            assertTrue(contentType(get(server,construct+"&output=nt","text/turtle")).startsWith("application/n-triples"));
        }
    }
    @Test void graphQlOverGetIsNotTreatedAsSparql() throws Exception {
        String turtle="""
                [] a f:Server; f:services (:svc) .
                :svc a f:Service; f:name "/svc"; f:dataset :data;
                    f:endpoint [f:operation f:query; f:name "query"];
                    f:endpoint [f:operation f:query; f:name ""];
                    f:endpoint [f:operation graphql:graphql; f:name "graphql";
                        ja:context [ja:cxtName "graphql:executor"; ja:cxtValue "io.telicent.jena.graphql.execution.telicent.graph.TelicentGraphExecutor"]] .
                :data a ja:MemoryDataset .
                """;
        try(var server=startConfig(turtle,List.of(new io.telicent.graphql.GraphQlEndpoints()))) {
            String graphql="query { node(uri: \"urn:none\") { uri } }";
            var get=get(server,"/svc/graphql?query="+encode(graphql),"application/json");
            assertEquals(200,get.statusCode(),get.body());
            var post=post(server,"/svc/graphql","application/json","{\"query\":"+com.fasterxml.jackson.databind.json.JsonMapper.builder().build().writeValueAsString(graphql)+"}","application/json");
            assertEquals(post.body(),get.body());
            // ?query= on SPARQL endpoints, including the dataset URL, is still SPARQL.
            assertTrue(get(server,"/svc/query?query="+encode("ASK {}"),"*/*").body().contains("true"));
            assertTrue(get(server,"/svc?query="+encode("ASK {}"),"*/*").body().contains("true"));
        }
    }
    @Test void graphQlAnswersAsFusekiDid() throws Exception {
        String turtle="""
                [] a f:Server; f:services (:svc) .
                :svc a f:Service; f:name "/svc"; f:dataset :data;
                    f:endpoint [f:operation graphql:graphql; f:name "graphql";
                        ja:context [ja:cxtName "graphql:executor"; ja:cxtValue "io.telicent.jena.graphql.execution.telicent.graph.TelicentGraphExecutor"]] .
                :data a ja:MemoryDataset .
                """;
        try(var server=startConfig(turtle,List.of(new io.telicent.graphql.GraphQlEndpoints()))) {
            String ok="{\"query\":\"query { node(uri: \\\"urn:none\\\") { uri } }\"}";
            for(String accept:List.of("application/json","application/graphql-response+json","*/*","text/html")) {
                var response=post(server,"/svc/graphql","application/json",ok,accept);
                assertEquals(200,response.statusCode(),accept);
                assertEquals("application/graphql-response+json",contentType(response),accept);
            }
            var get=get(server,"/svc/graphql?query="+encode("query { node(uri: \"urn:none\") { uri } }"),"application/json");
            assertEquals(200,get.statusCode(),get.body());
            assertEquals("application/graphql-response+json",contentType(get));
            // Errors and no data: 400, still a GraphQL response
            var syntax=post(server,"/svc/graphql","application/json","{\"query\":\"query { node(uri: \"}","*/*");
            assertEquals(400,syntax.statusCode(),syntax.body());
            assertTrue(syntax.body().contains("InvalidSyntax"),syntax.body());
            assertEquals("application/graphql-response+json",contentType(syntax));
            var unknown=post(server,"/svc/graphql","application/json","{\"query\":\"query { node(uri: \\\"urn:none\\\") { noSuchField } }\"}","*/*");
            assertEquals(400,unknown.statusCode(),unknown.body());
            assertTrue(unknown.body().contains("ValidationError"),unknown.body());
            // Requests that can't be parsed: 400 with a plain-text message
            assertEquals(400,post(server,"/svc/graphql","application/json","{not json","*/*").statusCode());
            assertEquals(400,post(server,"/svc/graphql","text/plain",ok,"*/*").statusCode());
            assertEquals(400,post(server,"/svc/graphql","application/graphql","query { node(uri: \"urn:none\") { uri } }","*/*").statusCode());
            assertEquals(400,post(server,"/svc/graphql","application/json","{}","*/*").statusCode());
            var noQuery=get(server,"/svc/graphql","*/*");
            assertEquals(400,noQuery.statusCode());
            assertTrue(noQuery.body().contains("MUST have a non-empty query parameter"),noQuery.body());
            // A missing Content-Type is read as JSON
            var untyped=HTTP.send(HttpRequest.newBuilder(URI.create(server.getBaseUri()+"/svc/graphql")).timeout(java.time.Duration.ofSeconds(10))
                    .POST(HttpRequest.BodyPublishers.ofString(ok)).build(),HttpResponse.BodyHandlers.ofString());
            assertEquals(200,untyped.statusCode(),untyped.body());
        }
    }
    @Test void configurationFileMayBeAttachedWithEquals(@TempDir Path directory) throws Exception {
        Path config=directory.resolve("config.ttl");
        java.nio.file.Files.writeString(config,CONFIG_PREFIXES+"""
                [] a f:Server; f:services (:svc) .
                :svc a f:Service; f:name "/svc"; f:dataset :data; f:endpoint [f:operation f:query; f:name "query"] .
                :data a ja:MemoryDataset .
                """);
        for(String[] arguments:List.of(new String[]{"--port=0","--config="+config},new String[]{"--port","0","--config",config.toString()},
                new String[]{"--port=0","--conf="+config})) {
            try(var server=GraphServer.create().services(List.of()).loopback(true).configure(arguments).build().start()) {
                assertTrue(get(server,"/svc/query?query="+encode("ASK {}"),"*/*").body().contains("true"),String.join(" ",arguments));
            }
        }
        assertThrows(org.apache.jena.cmd.CmdException.class,()->GraphServer.create().services(List.of()).configure("--bogus=1"));
    }
    @Test void malformedSecurityLabelIsA400AndWritesNothing() throws Exception {
        try(var server=start(null)) {
            var request=HttpRequest.newBuilder(URI.create(server.getBaseUri()+"/ds/data?graph=urn:labelled"))
                    .header("Content-Type","text/turtle").header("Security-Label","(((not a label")
                    .PUT(HttpRequest.BodyPublishers.ofString("<urn:x> <urn:p> 1 .")).build();
            var response=HTTP.send(request,HttpResponse.BodyHandlers.ofString());
            assertEquals(400,response.statusCode(),response.body());
            assertTrue(query(server,"ASK { GRAPH <urn:labelled> { ?s ?p ?o } }","*/*").body().contains("false"));
        }
    }
    @Test void requestSizeLimitAboveTwoGibibytesIsAccepted() throws Exception {
        Properties config=new Properties(); config.setProperty("MAX_REQUEST_BYTES","3000000000");
        Configurator.addSource(new PropertiesSource(config));
        try(var server=start(null)) {
            assertEquals(204,post(server,"/ds/update","application/sparql-update",INSERT,"*/*").statusCode());
        } finally { Configurator.reset(); }
        config=new Properties(); config.setProperty("MAX_REQUEST_BYTES","10");
        Configurator.addSource(new PropertiesSource(config));
        try(var server=start(null)) {
            assertEquals(413,post(server,"/ds/update","application/sparql-update",INSERT,"*/*").statusCode());
        } finally { Configurator.reset(); }
    }
    @Test void shaclRefusesServiceButAcceptsImports() throws Exception {
        String turtle="""
                [] a f:Server; f:services (:svc) .
                :svc a f:Service; f:name "/svc"; f:dataset :data; f:endpoint [f:operation f:shacl; f:name "shacl"] .
                :data a ja:MemoryDataset .
                """;
        String shapes="""
                @prefix sh: <http://www.w3.org/ns/shacl#> .
                @prefix ex: <http://example/> .
                ex:S a sh:NodeShape ; sh:targetNode ex:x ; sh:property [ sh:path ex:p ; sh:minCount 1 ] .
                """;
        String imports="@prefix owl: <http://www.w3.org/2002/07/owl#> . <urn:shapes> owl:imports <http://example.invalid/shapes.ttl> .\n"+shapes;
        String service="""
                @prefix sh: <http://www.w3.org/ns/shacl#> .
                @prefix ex: <http://example/> .
                ex:S a sh:NodeShape ; sh:targetNode ex:x ;
                    sh:sparql [ sh:select "SELECT $this { SERVICE <http://example.invalid/sparql> { ?s ?p ?o } }" ] .
                """;
        try(var server=startConfig(turtle,List.of())) {
            var plain=post(server,"/svc/shacl?graph=default","text/turtle",shapes,"text/turtle");
            assertEquals(200,plain.statusCode(),plain.body()); assertTrue(plain.body().contains("conforms"));
            // As Fuseki-based Graph: owl:imports is accepted and not resolved.
            var imported=post(server,"/svc/shacl?graph=default","text/turtle",imports,"text/turtle");
            assertEquals(200,imported.statusCode(),imported.body()); assertTrue(imported.body().contains("conforms"));
            var remote=post(server,"/svc/shacl?graph=default","text/turtle",service,"text/turtle");
            assertEquals(400,remote.statusCode()); assertTrue(remote.body().contains("SERVICE"),remote.body());
            // As Fuseki: shapes with an unknown content type are read as Turtle.
            assertEquals(200,post(server,"/svc/shacl?graph=default","application/octet-stream",shapes,"text/turtle").statusCode());
        }
    }
    private static GraphServer start(String tdb) {
        return GraphServer.create().port(0).loopback(true).services(List.of())
                .add("/ds",tdb==null ? DatasetFactory.createTxnMem() : TDB2Factory.connectDataset(tdb)).build().start();
    }
    private static HttpResponse<String> query(GraphServer server,String query,String accept) throws Exception { return get(server,"/ds/query?query="+encode(query),accept); }
    private static HttpResponse<String> get(GraphServer server,String path,String accept) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(URI.create(server.getBaseUri()+path)).timeout(java.time.Duration.ofSeconds(10)).header("Accept",accept).GET().build(),HttpResponse.BodyHandlers.ofString());
    }
    private static HttpResponse<String> post(GraphServer server,String path,String type,String body,String accept) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(URI.create(server.getBaseUri()+path)).timeout(java.time.Duration.ofSeconds(10)).header("Content-Type",type).header("Accept",accept).POST(HttpRequest.BodyPublishers.ofString(body)).build(),HttpResponse.BodyHandlers.ofString());
    }
    private static String encode(String text) { return URLEncoder.encode(text,StandardCharsets.UTF_8); }
}
