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

import io.telicent.core.CQRS;
import io.telicent.core.DistributionLifecycleService;
import io.telicent.smart.cache.configuration.Configurator;
import io.telicent.smart.cache.security.data.DataAccessAuthorizer;
import io.telicent.smart.cache.security.data.plugins.*;
import io.telicent.smart.cache.security.data.labels.*;
import io.telicent.smart.cache.sources.TelicentHeaders;
import io.telicent.utils.ServletUtils;
import jakarta.servlet.http.*;
import org.apache.jena.graph.*;
import org.apache.jena.query.*;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.riot.*;
import org.apache.jena.sparql.core.*;
import org.apache.jena.update.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** SPARQL and Graph Store transport over Jena. All data access shares the same authorised view. */
public final class GraphProtocolServlet extends HttpServlet {
    /**
     * Base IRI for SPARQL queries and updates, as Fuseki's {@code Fuseki.BaseParserSPARQL}. Without it, relative IRIs in
     * a request with no BASE would resolve against the server process's working directory ({@code file:///...}).
     */
    public static final String SPARQL_PARSE_BASE="http://server/unset-base/";
    // Fuseki's offers and fallbacks (DEF.rsOfferTable, DEF.rsOfferBoolean, DEF.constructOffer), so clients get the same
    // formats: no Accept header, or nothing acceptable, gives XML results or Turtle rather than a 406.
    private static final org.apache.jena.atlas.web.AcceptList SELECT_OFFER=org.apache.jena.atlas.web.AcceptList.create(
            WebContent.contentTypeResultsJSON,WebContent.contentTypeJSON,WebContent.contentTypeTextCSV,
            WebContent.contentTypeTextTSV,WebContent.contentTypeResultsXML,WebContent.contentTypeXML,
            WebContent.contentTypeResultsThrift,WebContent.contentTypeTextPlain);
    private static final org.apache.jena.atlas.web.AcceptList ASK_OFFER=org.apache.jena.atlas.web.AcceptList.create(
            WebContent.contentTypeResultsJSON,WebContent.contentTypeJSON,WebContent.contentTypeTextCSV,
            WebContent.contentTypeTextTSV,WebContent.contentTypeResultsXML,WebContent.contentTypeXML,
            WebContent.contentTypeTextPlain);
    private static final org.apache.jena.atlas.web.AcceptList CONSTRUCT_OFFER=org.apache.jena.atlas.web.AcceptList.create(
            WebContent.contentTypeTurtle,WebContent.contentTypeNTriples,WebContent.contentTypeRDFXML,
            WebContent.contentTypeTriX,WebContent.contentTypeTriXxml,WebContent.contentTypeJSONLD,
            WebContent.contentTypeRDFJSON,WebContent.contentTypeRDFThrift,WebContent.contentTypeTriG,
            WebContent.contentTypeNQuads);
    // Fuseki's short names for ?output=, ?format= and ?results= (Responses.shortNamesResultSet and shortNamesGraph).
    private static final Map<String,String> RESULT_SHORT_NAMES=Map.of("json",WebContent.contentTypeResultsJSON,
            "sparql",WebContent.contentTypeResultsXML,"xml",WebContent.contentTypeResultsXML,
            "text",WebContent.contentTypeTextPlain,"csv",WebContent.contentTypeTextCSV,
            "tsv",WebContent.contentTypeTextTSV,"thrift",WebContent.contentTypeResultsThrift);
    private static final Map<String,String> GRAPH_SHORT_NAMES=Map.of("json-ld",WebContent.contentTypeJSONLD,
            "rdf/json",WebContent.contentTypeRDFJSON,"json",WebContent.contentTypeJSONLD,
            "xml",WebContent.contentTypeRDFXML,"text",WebContent.contentTypeTurtle,"ttl",WebContent.contentTypeTurtle,
            "turtle",WebContent.contentTypeTurtle,"nt",WebContent.contentTypeNTriples,
            "n-quads",WebContent.contentTypeNQuads,"trig",WebContent.contentTypeTriG);

    /** Parses a SPARQL query as Fuseki does: ARQ syntax, {@link #SPARQL_PARSE_BASE} as the base IRI. */
    public static Query parseQuery(String text) { return QueryFactory.create(text,SPARQL_PARSE_BASE,Syntax.syntaxARQ); }
    /** Parses a SPARQL update as Fuseki does: ARQ syntax, {@link #SPARQL_PARSE_BASE} as the base IRI. */
    public static UpdateRequest parseUpdate(String text) { return UpdateFactory.create(text,SPARQL_PARSE_BASE,Syntax.syntaxARQ); }

