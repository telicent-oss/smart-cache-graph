# Fuseki server migration

The default SC Graph entrypoint now uses Smart Caches Core HTTP infrastructure with Jena ARQ, TDB2 and RDF ABAC. The standalone prototype module has been removed. The migration stays on `feature/remove-fuseki-server`; no alternate server profile is needed.

## Companion repositories

| Repository | Local branch | Change |
| --- | --- | --- |
| smart-cache-graph | feature/remove-fuseki-server | Native server, protocol handlers, application services, packaging and adapted regressions |
| smart-caches-core | feature/remove-fuseki-server | Mount servlet APIs beside JAX-RS with shared filters/context; ephemeral ports; correct HTTP/1.1 fallback for h2c offers; neutral graph authorizer API |
| rdf-abac | feature/remove-fuseki-server | Dataset-specific graph authorizer; Core/Jena alignment; evict closed label-store handles so a later server can reopen persistent storage |

SC Search, graphql-jena and jena-fuseki-kafka have no source changes for this migration. GraphQL uses its existing Jena executor/schema directly. The Kafka RDF connector's source, projector, payload and offset-store classes remain in use; its Fuseki server module is replaced by application-owned ingestion integration.

The shared Core security API adds server-independent request and graph-authorizer methods. Legacy Fuseki request, module and operation hooks remain deprecated for source and binary compatibility, with their supporting dependencies retained until the next major release. Graph uses the new APIs and excludes Fuseki server libraries from its production dependencies. Historical fixture servers remain test-only dependencies in `scg-system`; `scg-server` tests independently assert that Fuseki and Jetty classes are absent from its runtime and that the real application can build on that classpath.

## Build order

Build and install the companion snapshots from their branches before building Graph:

```sh
cd /Users/paulgallagher/Code/smart-caches-core
mvn -pl data-security-parent/data-security-core,jaxrs-base-server -am install

cd /Users/paulgallagher/Code/rdf-abac
mvn -pl data-security-plugin-rdf-abac-registration -am install

cd /Users/paulgallagher/Code/smart-cache-graph
mvn clean verify
```

Graph currently references local Core `1.12.2-SNAPSHOT` and RDF ABAC `4.2.6-SNAPSHOT` companion artifacts. Coordinated published versions are needed before a clean external checkout can build without the companion source repositories. Nothing is published by these local branch changes.

## Runtime and deployment compatibility

The main class remains `io.telicent.core.MainSmartCacheGraph`, and the shaded executable remains `scg-server/target/scg-server-1.2.10-SNAPSHOT.jar`. Docker/Helm keep their entrypoint, port 3030, configuration files and volume paths. For a local in-memory instance:

```sh
JWKS_URL=disabled java -Dscg.disable.kafka=true -jar scg-server/target/scg-server-1.2.10-SNAPSHOT.jar --localhost --mem /ds
```

Normal deployments keep JWT verification enabled. The existing explicitly disabled JWT development mode also retains the legacy `Bearer user:<name>` identity format for secured development datasets; production JWT mode only accepts verified identities.

Turtle and YAML configuration retain the existing service/endpoint vocabulary. Explicit `fuseki:services` lists control which datasets are exposed. Server/service/endpoint Jena contexts remain effective, including SERVICE restrictions and configured query timeouts. YAML file references resolve relative to the YAML file. CORS defaults to Fuseki's settings: any origin with credentials, methods `GET,POST,DELETE,PUT,HEAD,OPTIONS,PATCH`, allowed headers `X-Requested-With,Content-Type,Accept,Origin,Last-Modified,Authorization`, Fuseki's exposed headers, preflight max age 1800 s, and preflights answered by the CORS filter rather than passed on to authentication. `--CORS=<properties>` remains supported and overrides individual settings.

