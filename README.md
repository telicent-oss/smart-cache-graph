# smart-cache-graph

A Smart Cache for the RDF Dataset of the knowledge channel.

SCG (Smart Cache Graph) provides [SPARQL](https://www.w3.org/TR/sparql-overview/) access using the [SPARQL
protocol](https://www.w3.org/TR/sparql-protocol/) and [SPARQL Graph Store
Protocol](https://www.w3.org/TR/sparql-graph-store-protocol/) to RDF data with [ABAC data
security](https://github.com/Telicent-oss/rdf-abac/blob/main/docs/abac.md).

It is a container that consists of:

- [Apache Jena Fuseki](https://jena.apache.org/documentation/fuseki2/fuseki-main.html) server
- [Fuseki-Kafka bridge](https://github.com/telicent-oss/jena-fuseki-kafka)
    - Please refer to the `README.md` in that repository if you require additional Kafka configuration e.g. for
      Kafka Authentication.
- JSON Web Token (JWT) based [authentication](#jwks_url)
- Telicent RDF ABAC data security
- Telicent [Authorization policies](#authorization-policies)
- Telicent [GraphQL](https://github.com/telicent-oss/graphql-jena) extensions

## Example configuration

Smart Cache Graph is configured using a Fuseki configuration file
([documentation](docs/configuration-smart-cache-graph.md)). There is an [example config.ttl](docs/config.ttl) file.

You can find further example configurations later under [Try It Out](#try-it-out).

## Debug / Performance Image Builds

Several variant Dockerfiles are provided and can be selected via the `DOCKERFILE` environment variable.

Examples:

```bash
DOCKERFILE=Dockerfile.debug \
docker build \
  -f scg-docker/Dockerfile \
  -t telicent/smart-cache-graph:debug .
```

```bash
DOCKERFILE=Dockerfile.perf \
docker build \
  -f scg-docker/Dockerfile \
  -t telicent/smart-cache-graph:perf .
```

Use `debug` when you want richer live inspection tools inside the container.
Use `perf` when you want profiling tools in addition to the debug utilities.

The container image now also defaults `MALLOC_ARENA_MAX=2`. This is a
runtime-level `glibc` allocator mitigation that reduced native anonymous memory
growth in the Pi lab runs without hurting observed graph throughput. Override
it at deployment time if you need to compare other values.

For CI-built diagnostic variants, use the manual GitHub Actions workflow
`SC Graph Runtime Variant Build`. It publishes:

- `telicent/smart-cache-graph:<version>-DEBUG` built from `telicent/telicent-java21-debug`
- `telicent/smart-cache-graph:<version>-PERF` built from `telicent/telicent-java21-perf`

## API Specifications

- [Graph API](graph-api.yaml)
- [Compaction API](docs/compaction-api.yaml)
- [Backups API](docs/backups-api.yaml)
- [Labels API](docs/labels-api.yaml)
- [Access API](docs/access-api.yaml)

## System Configuration

The following environment variables can be used to control Smart Cache Graph:

### `USER_ATTRIBUTES_URL`

This is the network location of [user attribute server](https://github.com/telicent-oss/telicent-access) which also
includes the hierarchies' management.

The URL value is a template including `{user}`. Example: `http://some-host/users/lookup/{user}`

### `JWKS_URL`

This specifies the JSON Web Key Set (JWKS) URL to use to obtain the public keys for verifying JSON Web Tokens (JWTs).
The value "disabled" turns off token verification.

### `USERINFO_URL`

From `0.91.0` onwards configured the User Info lookup URL that is used to exchange the authenticated JWT for a User Info
response, this is used to help enforce Telicent Authorization policies.  If authentication is [disabled](#jwks_url) then
this has no effect.

This should be set to the `/userinfo`, or equivalent endpoint, of your OAuth 2/OIDC compatible Identity Provider which
is issuing the JWTs used to authenticate users to Smart Cache Graph.

### `FEATURE_FLAG_AUTHZ`

From `0.91.0` onwards if set to `false` then disables the Telicent Authorization policy features.  Note that this form
of Authorization only applies if authentication is [enabled](#jwks_url).

#### Authorization Policies

Since `0.91.0` the Telicent Authorization policy feature enforces that authenticated users require specific roles and
permissions in order to access different endpoints provided by the server.  With this being determined from both the
information in the authenticated JWT and by the [User Info](#userinfo_url) obtained from the configured `/userinfo`
endpoint of the OAuth 2/OIDC compliant identity provider.

All endpoints require either the `USER` or `ADMIN_SYSTEM` roles, and additionally require specific permissions depending
on the endpoint.

For each dataset configured via the Fuseki configuration file all configured endpoints will have authorization policy
dynamically defined for them:

- If the endpoint has a known Fuseki `Operation` registered for it then permissions are `api.<dataset>.read` for
  read-only operations, or `api.<dataset>.read` and `api.<dataset>.write` for read/write operations.
- The catch all `/<dataset>` endpoint requires both `api.<dataset>.read` and `api.<dataset>.write` permissions since
  with that endpoint the request is dynamically dispatched to the appropriate endpoint based upon the request method and
  body.
- If the operation is unknown no specific policy is applied, internally this causes these endpoints to default to the
  `DENY_ALL` policy.

Please refer to the `SCG_AuthPolicy` class for what Fuseki `Operation`s are considered read-only, versus read/write.

For other endpoints provided by the various Telicent modules added to Fuseki the endpoints the following policies apply:

| Endpoint               | Roles Required | Permissions Required                                |
|------------------------|----------------|-----------------------------------------------------|
| `/$/backups/create`    | `ADMIN_SYSTEM` | `backup.write`                                      |
| `/$/backups/delete`    | `ADMIN_SYSTEM` | `backup.delete`                                     |
| `/$/backups/restore`   | `ADMIN_SYSTEM` | `backup.restore`                                    |
| `/$/backups/*`         | `ADMIN_SYSTEM` | `backup.read`                                       |
| `/$/compactall`        | `ADMIN_SYSTEM` | `api.<dataset>.compact` for all configured datasets |
| `/$/compact/<dataset>` | `ADMIN_SYSTEM` | `api.<dataset>.compact`                             |
| `/$/labels/<dataset>`  | `ADMIN_SYSTEM` | `api.<dataset>.read`                                |
| `/<dataset>/access/*`  | `USER`         | `api.<dataset>.read`                                |

`/<dataset>/access/*` covers the `query`, `triples` and `labels` access endpoints.

If your Identity Provider is not able to manage roles and permissions information in a way compatible with Smart Cache
Graph then you can disable this via the aforementioned [`FEATURE_FLAG_AUTHZ`](#feature_flag_authz) environment variable.
If you disable this you may wish to limit access to these endpoints via other mechanisms available in your deployment
environment, e.g. service mesh policy, proxy server rules etc.

### `ROUTE_TO_NAMED_GRAPHS`

When set to `true` the Smart Cache Graph Kafka sink routes each incoming event into a named graph whose URI is the
`Distribution-ID` header from the event. All event data is written into the corresponding named graph; the default graph
is left empty. Events that lack a `Distribution-ID` header are rejected. When unset, or set to `false`, events are
applied to the dataset as authored, and the `Distribution-ID` header is ignored.

This is the prerequisite for distribution lifecycle filtering described below.

### `DISTRIBUTION_LIFECYCLE_ENABLED`

When set to `true` (and [`ROUTE_TO_NAMED_GRAPHS`](#route_to_named_graphs) is also `true`) the distribution lifecycle
tracker is started. The tracker consumes the distribution lifecycle Kafka topic, maintains the Hibernate state store described
below and acts on delete events by deleting the corresponding named graph and its labels. When unset, or set to `false`,
no tracker is started.

When Kafka ingestion and lifecycle tracking are enabled, Kafka connectors start only after the lifecycle tracker
has completed its startup checks and caught up. The ingest filter then reads the tracker's shared state store.
HTTP starts first and readiness remains false until lifecycle state is usable; connectors are then started from the
Kafka module's `serverAfterStarting` step, so `FusekiServer.start()` returns once ingest has started. There is no
additional startup deadline for slow catch-up, the wait never holds a graph transaction, and shutdown cancels it.
Tracker startup failures leave HTTP running, the service unready and ingestion stopped. Errors starting the connectors
themselves, such as duplicate consumer group IDs, stop the server and fail startup.

The Helm chart sets this for you when `graph.routeToNamedGraphs` is enabled — see the
[chart README](charts/graph/README.md).

### `DATABASE_NAME`

With the tracker enabled, Graph constructs Smart Cache Storage's existing
`HibernateDistributionLifecycleStateStore` using `DatabaseConfiguration` and `H2Configuration`.
Set `DATABASE_NAME` to a dedicated absolute H2 database base path and persist its parent directory.
The chart defaults `graph.distributionLifecycle.databaseName` to
`/fuseki/databases/distribution-lifecycle-hibernate`; H2 appends `.mv.db`.
If `DATABASE_NAME` is not set the tracker fails to start and Graph reports not ready.

There is no migration from the previous JSON state file. On the first start with a new database the tracker replays the
lifecycle topic from the beginning and only reports ready once it has caught up, so Kafka must retain the lifecycle
history needed for that rebuild.

### `DISTRIBUTION_LIFECYCLE_STATE_FILE`

Path to a JSON file that describes the lifecycle state of each known distribution. When set (and
[`ROUTE_TO_NAMED_GRAPHS`](#route_to_named_graphs) is also `true`) the server filters every ABAC-enabled dataset so that
only named graphs whose corresponding distribution is currently in the `Active` state are visible to queries.
Distributions in any other state (`Unregistered`, `Registered`, `Withdrawn`, `Deleted`, or any unrecognised value) are
hidden from query results regardless of the user's attributes.

When [`DISTRIBUTION_LIFECYCLE_ENABLED`](#distribution_lifecycle_enabled) is `true` the file is written by this
server's own lifecycle tracker. The tracker keeps its full state in the [`DATABASE_NAME`](#database_name) database, and
publishes only the current state of each distribution to this file: once it has caught up at startup, before reporting
ready, and then shortly after each lifecycle event, with bursts of events coalesced into a single write. When the
tracker is disabled the file can instead be maintained by another process.

The read side is decoupled from the write side: the file is re-read on demand whenever its content
changes, atomic update via a sibling `<file>.tmp` file is supported, and a `<file>.bak` is used as a fallback if the
primary file is unreadable. The expected JSON shape is:

```json
{
  "application": "my-scg-instance",
  "distributions": {
    "http://example/distribution/1": "Active",
    "http://example/distribution/2": "Withdrawn"
  }
}
```

If the file is missing, malformed, or refers to a different application (see
[`DISTRIBUTION_LIFECYCLE_APP_ID`](#distribution_lifecycle_app_id)), no graphs are exposed — the filter fails closed.

Has no effect when `ROUTE_TO_NAMED_GRAPHS` is not enabled; a warning will be logged at server startup in that case.

The Helm chart defaults it to `/fuseki/databases/distribution-lifecycle-state.json`, alongside the Kafka state files on
the datasets volume. Previous versions of Graph kept their full tracker state in this file, the tracker now overwrites
it with the smaller current-state format, so keep a copy of the old file if you may need to roll back.

### Distribution acceptance during Kafka ingest

With named-graph routing enabled, Kafka sinks use the shared `DistributionAcceptanceSink` when lifecycle tracking is
enabled or `DISTRIBUTION_LIFECYCLE_STATE_FILE` is configured. `Registered`, `Active` and `Withdrawn` distributions are
accepted. The first event for a `Deleted` distribution is rejected for dead-letter handling; subsequent events for that
distribution are discarded. Accepted events reset the rejection history.

SC-Graph uses the shared Smart Caches registration policy: unknown distributions and distributions explicitly marked
`Unregistered` are rejected by default, subject to the registration grace period. Accepting unregistered distributions
is an explicit opt-in:

- `DISTRIBUTION_REJECT_UNREGISTERED`: `true`; set to `false` to accept unregistered distributions without waiting.
- `DISTRIBUTION_UNREGISTERED_GRACE_PERIOD`: `PT30S`; applied once per unregistered distribution.
- `DISTRIBUTION_UNREGISTERED_GRACE_CHECK_INTERVAL`: `PT0.5S`; interval between registration checks.

By default, the first unregistered event waits for the grace period before it is rejected;
subsequent events for that distribution are discarded until registration is observed. This wait currently occurs
inside the Kafka connector's dataset write transaction, so it can stall other connectors, SPARQL updates and lifecycle
graph deletions. Moving acceptance checks ahead of transaction creation requires a separate Kafka connector change.
Both labelled datasets and datasets using the plain Fuseki sink receive the acceptance wrapper.

This changes SC-Graph's previous behaviour of accepting unknown distributions. Producers must register distributions
before ingest, or deployments must explicitly set `DISTRIBUTION_REJECT_UNREGISTERED=false` to accept unregistered data.

When the tracker is disabled, externally maintained state files remain supported through a read-only adapter that
reloads state on demand. Unavailable files, application mismatches and unrecognised state names reject ingest.
Missing distribution IDs are rejected by the acceptance wrapper. The labelled sink also requires them for named-graph
routing when lifecycle filtering is disabled.

### `DISTRIBUTION_LIFECYCLE_APP_ID`

Optional. The application identifier expected to appear in the `application` field of
[`DISTRIBUTION_LIFECYCLE_STATE_FILE`](#distribution_lifecycle_state_file). When set, a state file whose `application`
field does not match this value is rejected (and no graphs are exposed) — this prevents an SC-Graph instance from
accidentally consuming a lifecycle state file intended for a different application. When unset, the `application` field
in the state file is not checked.

### `DISTRIBUTION_LIFECYCLE_LISTENER_THREADS`

Optional. The number of threads used to dispatch distribution lifecycle events to listeners, defaulting to `4`. This
should be greater than `1`: deleting a distribution can take some time and with a single thread one slow deletion blocks
the listeners for subsequent events. Responding to non-deletion events is effectively a no-op, so there is no reason to
have them queued behind a deletion.

### `ENABLE_LABELS_QUERY`

Setting this to `true` will enable the security label query endpoint at `http://{hostname}/$/labels/{datasetName}`. The
application disables it when the variable is not set, but the Helm chart sets it to `true` by default
(`graph.enableLabelsQuery`, see the [chart README](charts/graph/README.md)), as do the development `scg-docker` run
scripts. The endpoint returns raw security labels without ABAC filtering, so it is an administrative endpoint
and callers must have the `ADMIN_SYSTEM` role (requests from other users get `403 Forbidden`). A warning is logged at startup
whenever it is enabled. Since that role can only be enforced with authentication on, the endpoint is **not served** if
`JWKS_URL` is `disabled` or `FEATURE_FLAG_AUTHZ` is `false`, and an error is logged at startup saying why. More information
about this endpoint can be found in the [API docs](docs/labels-api.yaml). Non-admin clients should use `http://{hostname}/{datasetName}/access/labels`, 
which returns only what the caller can see ([Access Queries](docs/access-queries.md#access-labels-endpoint)) and is always enabled.

The development `scg-docker` scripts turn authentication off, so they don't serve this endpoint unless `JWKS_URL` is set
to a key server: `latest-docker-run.sh` takes it from the environment, and `docker-run.sh` from `DOCKER_RUN_OPTS` (for
example `DOCKER_RUN_OPTS="-e JWKS_URL=..."`). Requests then need an administrator's token, as in the examples below. To
run a Docker container with the endpoint's test configuration:

```commandline
scg-docker/docker-run.sh --config config/config-labels-query-test.ttl
```

To populate this instance with sample security labelled data you can run:

```commandline
curl --location 'http://localhost:3030/securedDataset1/upload' --header 'Security-Label: !' --header 'Content-Type: application/trig' --data-binary '@scg-system/src/test/files/sample-data-labelled-1.trig'
curl --location 'http://localhost:3030/securedDataset2/upload' --header 'Security-Label: !' --header 'Content-Type: application/trig' --data-binary '@scg-system/src/test/files/sample-data-labelled-2.trig'
```

You can then query these endpoints for label data. The triples to look up may be supplied under either a `quads` or a
`triples` key (but not both), each optionally with a `graph`. For example, for `securedDataset1`:

```commandline
curl --location 'http://localhost:3030/$/labels/securedDataset1' \
--header 'Content-Type: application/json' \
--header 'Authorization: ••••••' \
--data '{
    "triples":[
        {
            "subject": "http://dbpedia.org/resource/London",
            "predicate": "http://dbpedia.org/ontology/country",
            "object": {
                "value": "http://dbpedia.org/resource/United_Kingdom"
            }
        }
    ]
}'
```

Which should return the following:

```json
{
    "results": [
        {
            "subject": "http://dbpedia.org/resource/London",
            "predicate": "http://dbpedia.org/ontology/country",
            "object": "http://dbpedia.org/resource/United_Kingdom",
            "labels": [
                "everyone"
            ]
        }
    ]
}
```

Or to query `securedDataset2`:

```commandline
curl --location 'http://localhost:3030/$/labels/securedDataset2' \
--header 'Content-Type: application/json' \
--header 'Authorization: ••••••' \
--data '{
    "triples":[
        {
            "subject": "http://dbpedia.org/resource/Birmingham",
            "predicate": "http://dbpedia.org/ontology/populationTotal",
            "object": {
                "value": 2919600,
                "dataType": "xsd:nonNegativeInteger"
            }
        }
    ]
}'
```

Which should return the following:

```json
{
    "results": [
        {
            "subject": "http://dbpedia.org/resource/Birmingham",
            "predicate": "http://dbpedia.org/ontology/populationTotal",
            "object": "\"2919600\"",
            "labels": [
                "census",
                "admin"
            ]
        }
    ]
}
```

### `JETTY_OUTPUT_BUFFER_SIZE`

Optional. The size, in bytes, of the Jetty buffer each HTTP response is written into before it is sent. When unset,
Fuseki's default of 5 MiB is used. Jetty only pools buffers of up to 64 KiB, so with the default every response
allocates a new 5 MiB direct buffer that is only freed by garbage collection. Once `-XX:MaxDirectMemorySize` is reached
the JVM forces a stop-the-world `System.gc()`, which under query load can leave Graph paused for a large share of the
time. See [Direct memory and the Jetty output buffer](docs/memory-improvements-june-2026.md#direct-memory-and-the-jetty-output-buffer).

`65536` (64 KiB) is recommended and is the Helm chart default (`java.jettyOutputBufferSize`). Any larger value is not
pooled. Responses larger than the buffer start streaming once it fills, so an error after that point can no longer
change the HTTP status code.

### `COMPACTION_RO`

Optional, default `true`. Enables RO Compaction (read-only compaction). Compactions requested via `/$/compact/<dataset>` or `/$/compactall` pause Kafka ingest into
the dataset and keep serving queries while the compacted copy is built; writes are rejected. During switching,
all new dataset requests receive HTTP `503` so they cannot block health checks. Set to `false` to require
exclusive access instead, which means a requested compaction is skipped whenever queries are running. The related
timeouts (`COMPACTION_INGEST_PAUSE_TIMEOUT`, `COMPACTION_WRITER_DRAIN_TIMEOUT`, `COMPACTION_SWITCH_TIMEOUT`), progress
logging and the free disk space check are described in [RO Compaction](docs/running-fuseki-tdb.md#ro-compaction).

## Build

Building Smart Cache Graph is a two-step process.

The java artifacts are built using the maven release plugin. When these are released, the docker container is
automatically built.

Check versions in `release-setup`.

### Build and release the smart cache graph maven artifacts

On branch `main`:

Edit and commit `release-setup` to set the correct versions.

```
source release-setup
```

This prints the dry-run command.  If you need to change this file, edit it, then simply source the file again.

Dry run:

```
mvn $MVN_ARGS -DdryRun=true release:clean release:prepare
```

and for real:

```
mvn $MVN_ARGS release:clean release:prepare
```

This updates the version number.  Our automated GitHub Actions pipelines handles publishing the release build to Maven
Central and Docker Hub.

After release, do `git pull` to sync local and remote git repositories.

To rebuild for update version for development:

```
mvn clean install
```

### About the Docker Container

The docker container is automatically built by github action on a release of the Smart Cache Graph jar artifacts.

In the docker container we have:

```
    /fuseki/logs/
    /fuseki/databases/
    /fuseki/config/
```

and configuration files go into host `mnt/config/`.

### Try it out! 

The provided script, [latest-docker-run.sh](scg-docker/latest-docker-run.sh), runs the latest published image of SCG in
a docker container, with the contents of the local [mnt/config](scg-docker/mnt/config) directory mounted into the newly
generated docker image for ease of use. Similarly, the [mnt/databases](scg-docker/mnt/databases) and
[mnt/logs](scg-docker/mnt/logs) are mounted for easier analysis.

#### Example configuration - *Default*

```bash
   scg-docker/latest-docker-run.sh
```
Passing no parameters means that it will default to (`"--mem /ds"`)

It specifies an in-memory dataset at "/ds" which replays the "RDF" topic on start-up. It assumes that Kafka must be up
and running, prior to launch.

The Fuseki server is available at `http://localhost:3030/ds`.

#### Example configuration - *ABAC*
```bash
   scg-docker/latest-docker-run.sh --config config/config-local-abac.ttl
```
This runs the server using the configuration file [config-abac-local.ttl](scg-docker/mnt/config/config-abac-local.ttl.
It specifies an in-memory dataset at `/ds` and that Attribute Based Access Control is enabled.

*Note:* See caveat below re: authentication.


#### Example configuration - *Kafka Replay* 

```bash
   scg-docker/latest-docker-run.sh --config config/config-replay-abac.ttl
```
As this suggests, this runs server using the configuration file `config/config-replay-abac.ttl` 
or [config-replay-abac.ttl](scg-docker/mnt/config/config-replay-abac.ttl) as it's known locally. 

It specifies an in-memory dataset at "/ds" which replays the "RDF" topic on start-up. It assumes that Kafka must be up
and running, prior to launch.

The Fuseki server is available at `http://localhost:3030/ds`.

#### More advanced testing - docker-run.sh & d-run
To run the local instance you can use other scripts. You will need `mvn` installed in order to build the code (as
described [above](#build)).

You can then run `docker-run.sh` to use the newly built images.
```bash
   scg-docker/docker-run.sh
```
It uses the same parameters as the latest-docker-run. sh script above.

Alternately, you can use the script `d-run` which will map the relevant config and database directories from the local
filesystem, pulling down the given image and running it directly (not in `-d` mode). It requires a number of environment
variables to be set as indicated in the script.   

It can be run with exactly the same configuration as latest-docker-run.sh except with no default configuration if
nothing is provided.

#### Open Telemetry

Open Telemetry for SCG will be enabled if any environment variables with `OTEL` in the name are present at runtime.  If
this is not the case then the Open Telemetry Agent is not attached to the JVM and no metrics/traces will be exported.