    private final GraphDatasetHandle dataset;
    private final DataSecurityPlugin plugin;
    public GraphProtocolServlet(GraphDatasetHandle dataset) {
        this.dataset=dataset; this.plugin=DataSecurityPluginLoader.load();
    }
    @Override protected void service(HttpServletRequest request,HttpServletResponse response) throws IOException {
        GraphEndpoint endpoint=null;
        try {
            String suffix=GraphRequestPathFilter.routedPath(request).substring(dataset.getName().length()).replaceFirst("^/+", "");
            List<GraphEndpoint> endpoints=dataset.getDataService().getEndpoints().stream().filter(e -> e.getName().equals(suffix)).toList();
            if(endpoints.isEmpty()) endpoints=dataset.getDataService().getEndpoints(GraphOperation.GSP_Direct_R);
            if(endpoints.isEmpty()) throw new GraphHttpException(404,"Unknown dataset endpoint");
            if (request.getMethod().equals("OPTIONS")) {
                boolean uploadOnly=endpoints.stream().allMatch(e -> e.getOperation().equals(GraphOperation.Upload));
                boolean directOnly=endpoints.stream().allMatch(e -> e.getOperation().equals(GraphOperation.GSP_Direct_R));
                response.setHeader("Allow",uploadOnly ? "POST, OPTIONS" : directOnly ? "GET, HEAD, OPTIONS" : "GET, HEAD, POST, PUT, DELETE, OPTIONS");
                response.setStatus(204); return;
            }
            endpoint=select(request,endpoints);
            dataset.getDataService().recordRequest(endpoint.getOperation());
            GraphRequest action=new GraphRequest(System.nanoTime(),GraphLog.configLog,request,response);
            action.dataset(dataset);
            action.getContext().putAll(endpoint.getContext());
            if(endpoint.getProcessor()!=null) { endpoint.getProcessor().execute(action); endpoint.succeeded(); return; }
            GraphOperation operation=endpoint.getOperation();
            if(operation.equals(GraphOperation.Query)) query(action);
            else if(operation.equals(GraphOperation.Update)) update(action);
            else if(operation.equals(GraphOperation.Shacl)) shacl(action);
            else if(operation.equals(GraphOperation.Patch)) patch(action);
            else if(operation.equals(GraphOperation.PREFIXES_R)) {
                action.getResponse().setContentType("application/json");
                io.telicent.backup.utils.JsonFileUtils.OBJECT_MAPPER.writeValue(action.getResponse().getOutputStream(),dataset.getDataService().getDataset().prefixes().getMapping());
            }
            else if(operation.equals(GraphOperation.GSP_R) || operation.equals(GraphOperation.GSP_Direct_R) || operation.equals(GraphOperation.GSP_RW) || operation.equals(GraphOperation.Upload)) graphStore(action,operation);
            else throw new GraphHttpException(501,"Operation is not configured with a handler");
            endpoint.succeeded();
        } catch(GraphHttpException e) { if(endpoint!=null) endpoint.failed(); error(request,response,e.getStatusCode(),e.getMessage()); }
        catch(io.telicent.smart.cache.security.data.DataSecurityException | MalformedLabelsException e) { if(endpoint!=null) endpoint.failed(); error(request,response,400,"Invalid security labels"); }
        catch(QueryParseException | RiotException e) { if(endpoint!=null) endpoint.failed(); error(request,response,400,e.getMessage()); }
        catch(QueryCancelledException e) { if(endpoint!=null) endpoint.failed(); error(request,response,503,"Query timeout"); }
        // As Fuseki: a query the server's context forbids (e.g. SERVICE with arq:httpServiceAllowed false) is a 422.
        catch(QueryDeniedException e) { if(endpoint!=null) endpoint.failed(); error(request,response,422,e.getMessage()); }
        catch(RuntimeException e) { if(endpoint!=null) endpoint.failed(); GraphLog.configLog.error("Graph request failed",e); error(request,response,500,"Graph request failed"); }
    }
    private static void error(HttpServletRequest request,HttpServletResponse response,int status,String message) throws IOException {
        if(response.isCommitted()) {
            // The status and part of the body have already gone out, so the status can't change. Drop the connection
            // rather than letting the container end the response normally: a cleanly terminated 200 would make a failed
            // request look like a short, successful one.
            GraphLog.configLog.warn("{} {} failed after the response was committed ({} {}); closing the connection",
                    request.getMethod(),request.getRequestURI(),status,message);
            if(!abortConnection(request)) throw new IOException(message);
            return;
        }
        response.resetBuffer(); response.setStatus(status); response.setContentType("text/plain;charset=UTF-8");
        byte[] body=(message==null ? "Graph request failed" : message).getBytes(StandardCharsets.UTF_8);
        // The handler may already have opened the output stream (query results, SHACL reports, Graph Store reads), in
        // which case getWriter() is illegal.
        response.getOutputStream().write(body);
    }
    /** Closes the client connection immediately, so a committed response is not completed. False if the container isn't Grizzly. */
    private static boolean abortConnection(jakarta.servlet.ServletRequest request) {
        while(request instanceof jakarta.servlet.ServletRequestWrapper wrapper) request=wrapper.getRequest();
        if(!(request instanceof org.glassfish.grizzly.servlet.HttpServletRequestImpl grizzly)) return false;
        grizzly.getRequest().getConnection().terminateWithReason(new IOException("Graph request failed after the response was committed"));
        return true;
    }
    private GraphEndpoint select(HttpServletRequest request,List<GraphEndpoint> endpoints) {
        String method=request.getMethod();
        String type=contentType(request);
        boolean query=request.getParameter("query")!=null || type.equals("application/sparql-query");
        boolean update=request.getParameter("update")!=null || type.equals("application/sparql-update");
        // Protocol dispatch has priority over endpoint enumeration order (RDF statement order is arbitrary).
        // A GraphQL endpoint also takes ?query=, so it only means SPARQL where a SPARQL query endpoint is a candidate.
        boolean graphql=endpoints.stream().anyMatch(e -> e.getOperation().equals(GraphOperation.GRAPHQL));
        var sparqlQuery=endpoints.stream().filter(e -> e.getOperation().equals(GraphOperation.Query)).findFirst();
        if(query && (sparqlQuery.isPresent() || !graphql)) return sparqlQuery
                .orElseThrow(() -> new GraphHttpException(405,"Query operation is not configured"));
        if(update) return endpoints.stream().filter(e -> e.getOperation().equals(GraphOperation.Update)
                || e.getOperation().uri().equals("http://telicent.io/cqrs#update")).findFirst()
                .orElseThrow(() -> new GraphHttpException(405,"Update operation is not configured"));
        for(var endpoint:endpoints) {
            var op=endpoint.getOperation();
            if(op.equals(GraphOperation.Query) && (query || endpoints.size()==1 && Set.of("GET","HEAD","POST").contains(method))) return endpoint;
            if((op.equals(GraphOperation.Update) || op.uri().equals("http://telicent.io/cqrs#update")) && (update || endpoints.size()==1 && method.equals("POST"))) return endpoint;
            if(op.equals(GraphOperation.Patch) && Set.of("POST","PATCH").contains(method)) return endpoint;
            if(op.equals(GraphOperation.PREFIXES_R) && Set.of("GET","HEAD").contains(method)) return endpoint;
            if(op.equals(GraphOperation.Shacl) && method.equals("POST")) return endpoint;
            if(op.equals(GraphOperation.GRAPHQL) && Set.of("GET","POST").contains(method)) return endpoint;
            if((op.equals(GraphOperation.GSP_R) || op.equals(GraphOperation.GSP_Direct_R)) && Set.of("GET","HEAD").contains(method)) return endpoint;
            if(op.equals(GraphOperation.GSP_RW) || op.equals(GraphOperation.Upload) && method.equals("POST")) return endpoint;
        }
        throw new GraphHttpException(405,"Method is not supported by this endpoint");
    }
    private void query(GraphRequest action) throws IOException {
        var request=action.getRequest(); var response=action.getResponse();
        String method=request.getMethod();
        if(!Set.of("GET","HEAD","POST").contains(method)) throw new GraphHttpException(405,"Queries require GET or POST");
        String text;
        if(method.equals("POST") && contentType(request).equals("application/sparql-query")) text=body(request);
        else {
            if(method.equals("POST") && !contentType(request).equals("application/x-www-form-urlencoded")) throw new GraphHttpException(415,"Expected SPARQL query or form content");
            text=singleParameter(request,"query");
        }
        if(text==null || text.isBlank()) throw new GraphHttpException(400,"Query is required");
        Query query=parseQuery(text);
        if(!query.isSelectType() && !query.isAskType() && !query.isConstructType() && !query.isDescribeType()) throw new GraphHttpException(400,"Unsupported query form");
        boolean results=query.isSelectType() || query.isAskType();
        // Content type to send, and the language to write it in (application/json and application/xml are results).
        String format=results ? chooseFormat(request,query.isSelectType() ? SELECT_OFFER : ASK_OFFER,WebContent.contentTypeResultsXML,RESULT_SHORT_NAMES)
                : chooseFormat(request,CONSTRUCT_OFFER,WebContent.contentTypeTurtle,GRAPH_SHORT_NAMES);
        boolean plain=results && format.equals(WebContent.contentTypeTextPlain);
        Lang language=plain ? null : results ? WebContent.contentTypeToLangResultSet(format) : RDFLanguages.contentTypeToLang(format);
        if(!plain && (language==null || results && !org.apache.jena.riot.resultset.ResultSetWriterRegistry.isRegistered(language)
                || !results && !RDFWriterRegistry.contains(language))) throw new GraphHttpException(400,"Not recognized for SPARQL results: "+format);
        if(query.isAskType() && language!=null && language.equals(org.apache.jena.riot.resultset.ResultSetLang.RS_Thrift)) throw new GraphHttpException(400,"Can't write a boolean result in thrift");
        DatasetGraph base=dataset.getDataService().getDataset();
        base.begin(ReadWrite.READ);
        try(DataAccessAuthorizer authorizer=plugin.prepareGraphAuthorizer(ServletUtils.requestContextFrom(action))) {
            DatasetGraph view=authorisedView(plugin,authorizer,action,base);
            List<String> defaults=parameters(request,"default-graph-uri"), named=parameters(request,"named-graph-uri");
            boolean protocol=!defaults.isEmpty() || !named.isEmpty();
            if(protocol && query.hasDatasetDescription()) throw new GraphHttpException(400,"Dataset supplied in both query and protocol");
            if(protocol || query.hasDatasetDescription()) {
                DatasetDescription description=protocol ? DatasetDescription.create(defaults,named) : DatasetDescription.create(query);
                view=DynamicDatasets.dynamicDataset(description,view,false);
                query.getGraphURIs().clear(); query.getNamedGraphURIs().clear();
            }
            if(!action.getContext().isDefined(org.apache.jena.query.ARQ.queryTimeout)) {
                action.getContext().set(org.apache.jena.query.ARQ.queryTimeout,Configurator.get("QUERY_TIMEOUT",Long::parseLong,120000L));
            }
            try(QueryExecution execution=QueryExecution.dataset(DatasetFactory.wrap(view)).query(query).context(action.getContext())
                    .build()) {
                // As Fuseki: result sets declare UTF-8 except where the format carries its own encoding (XML) or has none
                // (Thrift); CONSTRUCT and DESCRIBE responses declare no charset.
                boolean binary=format.equals(WebContent.contentTypeResultsThrift);
                boolean xml=format.equals(WebContent.contentTypeResultsXML) || format.equals(WebContent.contentTypeXML);
                response.setContentType(!results || binary || xml ? format : format+"; charset=utf-8"); response.setHeader("Vary","Accept");
                OutputStream output=method.equals("HEAD") ? OutputStream.nullOutputStream() : response.getOutputStream();
                if(query.isSelectType()) {
                    ResultSet rows=execution.execSelect();
                    // execSelect() is lazy and the formatters flush the results header before reading the first row,
                    // which commits a 200. Produce the first row now, as Fuseki does, so errors and the first-row
                    // timeout raised while starting the query still get a proper error status.
                    rows.hasNext();
                    if(plain) ResultSetFormatter.out(output,rows,query);
                    else org.apache.jena.riot.ResultSetMgr.write(output,rows,language);
                } else if(query.isAskType()) {
                    boolean result=execution.execAsk();
                    if(plain) ResultSetFormatter.out(output,result);
                    else org.apache.jena.riot.ResultSetMgr.write(output,result,language);
                } else {
                    Model model=query.isConstructType() ? execution.execConstruct() : execution.execDescribe();
                    try { RDFDataMgr.write(output,model,language); }
                    finally { model.close(); }
                }
            }
        } finally { base.end(); }
    }
    public static DatasetGraph authorisedView(DataSecurityPlugin plugin,DataAccessAuthorizer authorizer,GraphRequest action,DatasetGraph dataset) {
        if(!authorizer.isSecureDataset(dataset)) return dataset;
        return ServletUtils.authorisedDataset(authorizer,action,dataset)
                .orElseThrow(() -> new GraphHttpException(403,"Dataset access denied"));
    }
    private void update(GraphRequest action) throws IOException {
        if(!action.getRequest().getMethod().equals("POST")) throw new GraphHttpException(405,"Updates require POST");
        if(plugin.prepareLabelledDataset(dataset.getDataService().getDataset()).isPresent()) {
            throw new GraphHttpException(405,"Secured SPARQL writes require a configured CQRS endpoint");
        }
        UpdateRequest update=parseUpdate(updateText(action.getRequest()));
        DatasetGraph base=dataset.getDataService().getDataset(); base.begin(ReadWrite.WRITE);
        try {
            UpdateExecution.dataset(DatasetFactory.wrap(base)).update(update).context(action.getContext()).execute(); base.commit(); updateSucceeded(action);
        } catch(RuntimeException e) { base.abort(); throw e; }
        finally { base.end(); }
    }
    /**
     * Answers a successful SPARQL Update as Fuseki does: 204 No Content, or for an HTML form post
     * ({@code application/x-www-form-urlencoded}) 200 with Fuseki's small "Update succeeded" page.
     */
    public static void updateSucceeded(GraphRequest action) throws IOException {
        var response=action.getResponse();
        if(!contentType(action.getRequest()).equals("application/x-www-form-urlencoded")) { response.setStatus(204); return; }
        response.setStatus(200);
        response.setContentType("text/html;charset=utf-8");
        response.getOutputStream().write(("<html>\n<head>\n</head>\n<body>\n<h1>Success</h1>\n<p>\nUpdate succeeded\n</p>\n</body>\n</html>\n")
                .getBytes(StandardCharsets.UTF_8));
    }
    public static String updateText(HttpServletRequest request) throws IOException {
        if(request.getParameter("using-graph-uri")!=null || request.getParameter("using-named-graph-uri")!=null) throw new GraphHttpException(400,"Dataset parameters are not supported for updates");
        String type=contentType(request);
        String text;
        if(type.equals("application/sparql-update")) text=body(request);
        else if(type.equals("application/x-www-form-urlencoded")) text=singleParameter(request,"update");
        else throw new GraphHttpException(415,"Expected SPARQL update or form content");
        if(text==null || text.isBlank()) throw new GraphHttpException(400,"Update is required");
        return text;
    }
    private void shacl(GraphRequest action) throws IOException {
        var request=action.getRequest(); var base=dataset.getDataService().getDataset();
        // As Fuseki: shapes with no or an unknown content type are read as Turtle; HTML form data is refused.
        String type=contentType(request);
        if(type.equals("application/x-www-form-urlencoded")) throw new GraphHttpException(400,"HTML Form data sent to SHACL validation server");
        Lang language=type.isEmpty() || RDFLanguages.contentTypeToLang(type)==null ? Lang.TURTLE : RDFLanguages.contentTypeToLang(type);
        Graph shapes=RDFParser.create().source(new ByteArrayInputStream(bodyBytes(request))).lang(language).toGraph();
        checkShapes(shapes);
        String format=negotiate(request,List.of("text/turtle","application/n-triples","application/rdf+xml","application/ld+json"));
        String name=singleParameter(request,"graph"); Node graph=name==null || name.equals("default") ? Quad.defaultGraphIRI : NodeFactory.createURI(name);
        base.begin(ReadWrite.READ);
        try(var authorizer=plugin.prepareGraphAuthorizer(ServletUtils.requestContextFrom(action))) {
            var view=authorisedView(plugin,authorizer,action,base);
            if(!Quad.isDefaultGraph(graph) && !view.containsGraph(graph)) throw new GraphHttpException(404,"Graph not found");
            Graph data=view.getGraph(graph);
            String target=singleParameter(request,"target");
            var report=target==null ? org.apache.jena.shacl.ShaclValidator.get().validate(shapes,data)
                    : org.apache.jena.shacl.ShaclValidator.get().validate(shapes,data,NodeFactory.createURI(data.getPrefixMapping().expandPrefix(target)));
            action.getResponse().setContentType(format);
            RDFDataMgr.write(action.getResponse().getOutputStream(),report.getGraph(),RDFLanguages.contentTypeToLang(format));
        } finally { base.end(); shapes.close(); }
    }
    // The SHACL-SPARQL predicates that carry executable queries.
    private static final List<Node> SHACL_QUERY_PREDICATES=List.of(org.apache.jena.shacl.vocabulary.SHACL.select,
            org.apache.jena.shacl.vocabulary.SHACL.ask,org.apache.jena.shacl.vocabulary.SHACL.construct);
    /**
     * Refuses shapes with {@code SERVICE} in any SHACL-SPARQL query, so a shapes graph can't make the server send requests
     * on the caller's behalf. Jena's SHACL engine already refuses these (Fuseki-based Graph returned a 500); this makes it
     * a 400. {@code owl:imports} is accepted, as on Fuseki-based Graph: the validator doesn't resolve imports, so nothing
     * is fetched, and shapes files often declare them.
     */
    static void checkShapes(Graph shapes) {
        for(Node predicate:SHACL_QUERY_PREDICATES) {
            for(var triple:shapes.find(Node.ANY,predicate,Node.ANY).toList()) {
                Query query;
                try { query=org.apache.jena.shacl.lib.ShLib.extractSPARQLQuery(shapes,triple.getSubject()); }
                catch(RuntimeException e) { throw new GraphHttpException(400,"Bad SHACL validation request: "+e.getMessage()); }
                boolean[] service={false};
                org.apache.jena.sparql.syntax.ElementWalker.walk(query.getQueryPattern(),new org.apache.jena.sparql.syntax.ElementVisitorBase() {
                    @Override public void visit(org.apache.jena.sparql.syntax.ElementService element) { service[0]=true; }
                });
                if(service[0]) throw new GraphHttpException(400,"Bad SHACL validation request: SERVICE found in query");
            }
        }
    }
    private void graphStore(GraphRequest action,GraphOperation operation) throws IOException, io.telicent.smart.cache.security.data.DataSecurityException {
        var request=action.getRequest(); var response=action.getResponse(); String method=request.getMethod();
        if(operation.equals(GraphOperation.Upload) && !method.equals("POST")) throw new GraphHttpException(405,"Uploads require POST");
        boolean read=method.equals("GET") || method.equals("HEAD");
        boolean direct=operation.equals(GraphOperation.GSP_Direct_R);
        if(!read && (operation.equals(GraphOperation.GSP_R) || direct)) throw new GraphHttpException(405,"Read-only Graph Store endpoint");
        if(!read && !Set.of("PUT","POST","DELETE").contains(method)) throw new GraphHttpException(405,"Unsupported Graph Store method");
        if(direct && request.getQueryString()!=null) throw new GraphHttpException(400,"Query string not allowed for direct Graph Store reads");
        if(direct && GraphRequestPathFilter.routedPath(request).equals(dataset.getName())) throw new GraphHttpException(400,"Direct graph name is required");
        String graphUri=direct ? request.getRequestURL().toString() : singleParameter(request,"graph");
        if(graphUri!=null && request.getParameterMap().containsKey("default")) throw new GraphHttpException(400,"Choose graph or default");
        if(graphUri!=null && !java.net.URI.create(graphUri).isAbsolute()) throw new GraphHttpException(400,"Graph IRI must be absolute");
        Node graph=graphUri==null ? Quad.defaultGraphIRI : NodeFactory.createURI(graphUri);
        boolean datasetTarget=graphUri==null && !request.getParameterMap().containsKey("default") && !operation.equals(GraphOperation.Upload);
        DatasetGraph base=dataset.getDataService().getDataset();
        if(read) {
            String format=negotiate(request,datasetTarget ? List.of("application/trig","application/n-quads","application/ld+json")
                    : List.of("text/turtle","application/n-triples","application/rdf+xml","application/ld+json"));
            base.begin(ReadWrite.READ);
            try(DataAccessAuthorizer authorizer=plugin.prepareGraphAuthorizer(ServletUtils.requestContextFrom(action))) {
                DatasetGraph view=authorisedView(plugin,authorizer,action,base);
                if(!Quad.isDefaultGraph(graph) && !view.containsGraph(graph)) throw new GraphHttpException(404,"Graph not found");
                response.setContentType(format); response.setHeader("Vary","Accept");
                if(!method.equals("HEAD")) {
                    if(datasetTarget) RDFDataMgr.write(response.getOutputStream(),view,RDFLanguages.contentTypeToLang(format));
                    else RDFDataMgr.write(response.getOutputStream(),view.getGraph(graph),RDFLanguages.contentTypeToLang(format));
                }
            } finally { base.end(); }
            return;
        }
        DatasetGraph payload=DatasetGraphFactory.createTxnMem();
        try {
            if(!method.equals("DELETE")) {
                parsePayload(request,payload,operation.equals(GraphOperation.Upload));
            }
            base.begin(ReadWrite.WRITE);
            try {
                boolean exists=Quad.isDefaultGraph(graph) || base.containsGraph(graph);
                Optional<DatasetGraphLabelled> labelled=plugin.prepareLabelledDataset(base);
                if(method.equals("DELETE") || method.equals("PUT")) {
                    if(labelled.isPresent()) {
                        var quads=org.apache.jena.atlas.iterator.Iter.toList(base.find(datasetTarget ? Node.ANY : graph,Node.ANY,Node.ANY,Node.ANY));
                        for(var quad:quads) labelled.get().removeLabels(quad);
                    }
                    base.deleteAny(datasetTarget ? Node.ANY : graph,Node.ANY,Node.ANY,Node.ANY);
                }
                if(!method.equals("DELETE")) {
                    base.prefixes().putAll(payload.prefixes());
                    base.getGraph(graph).getPrefixMapping().setNsPrefixes(payload.prefixes().getMapping());
                    String rawLabel=request.getHeader(TelicentHeaders.SECURITY_LABEL);
                    SecurityLabels<?> labels=rawLabel==null ? null : plugin.labelsParser().parseSecurityLabels(rawLabel.getBytes(StandardCharsets.UTF_8));
                    Set<Quad> labelledQuads=new LinkedHashSet<>();
                    boolean upload=operation.equals(GraphOperation.Upload);
                    payload.find().forEachRemaining(quad -> {
                        if(plugin.labelsGraphName().filter(quad.getGraph()::equals).isPresent()) return;
                        Quad target=upload || datasetTarget ? quad : Quad.create(graph,quad.asTriple());
                        base.add(target); labelledQuads.add(target);
                    });
                    if(labelled.isPresent()) {
                        if(labels!=null) labelled.get().addLabels(labelledQuads,labels);
                        if(plugin.labelsGraphName().isPresent()) labelled.get().addLabelsGraph(payload.getGraph(plugin.labelsGraphName().get()));
                    }
                }
                base.commit(); response.setStatus(operation.equals(GraphOperation.Upload) ? 200 : method.equals("DELETE") || exists ? 204 : 201);
            } catch(RuntimeException e) { base.abort(); throw e; }
            finally { base.end(); }
        } finally { payload.close(); }
    }
    private void parsePayload(HttpServletRequest request,DatasetGraph payload,boolean upload) throws IOException {
        if(upload && contentType(request).equals("multipart/form-data")) {
            var multipart=new org.apache.commons.fileupload2.jakarta.servlet6.JakartaServletFileUpload<>();
            multipart.setMaxSize(maxRequestBytes());
            try {
                var parts=multipart.getItemIterator(request);
                String graph=null;
                boolean found=false;
                while(parts.hasNext()) {
                    var part=parts.next();
                    try(var input=part.getInputStream()) {
                        if(part.isFormField()) {
                            if(part.getFieldName().equals("graph")) graph=new String(input.readAllBytes(),StandardCharsets.UTF_8);
                            continue;
                        }
                        Lang language=RDFLanguages.contentTypeToLang(part.getContentType());
                        if(language==null || !RDFLanguages.isTriples(language) && !RDFLanguages.isQuads(language)) language=RDFLanguages.filenameToLang(part.getName());
                        if(language==null) throw new GraphHttpException(415,"Unknown RDF upload format");
                        RDFParser.create().source(input).base(wholeRequestURL(request)).lang(language)
                                .labelToNode(plugin.prepareLabelToNode()).parse(payload);
                        found=true;
                    }
                }
                if(!found) throw new GraphHttpException(400,"RDF upload file is required");
                if(graph!=null && !graph.isBlank() && !graph.equals("default")) {
                    if(!java.net.URI.create(graph).isAbsolute()) throw new GraphHttpException(400,"Graph IRI must be absolute");
                    Node target=NodeFactory.createURI(graph);
                    var defaults=org.apache.jena.atlas.iterator.Iter.toList(payload.find(Quad.defaultGraphIRI,Node.ANY,Node.ANY,Node.ANY));
                    for(var quad:defaults) { payload.delete(quad); payload.add(Quad.create(target,quad.asTriple())); }
                }
            } catch(org.apache.commons.fileupload2.core.FileUploadSizeException e) {
                throw new GraphHttpException(413,"Upload exceeds MAX_REQUEST_BYTES");
            } catch(org.apache.commons.fileupload2.core.FileUploadException e) {
                throw new GraphHttpException(400,"Invalid multipart upload");
            }
            return;
        }
        Lang language=RDFLanguages.contentTypeToLang(contentType(request));
        if(language==null) throw new GraphHttpException(415,"Unsupported RDF content type");
        RDFParser.create().source(new ByteArrayInputStream(bodyBytes(request))).base(wholeRequestURL(request))
                .lang(language).labelToNode(plugin.prepareLabelToNode()).parse(payload);
    }
    private void patch(GraphRequest action) throws IOException {
        if(!Set.of("POST","PATCH").contains(action.getRequest().getMethod())) throw new GraphHttpException(405,"RDF Patch requires POST or PATCH");
        if(!contentType(action.getRequest()).equals("application/rdf-patch")) throw new GraphHttpException(415,"Expected RDF Patch content");
        var patch=org.apache.jena.rdfpatch.RDFPatchOps.read(new ByteArrayInputStream(bodyBytes(action.getRequest())));
        var base=dataset.getDataService().getDataset();
        var labelled=plugin.prepareLabelledDataset(base);
        String raw=action.getRequestHeader(TelicentHeaders.SECURITY_LABEL);
        var label=raw==null ? null : plugin.labelsParser().parseSecurityLabels(raw.getBytes(StandardCharsets.UTF_8));
        base.begin(ReadWrite.WRITE);
        try {
            org.apache.jena.rdfpatch.RDFChanges apply=labelled.isPresent()
                    ? new io.telicent.core.RDFChangesApplyWithLabels(labelled.get(),label)
                    : new org.apache.jena.kafka.utils.RDFChangesApplyExternalTransaction(base);
            patch.apply(apply); base.commit(); action.getResponse().setStatus(204);
        } catch(RuntimeException e) { base.abort(); throw e; }
        finally { base.end(); }
    }
    /** The request URL with its query string, which Fuseki uses as the base IRI for uploaded RDF. */
    private static String wholeRequestURL(HttpServletRequest request) {
        String query=request.getQueryString();
        return query==null ? request.getRequestURL().toString() : request.getRequestURL()+"?"+query;
    }
    public static String body(HttpServletRequest request) throws IOException { return new String(bodyBytes(request),StandardCharsets.UTF_8); }
    static byte[] bodyBytes(HttpServletRequest request) throws IOException {
        // Bodies are buffered in a byte array, so the limit can't exceed the largest array the JVM allows.
        int limit=(int)Math.min(maxRequestBytes(),Integer.MAX_VALUE-9);
        byte[] bytes=request.getInputStream().readNBytes(limit+1);
        if(bytes.length>limit) throw new GraphHttpException(413,"Request body too large");
        return bytes;
    }
    /** {@code MAX_REQUEST_BYTES}, default 16 MiB, read the same way for buffered bodies and multipart uploads. */
    static long maxRequestBytes() {
        long limit=Configurator.get("MAX_REQUEST_BYTES",Long::parseLong,16L*1024*1024);
        if(limit<1) throw new IllegalArgumentException("Invalid MAX_REQUEST_BYTES: "+limit);
        return limit;
    }
    private static String contentType(HttpServletRequest request) {
        return request.getContentType()==null ? "" : request.getContentType().split(";",2)[0].trim().toLowerCase(Locale.ROOT);
    }
    private static String singleParameter(HttpServletRequest request,String key) {
        String[] values=request.getParameterValues(key);
        if(values!=null && values.length!=1) throw new GraphHttpException(400,"Repeated parameter: "+key);
        return values==null ? null : values[0];
    }
    private static List<String> parameters(HttpServletRequest request,String key) {
        String[] values=request.getParameterValues(key); return values==null ? List.of() : Arrays.asList(values);
    }
    /**
     * Fuseki's choice of response format for query results: the best match for the Accept header from {@code offer},
     * {@code fallback} when there is no Accept header or nothing in it is offered, and {@code ?output=},
     * {@code ?format=} or {@code ?results=} (short names expanded) overriding both.
     */
    static String chooseFormat(HttpServletRequest request,org.apache.jena.atlas.web.AcceptList offer,String fallback,Map<String,String> shortNames) {
        String chosen=fallback;
        String accept=request.getHeader("Accept");
        if(accept!=null) {
            var match=org.apache.jena.atlas.web.AcceptList.match(new org.apache.jena.atlas.web.AcceptList(accept),offer);
            if(match!=null) chosen=match.getContentTypeStr();
        }
        for(String name:List.of("output","format","results")) {
            String value=request.getParameter(name);
            if(value!=null && !value.isBlank()) return shortNames.getOrDefault(value.trim().toLowerCase(Locale.ROOT),value.trim());
        }
        return chosen;
    }
    public static String negotiate(HttpServletRequest request,List<String> formats) {
        String accept=request.getHeader("Accept"); if(accept==null || accept.isBlank()) return formats.getFirst();
        record Choice(String range,double quality,int specificity) {}
        List<Choice> choices=new ArrayList<>();
        for(String part:accept.split(",")) {
            String[] pieces=part.trim().split(";"); double quality=1;
            for(int i=1;i<pieces.length;i++) if(pieces[i].trim().startsWith("q=")) {
                try { quality=Double.parseDouble(pieces[i].trim().substring(2)); }
                catch(NumberFormatException e) { throw new GraphHttpException(400,"Invalid Accept quality"); }
            }
            String range=pieces[0].toLowerCase(Locale.ROOT); int specificity=range.equals("*/*") ? 0 : range.endsWith("/*") ? 1 : 2;
            choices.add(new Choice(range,quality,specificity));
        }
        String best=null; double bestQuality=0;
        for(String format:formats) {
            Choice selected=null;
            for(Choice choice:choices) {
                boolean matches=choice.range.equals(format) || choice.range.equals("*/*") || choice.range.equals(format.substring(0,format.indexOf('/'))+"/*");
                if(matches && (selected==null || choice.specificity>selected.specificity)) selected=choice;
            }
            if(selected!=null && selected.quality>bestQuality) { best=format; bestQuality=selected.quality; }
        }
        if(best==null) throw new GraphHttpException(406,"No acceptable response format");
        return best;
    }
}