The native handlers serve SPARQL query/update, CQRS updates, Graph Store/dataset export, RDF/multipart upload, RDF Patch, SHACL, configured GraphQL executors, labels/access queries, readiness, version, compaction and backups. SELECT/ASK negotiate as Fuseki did: JSON, CSV, TSV, XML, Thrift (SELECT only) and text, with `application/json` and `application/xml` treated as the JSON and XML results formats; no `Accept` header, or nothing acceptable, gives XML; `?output=`, `?format=` and `?results=` override the header and take Fuseki's short names. CONSTRUCT/DESCRIBE offer Fuseki's construct formats, including TriG and N-Quads, falling back to Turtle. SPARQL queries and updates, CQRS updates included, are parsed with ARQ syntax and Fuseki's base IRI `http://server/unset-base/`, so relative IRIs in requests without a `BASE` resolve as before rather than against the server's working directory. The SHACL service refuses shapes with `SERVICE` in SHACL-SPARQL queries with a 400 (Fuseki-based Graph refused them with a 500); `owl:imports` is accepted and not resolved, as before. Options that take a value accept either `--option value` or `--option=value`. `-Dscg.disable.kafka=true` and `SCG_DISABLE_KAFKA` both disable Kafka ingest. GraphQL is served over GET and POST and answers as graphql-jena's Fuseki module did: `Content-Type: application/graphql-response+json` whatever the `Accept` header, 400 when the result has errors and no data, 400 with a plain-text message for a GET without `query`, a POST whose `Content-Type` is present and not `application/json` (a missing one is read as JSON), or a body that isn't a valid GraphQL request. A JSON body without a `query` member gets 400 (Fuseki-based Graph answered 500). A successful SPARQL Update, plain or CQRS, returns 204, or for an HTML form post 200 with Fuseki's "Update succeeded" page. Graph store reads and graph/dataset responses negotiate supported RDF formats. Query transactions and authorizers stay open through response serialization. CQRS publishes a patch and aborts the local read-model transaction, retaining its security/distribution headers.

Upload endpoints accept POST only. Direct Graph Store reads use `fuseki:gsp-direct-r`: GET/HEAD resolve the full request URL as the named graph IRI, retain dataset authorization, and reject query strings and writes. Legacy `fuseki:serviceQuery`, `serviceUpdate`, Graph Store and upload declarations inherit service context in the same way as modern endpoint declarations.

Application services own ingestion, lifecycle startup, maintenance jobs and shutdown. Startup compaction runs twice, as on Fuseki-based Graph: once after HTTP starts and before Kafka ingest starts, and again once ingest has caught up (Kafka lag zero on two checks in a row, waiting up to `COMPACTION_CATCHUP_TIMEOUT`, default `PT2H`, after which the second pass is skipped). Kafka connectors start after HTTP is up in every mode. Both passes respect `DISABLE_INITIAL_COMPACTION`, and both use RO compaction like `/$/compactall` (reads are served and writes and ingest wait while the copy is built; requests get 503 only during the switch), unless `COMPACTION_RO=false`. A `Data-NNNN-tmp` directory left by a compaction that never finished (e.g. a killed pod) is deleted before the next compaction instead of blocking compaction for good. A restore is refused (`success: false`, nothing touched) while the dataset's Kafka connectors are not consuming, i.e. before ingest has started after the startup compaction and lifecycle catch-up, because their offsets could not be rewound to the backup's. The shutdown hook is registered before startup, so a SIGTERM during startup compaction or the lifecycle catch-up stops the services in order and startup goes no further. Shutdown has one budget, `SHUTDOWN_TIMEOUT` (milliseconds, default 25000, inside Kubernetes' default 30 s grace period): Kafka polling threads are cancelled and waited for (up to 10 s), HTTP drains (up to 10 s; requests still running after that leave the datasets unclosed, and new requests get 503), compaction, backup and restore jobs are waited for with what is left (a job already running is not interrupted; queued jobs that have not started are cancelled and reported as failed), then CQRS Kafka producers are closed last, within what is left (unsent updates are dropped with a warning if the broker doesn't answer in time). Anything that does not finish in time leaves the datasets it may write to unclosed - TDB2 and RocksDB recover an unclosed store on the next start, whereas closing one under a live writer is not safe - and is logged at ERROR. Ingest stops before its lifecycle store, which also stays open if a polling thread is still running. Existing restore markers, availability filtering and fail-closed distribution visibility remain in place.

