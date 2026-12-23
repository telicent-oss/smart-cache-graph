# Smart Cache Graph

## 1.2.10 (Unreleased as yet)

- Security fix: users who share a username no longer affect each other's access. User attributes obtained from the Auth
  Server were held by username, which isn't unique, so simultaneous requests by such users could be answered with each
  other's attributes. They are now supplied on each request using the RDF-ABAC 4.2.8 API
- The Graph Helm chart now supplies an explicit Fuseki CORS configuration exposing `Retry-After` to browser clients.
- the security labels query endpoint (`/$/labels/{datasetName}`) now requires the `ADMIN_SYSTEM`
  role, in line with the compaction and backup endpoints. It returns raw security labels without ABAC filtering, so
  non-admin clients that previously called it will now receive `403 Forbidden` and should use
  `/{datasetName}/access/labels` instead, which only returns labels the caller can see
- A warning is logged at startup when `ENABLE_LABELS_QUERY` is enabled
- The security labels query endpoint is no longer served when authentication is disabled (`JWKS_URL=disabled`) or
  `FEATURE_FLAG_AUTHZ` is `false`, as then nothing stops anyone calling it. An error is logged at startup instead. The
  development `scg-docker` scripts disable authentication, so need `JWKS_URL` setting to use it
- Added `POST /$/explain/{datasetName}`, which tells an administrator why a user can't see an item. Disabled unless
  `ENABLE_EXPLAIN` is `true`, and needs the `ADMIN_SYSTEM` role and `api.{datasetName}.explain` permission. Set
  `EXPLAIN_USER_LOOKUP_URL` to look users up in the Auth Server (0.4.20 or later), see [Explain access](docs/explain-access.md)
  - Whether the user can query the dataset at all (their account, roles and permissions, and the dataset's required
    attributes) is reported separately from how much of each item is visible, and each item's `access` combines them
  - Responses say when they were worked out, what the attributes used are, and whether they are hypothetical
  - Audit records are written before and after answering, the latter with everything the answer was decided from
  - Not served unless authentication is on and authorization enforced, as nothing else stops anyone calling it
  - Users' attributes come from wherever the dataset's own queries get them: its own attribute store, or the Auth
    Server via the lookup URL. Attributes are never taken from anything held by username, so without the lookup URL,
    users of an Auth Server dataset can only be explained with supplied attributes
  - Data in the default graph isn't counted as visible when queries are routed to the named graphs, and users that a
    dataset's own attribute store doesn't know are reported as denied, as their queries are refused
  - Items with a label that can't be evaluated are reported with access `FAILED`, as the user's queries for them fail,
    rather than as partly visible
- Helm chart (0.2.5)
    - The internal Istio policy no longer allows Catalog API to call `/$/labels/catalog`, which it no longer uses.
      Catalog API keeps access to `/catalog/access/labels`


## 1.2.9
- Performance improvements by updating RDF ABAC to v4.2.5
  - Removed bloom filter from RocksDB for increased label store performance over 4M entries.  
  - Moved ABAC filtering within SPARQL index scans for massively increased performance across named graphs.  

## 1.2.8

- Kafka distribution acceptance:
    - With named-graph routing and lifecycle tracking (or an external lifecycle state file) enabled, ingest now uses
      the shared Distribution Acceptance Sink for both labelled datasets and plain Fuseki sinks
    - Unknown and `Unregistered` distributions are now rejected by default after a registration grace period
      (30 seconds by default). Producers must register distributions before ingest, or deployments must set
      `DISTRIBUTION_REJECT_UNREGISTERED=false` to retain the previous behaviour of accepting unregistered data
    - Configure the grace period with `DISTRIBUTION_UNREGISTERED_GRACE_PERIOD` and the interval between checks with
      `DISTRIBUTION_UNREGISTERED_GRACE_CHECK_INTERVAL`. The grace-period wait holds the dataset write transaction
      and can delay other writes and lifecycle graph deletions
    - The first event for a rejected unregistered or deleted distribution is sent for dead-letter handling;
      subsequent events are discarded until registration is observed or an event is accepted
    - Kafka connectors now wait for the lifecycle tracker to finish startup checks and catch up before ingest starts.
      HTTP remains available during catch-up, with readiness false; tracker startup failures leave ingestion stopped
      and the service unready
    - Externally maintained lifecycle state files are reloaded on demand when tracking is disabled; unavailable files,
      application mismatches and unrecognised state names reject ingest. See `README.md` for configuration details
- Backup and restore modules now run in registration order: Kafka, triple store, then security labels. This ensures
  the labels store is only replaced after the triple store restore succeeds