`QUERY_TIMEOUT` supplies the default query timeout in milliseconds when an endpoint context does not specify one (default 120000, the same as the Helm chart's `arq:queryTimeout`). `MAX_THREADS` sets the HTTP worker pool size (default 64; Fuseki on Jetty allowed about 200). `/$/ready` (the chart's readiness and liveness probe) and `/$/ping` are answered on the network I/O threads rather than the worker pool, so they respond even when every worker is busy with slow queries and Kubernetes doesn't restart a pod that is merely busy; as before they need no authentication. They bypass servlet filters, so they apply the same CORS settings themselves (preflights and `OPTIONS` are answered as by the CORS filter) and carry no request-ID header. `MAX_REQUEST_BYTES` bounds raw/MIME/form request bodies (default 16777216; buffered bodies are capped at the JVM's maximum array size), including chunked forms, before application filters or dispatch parse form parameters. The shared server declines unsupported h2c upgrade offers and continues using HTTP/1.1; no HTTP/2 server handler is installed.

Differences from Fuseki-based Graph that clients may notice:

- Request paths must be in normal form: paths with `.` or `..` segments, empty segments (`//`), path parameters (`;`), backslashes or encoded `.`, `/`, `\`, `;` or NUL characters get 400 before authentication. No Graph endpoint uses them (graph names are query parameters).
- Only `/$/stats` itself is served without authentication (with `--stats`); anything under it needs a token like every other path.
- Request IDs are assigned before authentication, so 401 and 403 responses carry a `Request-ID` header. HTML form bodies are only read once a request is authenticated.
- `using-graph-uri` and `using-named-graph-uri` on SPARQL Update are not supported and give 400.
- The `/$/compact*` endpoints are registered even with `DISABLE_INITIAL_COMPACTION=true` (Fuseki-based Graph gave 404).
- A CQRS update while the distribution lifecycle tracker is not running gives 503 (Fuseki-based Graph: 400).
- A Kafka connector that fails to start (e.g. duplicate consumer groups) fails startup with a non-zero exit, as before.

`--metrics` exposes native request totals and `--stats` exposes native dataset request counts. Existing OpenTelemetry success/failure request gauges, TDB disk metrics and label/container metrics remain. Fuseki-specific internal counter names beyond the retained request gauges and Jetty buffer tuning are replaced by the native runtime; `JETTY_OUTPUT_BUFFER_SIZE` has no effect. `/fuseki` names in storage paths and RDF vocabulary are compatibility identifiers, not a running Fuseki server.

## Validation scope

The regression suites cover existing authentication/authorization variants, ABAC and distribution visibility, labelled ingestion, persistence, compaction/restore coordination, backups, labels/access APIs, GraphQL, SHACL, CORS, request IDs and metrics. Native protocol tests add multipart upload, dataset selection/export, rollback and configuration exposure/context checks. Docker-backed Kafka tests exercise CQRS, lifecycle failures and YAML ingestion. Production performance comparison and deployment rollback rehearsal remain release gates; this branch does not deploy anything.

## Local verification results

The Graph system regression run exercised 1,073 tests (five skipped), including Docker-backed Kafka tests. Six failures found in that run were corrected; the affected YAML, response-writing and native protocol suites were rerun successfully (114 tests). The current system reports contain no failures or errors. The production dependency guard also passed.

Server, Docker dependency assembly and benchmark packaging passed. The unchanged deletion worker initially needed uncached Spring Boot dependencies; its packaging passed after an online dependency download. A Java 21 smoke test of the final shaded server verified startup, ping, SPARQL update and query, and checked that the JAR contains no Fuseki or Jetty classes.

Core security (92 tests) and HTTP server (405 tests, four skipped) suites passed with their coverage gates. RDF ABAC plugin verification passed (180 tests, one skipped). The RDF ABAC core full run encountered sandbox restrictions on Mockito agent attachment; all affected classes and the persistent reopen regression passed when rerun with the required permissions (171 tests).

## Local Docker validation

The production Dockerfile was built and tested locally on Docker Desktop ARM64 using `telicent/telicent-java21:1.2.85`. The resulting image is `smart-cache-graph:local-remove-fuseki`.

Container smoke checks passed for readiness/version, SPARQL update/query, named Graph Store read/write, invalid-query errors, metrics, graceful shutdown, TDB2 volume persistence across restart, labelled uploads, distinct ABAC views and missing-identity denial. The production dependency directory was scanned for class entries and contains no Fuseki or Jetty server classes. The pure-Jena YAML configuration library retains its historical `fuseki-yaml-config` artifact name.

Remove the generated `scg-docker/target/dependency` directory, or use a clean build, when switching from an older Fuseki-based checkout: Maven dependency copying does not delete obsolete JARs. Build after installing the companion snapshots:

```sh
mvn -pl scg-docker -am clean package -DskipTests -Dmaven.javadoc.skip=true -Dgpg.skip=true
docker build -f scg-docker/Dockerfile --build-arg PROJECT_VERSION=1.2.10-SNAPSHOT -t smart-cache-graph:local-remove-fuseki .
docker run --rm -p 127.0.0.1:3030:3030 -e JWKS_URL=disabled -e 'JAVA_OPTIONS=-Xms128m -Xmx512m -Dscg.disable.kafka=true' smart-cache-graph:local-remove-fuseki --mem /ds --metrics --stats
```

These isolated container checks use explicit development authentication mode and disabled Kafka. Kafka-backed regression tests are covered separately by the system test suite. Startup compaction can return temporary dataset `503` responses after a persistent restart; wait for dataset availability before checking queries. Test containers and the temporary persistence volume were removed after verification; the local image remains available.

## Migration tickets

| Ticket | Scope | Branch result |
| --- | --- | --- |
| FSR 01 | Endpoint/configuration contracts | Existing regression fixtures adapted to the native server; native protocol coverage added |
| FSR 02 | Replace the production HTTP server | Default entrypoint uses Core; separate prototype removed; production dependency guard added |
| FSR 03 | Server-independent security | Graph authorizer API and RDF ABAC implementation; legacy Fuseki hooks deprecated and retained for compatibility; production server dependencies excluded |
| FSR 04 | Application and dataset lifecycle | Application-owned registry/services and explicit startup, readiness and shutdown |
| FSR 05 | Secured SPARQL and CQRS | Native handlers retain authorised views, transaction ownership, contexts and patch publication |
| FSR 06 | Remaining graph APIs | Graph Store/export, uploads, RDF Patch, SHACL, GraphQL, labels and access handlers |
| FSR 07 | Kafka integration | Application-owned connector wiring reuses the backend RDF projector and offset store |
| FSR 08 | Maintenance and recovery | Existing compaction/backup/restore logic uses native dataset handles; jobs drain within the shutdown budget, or their datasets are left unclosed |
| FSR 09 | Packaging and operations | Existing server JAR/container/chart entrypoint retained; native metrics/CORS/configuration wiring |
| FSR 10 | Release validation | Regression/Kafka/runtime checks are local; performance comparison and deployment rollback remain release gates |

Follow-up for the next major release: remove the deprecated Fuseki hooks from Core and the RDF ABAC plugin, their supporting dependencies and compatibility tests. Coordinate the change with external plugin authors. Standalone Fuseki integrations remain in RDF ABAC's separate Fuseki modules. Strict-registration grace waits retain the existing connector transaction placement; moving them before transaction creation requires a separate backend projector change in jena-fuseki-kafka.