- Build improvements:
    - Apache Jena upgraded to 6.3.0, Smart Caches Core to 1.12.0 and RDF-ABAC to 4.2.3
    - Telicent Java 21 Base Image upgraded to 1.2.85 for both the graph and deletion worker
    - Spring Boot upgraded to 4.2.0 and Tomcat to 11.0.29 in the deletion worker, alongside other dependency updates
    - Added intermediate build numbers for the graph and deletion worker

## 1.2.7
- Build improvements:
  - improved liveness probes
  - removed excess Open Telemetry logging
  - correct read-only access for relevant POST endpoints
- Add ABAC filtering to labels endpoint
- A restore that is interrupted no longer leaves a dataset silently inconsistent as it now writes a marker in the
  dataset's own directory before it touches the first store, and removes it only on success, so a service that dies part
  way through leaves a record of what was being restored and how far it got. On startup a dataset with such a record is
  not served: its requests get HTTP 503 explaining that its data and its security labels may not match, rather than
  being brought up as though nothing had happened.
    - The state is reported by `GET /$/backups/jobs` and by the new `GET /$/backups/restore-state`, which unlike the
      async job records survives a restart.
    - Restoring the dataset successfully returns it to service and clears the record, and is the only thing that does.
      The reporting endpoints are read-only and need `backup.read`, as the other backup listing endpoints do.
    - A restore now stops at the first module whose failure abandons the restore's write transaction, instead of going
      on to replace the remaining stores with nothing protecting them. Replacing the files of the security labels store
      is not something that can be undone, so this previously meant a corrupt triple store backup could leave a dataset
      with its original data and its labels replaced, without the service ever dying.
    - A module that begins changing a store and never reports that it finished now withholds the dataset as well. Such
      a store is neither in its old state nor its new one, so the dataset's data may be described by labels that do not
      belong to it; it used to be recorded as a plain failure and served. `FAILED` now means the restore is known to
      have changed nothing, and the restore state reports `unfinished-modules` when it is not.

## 1.2.6
- Bumped Jena Kafka to v3.4.4
- Bug fixes:
  - Fix restore crash
  - Correctly acquire kafka connectors for backup/restore

## 1.2.5
- Bumped RDF ABAC v3.2.1 & GraphQL Jena v0.12.4

## 1.2.4

- New container memory and disk I/O metrics, read from Graph's own cgroup (v2, or v1 as a fallback) and exported through
  OpenTelemetry: disk bytes read and written, page cache, dirty and writeback pages, the JVM's anonymous memory, the
  memory limit and usage, major faults and page cache refaults. The telemetry dashboard has a new **Container Memory &
  Disk I/O** row. TDB2 relies on the page cache, which counts towards the container's memory limit, and during a
  compaction a squeezed page cache shows up as disk writes many times the size of the compacted copy. See
  `docs/opentelemetry.md`.

## 1.2.3 
- RO Compaction: compactions requested via `/$/compact/<dataset>` and `/$/compactall` now keep the dataset
  available for queries while it is compacted, rather than only succeeding when the server is idle:
    - Kafka ingest into the dataset is paused, other writes are drained and then rejected with HTTP 503, and queries
      continue to be served while the compacted copy is built
    - During switching, new dataset requests receive HTTP 503, with `Retry-After: 1`, before starting a transaction.
      Already accepted requests drain before the exclusive lock is taken, preventing queued queries from starving health
      checks
    - Uses its own compaction rather than Jena's `DatabaseMgr.compact`, whose switch-over waits forever if a query spans
      it (apache/jena#3488). Accepted requests and in-flight transactions are given `COMPACTION_SWITCH_TIMEOUT` (default 1 minute) to finish,
      otherwise the compaction is abandoned, leaving the database unchanged
    - Compaction is skipped with the new `SKIPPED_INSUFFICIENT_DISK_SPACE` outcome if there isn't room for the
      compacted copy. Its size is estimated from the growth in TDB2's append-only node data since the last compaction or,
      if there's no usable previous compaction (e.g. only the one at startup of an empty store), as 20 bytes per byte of
      node data (`COMPACTION_NODE_DATA_RATIO`). It never falls back to the full current size while the node data size
      is known, which would refuse to compact heavily bloated stores
    - Running compactions log their progress and warn if they stall
    - Distribution graph deletions wait for an RO Compaction to finish
    - Set `COMPACTION_RO=false` for the previous behaviour; see `docs/running-fuseki-tdb.md` for the other settings
- Kafka ingest is now paused correctly for compaction and restore when the connector is configured against one of the
  dataset's endpoints (e.g. `fk:fusekiServiceName "/knowledge/upload"`), not only the dataset itself. Previously the
  pause silently did nothing in that case
- Build improvements:
    - Smart Caches Core upgraded to 1.8.0 and Fuseki Kafka to 3.4.2: pausing Kafka ingest (for RO Compaction or a
      restore) no longer drops the Kafka consumer from its consumer group when the pause lasts longer than
      `max.poll.interval.ms` (5 minutes by default)
- Helm chart (0.2.3)
    - The labels query endpoint (`/$/labels/<dataset>`) is now disabled by default, matching the application default.
    - Deployments that rely on this endpoint must set `graph.enableLabelsQuery: true`. 
    - The endpoint exposes security labels, so enable it only when access is appropriately restricted.

## 1.2.2

- Compaction fixes:
    - A compaction request made while another compaction, backup or restore of the same dataset is running now returns
      `SKIPPED_MAINTENANCE_IN_PROGRESS` rather than failing with HTTP 500 (`Invalid filename for matching:
      Data-NNNN-tmp`), and no longer logs that the running compaction "appears to have been interrupted"
    - Fixed the dataset being left in exclusive mode (blocking all further writes) when a compaction was skipped
      because another maintenance operation had started
- Added `JETTY_OUTPUT_BUFFER_SIZE` to override Fuseki's 5 MiB Jetty response output buffer. Buffers that large are never
  pooled, so every response allocates a new 5 MiB direct buffer, which drives native memory growth and
  `System.gc()` full collections once `-XX:MaxDirectMemorySize` is reached. Unset by default (no change)

## 1.2.1

- Labels API improvements:
    - The `/$/labels/{datasetName}` endpoint now supports named graphs. Each lookup can take an optional `graph` (or
      `*` for all graphs); if it is omitted, the default graph is used
    - Lookups can be sent under either a `quads` or a `triples` key, but not both
    - Results for named graphs include a `graph` field
- Build improvements:
    - Telicent Java 21 Base Image upgraded to 1.2.69
    - Reduced warnings and noise in the build and test logs

## 1.2.0

- Fixed bugs in how distribution lifecycle readiness was determined that could cause valid configuration to be treated
  as unhealthy and result in the state never becoming ready
- Picked up various distribution lifecycle harderning bug fixes from Smart Caches Core libraries
- CQRS endpoint now requires (and validates) a `Distribution-Id` header on incoming HTTP requests when the Distribution
  Lifecycle feature is enabled
- Build improvements:
    - Smart Caches Core upgraded to 1.7.0
    - Pinned some dependencies that arrive transitively to prevent dependency version mismatches/conflicts
    - Fixed Maven configuration issue that was causing not all tests to run in some build environments

## 1.1.12

- Labels backup, restore and compaction now use generic storage capabilities exposed for the dataset by the Data
  Security Plugin. SC-Graph owns JSON status/error reporting and compaction handling.
- Removed legacy RocksDB label store mocks. Coordinated with related library releases.
- Updated Fuseki Kafka to pick up further harderning against DLQ failure edge cases
- Build improvements:
    - Fuseki Kafka upgraded to 3.4.0
    - RDF-ABAC upgraded to 4.0.0
    - Smart Caches Core upgraded to 1.6.1

## 1.1.11

- Kafka Connector improvements:
    - Upgraded Fuseki Kafka to 3.3.2 which futher improves debug logging in the event of DLQ send failures
- Deletion Worker improvements:
    - Presented JWT is more strictly validated
- Build improvements:
    - BouncyCastle upgraded to 1.86
    - Fuseki Kafka upgraded to 3.3.2
    - Kotlin upgraded to 2.4.20
    - Various build and test dependencies updated to latest available

## 1.1.10

- Build improvements:
    - Addressed/suppressed outstanding SonarQube quality issues
    - Fuseki kafka upgraded to 3.3.1
    - GraphQL Jena upgraded to 0.12.3
    - LZ4 Java upgraded to 1.11.3
    - OpenTelemetry upgraded to 1.66.0

## 1.1.9

- The `/$/ready` readiness probe is now a general service health check rather than reporting only Distribution
  Lifecycle status.  It now also reports the service as unhealthy (`503 Service Unavailable`) if any Kafka polling
  threads have failed, and the response `config` additionally reports the launched, running and failed Kafka poll
  thread counts and whether authentication is enabled.
- User info lookups are now cached, reducing the load placed on the user info service.  Caching is enabled by default
  (10,000 entries, 60 seconds) and is configurable via `USERINFO_CACHE_SIZE` and `USERINFO_CACHE_DURATION` (an
  ISO-8601 duration, e.g. `PT60S`); setting `USERINFO_CACHE_SIZE` to `0` disables it.
- Build improvements:
    - Upgrades Smart Caches Core to 1.4.0, which now takes care of periodically flushing Distribution Lifecycle state,
      so the graph no longer configures the flush frequency itself
    - Upgrades Fuseki Kafka to 3.3.0, which provides the Kafka poll thread counters used by the readiness probe
    - Upgrades Jetty to 12.1.13 and SLF4J to 2.0.19
    - Telicent Java 21 Base Image upgraded to 1.2.63 for the graph
    - Maven Compiler and Surefire plugins upgraded to 3.16.0 and 3.6.0 respectively
    - Additional test coverage for malformed Distribution Lifecycle events (dead-lettered without stalling the
      tracker or the graph's readiness) and for backup restore

## 1.1.8

- Fixed distributions that are not `Active` remaining queryable through a query that names their graph explicitly,
  e.g. `ASK { GRAPH <distribution-uri> { ?s ?p ?o } }`.  
- Build improvements:
    - Upgrades Smart Caches Core to 1.3.2, which carries the distribution lifecycle query filter fix

## 1.1.7

- The Distribution Lifecycle tracker now flushes its persisted state on a timer (every 20 seconds) where the state
  store requires it.  Previously a burst of lifecycle actions could be acknowledged without the resulting lifecycle
  state or consumer offsets ever being persisted, so the state was lost on restart.
- Build improvements:
    - Telicent Java 21 Base Image upgraded to 1.2.60 for both the graph and the deletion worker
    - Jackson upgraded to 2.22.2
    - Spring Boot upgraded to 4.1.1 in the deletion worker
    - The deletion worker is now analysed as its own SonarQube project rather than sharing the graph's
    - Numerous SonarQube code quality issues addressed, plus additional test coverage for backup job management and
      backup utilities

## 1.1.6

- Restoring a backup no longer fails on a dataset whose Kafka topic is caught up.  Such restores previously aborted
  with `Timed out ... waiting for Kafka projectors ... to reach a safe pause point`, because a projector that had been
  idle for a while never observed the pause request.
- Label expressions in labels query responses (`/$/labels/{dataset}`) are now returned in infix form
  (`admin && census`) rather than prefix form (`(&& admin census)`).
- Build improvements:
    - Upgrades Fuseki Kafka to 3.2.0
    - Upgrades Smart Caches Core to 1.2.2, which also moves the transitive `rdf-abac-core` from 3.1.5 to 3.1.6

## 1.1.5

- Build improvements:
    - Upgrades Logback to 1.6.3
    - Upgrades Telicent Java 21 Base Image to 1.2.59

## 1.1.4

- Build improvements:
  - Release workflows now publish SonarQube code health (SAST) reports for both the graph and the deletion worker
  - Authorisation policy updated for /version-info endpoint 
  
## 1.1.3
- Build improvements: 
  - Fixes encrypted backups not being recognised.

## 1.1.2

- Upgrades dependencies to pick up a fix for a bug that was causing label stores to be closed prematurely preventing
  data access operations from succeeding
- Build improvements:
    - Fuseki Kafka upgraded to 3.1.1
    - Jetty upgraded to 12.1.12
    - Logback upgraded to 1.6.2
    - LZ4 Java upgraded to 1.11.2
    - OpenTelemetry upgraded to 1.65.0
    - RDF-ABAC upgraded to 3.1.6
    - Smart Caches Core upgraded to 1.2.1
    - Various build and test dependencies upgraded to latest available

## 1.1.1

- Fix dependency scope issue that was preventing the RDF-ABAC security plugin from loading

## 1.1.0

- Data security is now supplied through the Smart Caches Core `DataSecurityPlugin` API rather than depending on
  RDF-ABAC directly.  ABAC remains the default and is provided by the `data-security-plugin-rdf-abac` implementation.
- New `scg-deletion-worker` service that lets system administrators delete a Distribution.  It consumes the Kafka
  topic and emits delete patches for every event belonging to the given `Distribution-ID`, and ships with its own
  Helm chart and build/promotion workflows.
- New `/$/ready` readiness endpoint that reports Distribution Lifecycle status, and is now used as the readiness
  probe for the graph StatefulSet.
- Events for unregistered Distributions are now rejected and ignored when routing Kafka events into named graphs.
- Deleting a distributed graph now also deletes the labels associated with it.
- Build improvements:
  - Smart Caches Core upgraded to 1.0.5
  - Apache Jena upgraded to 6.2.0
  - Jackson upgraded to 2.22.1
  - Jetty upgraded to 12.1.11
  - JWT Servlet Auth upgraded to 4.1.4
  - Logback upgraded to 1.6.1
  - OpenTelemetry SDK upgraded to 1.64.0
  - Bouncy Castle upgraded to 1.85
  - Kotlin upgraded to 2.4.10
  - JUnit upgraded to 6.1.2
  - Spring Boot upgraded to 4.1.0 and Tomcat Embed to 11.0.24 in the deletion worker
  - Removed expired dependency exclusions

## 1.0.10
- Build improvements:
  - Reduced release size payloads
  - Improved documentation re: Memory
  - Deleted distribution handling
  - Dependency updates including Smart Caches Core upgraded to 1.0.1

## 1.0.9

- Build improvements:
  - Improved default JVM memory options
  - Improved metrics
  - Shared kafka config use

## 1.0.8
## 1.0.7
## 1.0.6
Performance improvements focused on memory usage and Rocks DB from dependencies.

## 1.0.5
## 1.0.4
This is a maintenance release due to changes to the underlying CI/CD pipeline.

## 1.0.3

- Build improvements:
  - improved error response on failed backup creation
  - pause kafka processing during restoration.

## 1.0.2

- Build improvements:
    - Apache Jena upgraded to 6.1.0
    - Fuseki Kafka upgraded to 3.0.2
    - GraphQL Jena upgraded to 0.12.2
    - Jackson upgraded to 2.21.3
    - JWT Servlet Auth upgraded to 4.1.0
    - Log4j2 upgraded to 2.26.0
    - OpenTelemetry SDK upgraded to 1.62.0
    - RDF-ABAC upgraded to 3.1.1
    - SLF4J upgraded to 2.0.18
    - Smart Caches Core upgraded to 0.38.0

## 1.0.1

This is a maintenance release to force Docker images to be republished as the 1.0.0 release did not publish images
as it failed at the Maven Central publishing step due to a Maven Central outage

- Build improvements
    - Changed Maven Central publishing plugin to waitUntil validated since waitUntil published can take longer than
      our configured waitMaxTime

### 1.0.0

- Upgraded to RDF-ABAC 3.1.0 which enables a number of new features:
    - When a suitable `LabelsStore` is configured it is now possible to label and query quads across many named graphs.
      The same triple in different named graphs (which are different quads) can now have different labels, and thus
      visibility to queries.  This enables better partitioning of data while still retaining the strong data access
      controls that RDF-ABAC enables.
    - Note that enabling this functionality requires opt-in in order to preserve backwards compatibility with previous
      configurations out of the box.  See [README](README.md) and [Configuration
      Docs](docs/configuration-smart-cache-graph.md) for more information.
- New opt-in functionality to route Kafka events into named graphs based on their `Distribution-ID` header.  This can be
  enabled by setting the `ROUTE_TO_NAMED_GRAPHS` environment variable to `true`.  Intended for use in conjunction with
  the above changes around labelling quads to enable secure data partitioning.
- Admin improvements:
    - Improved listing existing backups
    - Backup, Restore and Compact operations on datasets can now optionally be carried out asynchronously when the new
      `async` parameter is set to `true` on those requests.  The server will respond with a `202 Accepted` and an
      initial status response, this includes a URL that can be polled to check job status.
- Build improvements:
    - Some logging output improved
    - Bouncy Castle upgraded to 1.84
    - Fuseki Kafka upgraded to 3.0.1
    - GraphQL Jena upgraded to 0.12.0
    - Jackson upgraded to 2.21.1
    - Jetty upgraded to 12.1.8
    - JWT Servlet Auth upgraded to 4.0.1
    - Log4j2 upgraded to 2.25.4
    - LZ4 Java upgraded to 1.11.0
    - OpenTelemetry upgraded to 1.61.0
    - RDF ABAC upgraded to 3.1.0
    - Smart Caches Core upgraded to 0.36.3
    - Telicent Base Java image upgraded to 1.2.44
    - Various build and test plugins upgraded to latest available

## 0.93.5
- Core improvements:
  - Avoid queries during compaction/restore/back-up
  - Updating Open Telemetry
  - Improving performance of underlying queries


## 0.93.4
- Build improvements
  - Addressing CVE-2026-1605

## 0.93.3

- Build improvements:
    - Fuseki Kafka upgraded to 3.0.0
    - GraphQL Jena upgraded to 0.11.0
    - All dependencies now aligned to Java 21 minimum and Apache Jena 6.x

## 0.93.2

- Build improvements:
    - RDF-ABAC upgraded to 2.0.0
    - JWT Servlet Auth upgraded to 4.0.0
    - LZ4 Java upgraded to 1.10.4
    - Smart Caches Core upgraded to 0.36.1
    - Various build and test plugins upgraded to latest available

## 0.93.1
- Server improvements:
  - Improved response from compact/compactall calls 
  - Consolidated logging approach 
- Build improvements:
  - Updated dependencies including Telicent Java Base

## 0.93.0
- Fixed a bug in CQRS endpoint where it did not interact correctly with ABAC datasets potentially allowing a user with
  write privileges to issue a crafted SPARQL update to modify data they could not normally see
- Improved access query JSON response format to better disambiguate URIs from Literals
- Build improvements:
    - Jackson upgraded to 2.21.0
    - JWT Servlet Auth upgraded to 3.0.0
    - Log4j upgraded to 2.25.2
    - Logback upgraded to 1.5.25
    - LZ4 Java upgraded to 1.10.2
    - Smart Caches Core upgraded to 0.33.0
    - Various build and test plugins upgraded to latest available
    - Added more JMH benchmarking

## 0.92.5

- Build improvements:
    - RDF-ABAC upgraded to 1.1.4
    - Smart Caches Core upgraded to 0.32.6

## 0.92.4

- Build improvements:
   - Fuseki Kafka upgraded to 2.3.2
   - LZ4 Java upgraded to 1.10.1
   - Smart Caches Core upgraded to 0.32.4

## 0.92.3

- Build improvements:
    - CVE-2025-12183:
        - Excluded vulnerable `lz4-java` library from `kafka-clients` dependencies
        - Added alternative fork of `lz4-java` library with fix
    - Bouncy Castle upgraded to 1.83
    - Fuseki Kafka upgraded to 2.3.1
    - Smart Caches Core upgraded to 0.32.3
    - Telicent base Java image upgraded to 1.2.34
    - Various build and test plugins upgraded to latest available

## 0.92.2

- Picked up bug fixes in Fuseki Kafka around handling corrupted state files that could cause a hang/OOM error on startup
- Fixed wrong SLF4J provider being present in the Container runtime classpath
- Build improvements:
    - Fuseki Kafka upgraded to 2.3.0

## 0.92.1

- Fixed a bug with Docker image selecting incorrect SLF4J provider leading to empty and unhelpful logs

## 0.92.0

- Fixed a bug with missing roles authorization policy for `/$/compact/<dataset>` endpoints
- Picked up a bug fix in Fuseki Kafka to use either batch size in bytes or number of events as primary batch commit
  triggers to avoid potential OOM that can occur if the connectors attempt to buffer too many large events in memory
  prior to applying them to the target dataset
- Picked up logging improvements in Fuseki Kafka, and underlying Smart Caches Core libraries, that should make Kafka
  related logging clearer to read when multiple Kafka connectors are active
- Picked up error handling improvements in JWT Servlet Auth that should give clearer error logging for some
  authentication failure scenarios
- Build improvements:
    - Fuseki Kafka upgraded to 2.2.0
    - JWT Servlet Auth upgraded to 2.0.2
    - Smart Caches Core upgraded to 0.32.1
    - Various build and test dependencies upgraded to latest available

## 0.91.2

- Picked up bug in RDF-ABAC - using preferred_username instead of preferred_name 
- Build improvements:
  - Dependency updates

## 0.91.1

- Picked up a bug fix for RDF-ABAC around the new Auth Server integration not loading from configuration files correctly
- Build improvements:
    - Apache Jena upgraded to 5.6.0
    - GraphQL Jena upgraded to 0.10.8
    - Logback upgraded to 1.5.20
    - RDF ABAC upgraded to 1.1.1
    - Smart Caches Core upgraded to 0.31.0
    - Telicent Base Java image upgraded to 1.2.26

## 0.91.0

- Added Telicent Authorization policy support into SCG when authentication is enabled
    - Authorization policy is dynamically generated for `/<dataset>/<endpoint>` endpoints based upon the registered 
      Fuseki `Operation`
    - Appropriate authorization policies for other endpoints, e.g. `/$/backup/*`, is hardcoded
- Build improvements:
    - BouncyCastle upgraded to 1.82
    - Fuseki Kafka upgraded to 2.1.1
    - GraphQL Jena upgraded to 0.10.7
    - JWT Servlet Auth upgraded to 2.0.1
    - Logback upgraded to 1.5.19
    - RDF ABAC upgraded to 1.1.0
    - Smart Caches Core upgraded to 0.30.1
    - Telicent Java base image upgraded to 1.2.25
    - Various build and test dependencies upgraded to latest available

## 0.90.2

- Picked up updated Fuseki Kafka Connector release that has improvements to event batching behaviour for high lag and
  low volume scenarios
- Build improvements:
    - Fuseki Kafka upgraded to 2.1.0
    - GraphQL Jena upgraded to 0.10.6
    - Jackson upgraded to 2.20.0
    - JWT Servlet Auth upgraded to 2.0.0
    - Log4j upgraded to 2.25.2
    - Smart Caches Core upgraded to 0.29.5
    - Various build and test dependencies upgraded to latest available

## 0.90.1

- Fixed a bug where some services that provided JSON responses could fail if the responses containing Unicode characters
  that required more than one byte to represent in UTF-8 could fail due to incorrectly declared `Content-Length` header
- Build improvements:
    - JWT Servlet Auth upgraded to 1.0.5
    - Smart Caches Core upgraded to 0.29.4
    - Telicent Base Java Image upgraded to 1.2.23
    - Various build and test dependencies upgraded to latest available

## 0.90.0

- **BREAKING** Upgraded Fuseki Kafka to 2.0.2
    - This contains many improvements, but also breaking changes to, the Kafka connector support
    - New `SmartCacheGraphSink` replaces `FKProcessor_SCG` and associated code paths
    - Please refer to Fuseki Kafka [release notes](https://github.com/telicent-oss/jena-fuseki-kafka/releases/tag/2.0.0)
      for more details
    - **BREAKING** State file format changed, legacy state files will be automatically upgraded provided [migration
      advice](#migrating-from-083x-releases) is followed.
- Compaction Improvements
    - We now track the size of the database after a compaction operation so that if asked to compact again, and size has
      not changed, we now avoid unnecessary compaction work
- Backup/Restore changes
    - Response to a restore operation now has an `offsets` object with all relevant offsets in place of a singular
      `offset` key.  This reflects the ability of Fuseki Kafka connectors to now operate upon multi-partition topics,
      and/or multiple topics.
    - Backup details now include human readable sizes and durations
- Build improvements:
    - Migrated to new Central Publishing Process
    - Apache Jena upgraded to 5.5.0
    - Fuseki Kafka upgraded to 2.0.2
    - Fuseki YAML Config upgraded to 2.0.1
    - GraphQL Jena upgraded to 0.10.5
    - Jackson upgraded to 2.19.2
    - JWT Servlet Auth upgraded to 1.0.4
    - Log4j upgraded to 2.25.1
    - RDF ABAC upgraded to 1.0.2
    - Smart Caches Core upgraded to 0.29.2

### Migrating from 0.83.x releases

For existing deployment some changes are recommended, and depending on existing configuration some manual intervention
may be needed.

1. If you have more than one Kafka connector defined in your configuration your **MUST** now specify the `fk:groupId`
   property to a unique value for each connector.
     - If you only had a single connector but you were using a `fk:stateFile` for persistent state you **MUST** now
       specify the `fk:groupId` property in order to upgrade your legacy state files to the new state file format
       succesfully.
2. Previously the `fk:fusekiServiceName` property permitted additional path components, e.g. `/dataset/upload`, in its
   value.  While still permitted this is considered deprecated and warnings will be issued about this.  This property
   should be changed to only contain the base dataset path e.g. `/dataset`
     - If your configuration used this then these values will also have been encoded as part of the data stored in your
       configured `fk:stateFile` files.  If you adjust your configuration then you **MUST** also adjust the
       corresponding state files.  This **SHOULD** be done while the service is not running.
     - Note that you **MAY** choose to leave the old configurations in place for now if you prefer but please be aware
       thay we do plan to remove support for deprecated configuration in future, and certainly by the 1.0.0 release.

## 0.83.16
- Build improvements:
  - CVE patches

## 0.83.15
- Build improvements:
  - Correct label query service per data-set
  - Add default restore functionality

## 0.83.14
- Build improvements:
  - Label Query Service error handling

## 0.83.13
- Build improvements:
  - dependency patches
  - consolidating backups into zip files
  - CVE fixes
  - update RDF ABAC v1.0.2
- Fixes:
  - fix next number logic for backups
  - correcting documentation/api mismatch

## 0.83.12
- Compress back-ups.
- Build improvements:
  - Addressing CVE-2025-48734
  
## 0.83.11
- Build improvements:
  - Apache Kafka upgraded to 3.9.1
  - GraphQL Jena upgraded to 0.10.2
  - Test dependencies upgraded to latest available 

## 0.83.10
- Build improvements:
  - GraphQL Jena (0.10.1)

## 0.83.9
- Build improvements:
  - GraphQL Jena (0.10.0)

## 0.83.8
- Addressing build issue

## 0.83.7
- Build improvements:
  - GraphQL Jena (0.9.3)
  - Telicent Base Java Image (1.2.11)
  
## 0.83.6
- New Triple Query endpoint
- Build improvements (Telicent Base Image v1.2.10)
- Build improvements (minimal dependency version updates)

## 0.83.5
- Build improvements (Telicent Base Image v1.2.5)

## 0.83.3 / 0.83.4
- Improved kafka dataset backup/restore.

## 0.83.2
- Improved process of kafka dataset names 

## 0.83.1
- Extend label querying functionality (for debug).

## 0.83.0
- Build improvements

## 0.82.19
- Improve blank node processing for upload, back-up & restore of n-quad format.

## 0.82.18
- Sanitise data set names for backup/restore functionality.

## 0.82.17
- Build improvements

## 0.82.16
- Build improvements

## 0.82.15
- Build improvements

## 0.82.14
- Improving resiliency of restore functionality.
- Build improvements
  - RDF ABAC upgrade to 0.73.1

## 0.82.13
- Adding backup / restore functionality.

## 0.82.8
- Updating GraphQL Jena and YAML Fuseki dependencies.

## 0.82.7
- Added safeguard against potential deadlocking during compaction.

## 0.82.6

- Fix a bug where extra Kafka configuration wasn't passed onto the Kafka Producer for CQRS endpoints preventing
  connection to Kafka servers that use security.
- Fuseki Kafka Connector upgraded to 1.5.1 which has some minor fixes around the additional Kafka configuration support.
- Build improvements:
    - RDF ABAC upgraded to 0.72.0
    - Removed explicit Protobuf dependency as transitive dependency via Jena is now an up to date version
    - Various test and build dependencies upgraded to latest available 

## 0.82.5

- Fuseki Kafka Connector upgraded to 1.5.0 which adds improved support for specifying additional Kafka configuration
  necessary to connect to Kafka clusters that use security.
- Apache Jena upgraded to 5.2.0
- Smart Caches Core upgraded to 0.24.0
- Various other dependencies upgraded to latest available


## 0.82.4

- Update Dockerfile to Rocks DB spawning issue by explicitly specifying C lib to use. 
- Build improvements:
  - Patching minor dependencies (as per dependabot).
  - Tidying up POM file, consolidating version approach with other repos.

## 0.82.2

- Add "compactall" endpoint

## 0.82.1

- Database compaction moved to happen potentially twice, but both after HTTP Server is up to avoid crash restart loops
  when time consuming compactions are needed

## 0.82.0

- Upgraded GraphQL implementation to pick up a fix for intermittent "Not in a Transaction" errors during GraphQL query
  execution
- Upgraded JWT Servlet Auth to reduce noise level of authentication exclusion warnings about health check paths i.e.
  `/$/ping`
- Fuseki Kafka Connections are started after the HTTP Server is up to avoid crash restart loops when signficantly behind
  the Kafka topic(s)
- Database compaction happens both before the server startup and after the Kafka Connector startup to maximise
  opportunities for compacting the databases
- Build improvements:
    - JWT Servlet Auth upgraded to 0.17.0
    - GraphQL Jena upgraded to 0.9.0
    - Protobuf upgraded to 4.28.2
    - Smart Caches Core upgraded to 0.23.0
    - Various build and test dependencies upgraded to latest available

## 0.81.8

- Build improvements:
  - Upgrading RDF ABAC to 0.71.9
  - Fixed typos in specification documentation
  - Exclude compact from authentication
  - Fixing logging

## 0.81.4

- Upgraded Fuseki Kafka implementation to further improve message batching strategy
- Upgraded GraphQL implementation to pick up Telicent Graph Schema enhancements
- Build improvements:
    - Fix issues with the Docker image not being correctly build for multi-platform architectures
    - RDF ABAC upgraded to 0.71.7
    - GraphQL upgraded to 0.8.2
    - JWT Servlet Auth upgraded to 0.16.0
    - Log4j upgraded to 2.24.0
    - Logback upgraded to 1.5.8
    - Smart Caches Core upgraded to 0.22.0

## 0.81.1

- Upgraded RDF-ABAC implementation to fix a bug that could cause data to fail to be ingested if it contained large 
  literals
- Upgraded Fuseki Kafka implementation to fix a bug that could cause data to be ingested in very small batches 
  when consumer is caught up with active producer
- Upgraded GraphQL implementation to fix a bug that could cause Nodes to not be returned if they only appeared as the
  objects of triples in the graph
- Build improvements:
    - Fuseki Kafka Connector upgraded to 1.3.4
    - RDF ABAC upgraded to 0.71.5
    - GraphQL upgraded to 0.8.1

## 0.81.0

- Upgraded GraphQL implementation so Telicent Graph schema now allows `limit` and `offset`
- Upgraded RDF-ABAC implementation to provide improved label lookup performance that provides for improved query
  performance
- Fixed a container packaging bug that led to class initialisation failures at runtime under certain configurations
- Build improvements:
    - Apache Jena upgraded to 5.1.0
    - Fuseki Kafka Connector upgraded to 1.3.3
    - GraphQL upgraded to 0.8.0
    - RDF ABAC upgraded to 0.71.4
    - Various build and test dependencies upgraded to latest available

## 0.80.1

First public open source release

Upgrades Telicent dependencies to current open source releases

## 0.80.0

JWT Authentication is now fully supported and tokens are strictly verified.

Improved no auth mode for developer usage.

## 0.70.0

No support for security labelling by wildcard patterns.

Allow any datasets to have a GraphQL service.

Depends on Apache Jena 5.0.0.

## 0.60.0

New in-memory label store.

An in-memory labels store is always used if there is no `authz:labels` property
of an ABAC dataset.

An ABAC dataset no longer needs `authz:labels :databaseLabels` and the
associated `:databaseLabels rdf:type ja:MemoryDataset .`. These cause a warning
and are ignored.
