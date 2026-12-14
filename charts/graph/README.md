# Telicent Package for Graph

Telicent Graph enables efficient storage, retrieval, and querying of complex relationships, making it ideal for applications that require rapid access to interconnected datasets.

## Introduction

This chart bootstraps Telicent Graph deployment on a [Kubernetes](https://kubernetes.io) cluster using
the [Helm](https://helm.sh) package manager.

## Prerequisites

- Kubernetes 1.23+
- Helm 3.9+

## Installing the Chart

To install the chart with the release name `my-release`:

```console
helm install my-release ./charts/telicent-core/charts/graph
```

## Uninstalling the Chart

To uninstall/delete the `my-release` deployment:

```console
helm delete my-release
```

The command removes all the Kubernetes components associated with the chart and deletes the release.

## Automating README and schema generation

Run the `metadata-updater.sh` script from the root directory:
```bash
.dev/metadata-updater.sh
```

## Configuration and installation details

### Resource requests and limits

These are inside the `resources` value (check parameter table). Setting requests is essential for production workloads
and these should be adapted to your specific use case.

### Sidecars and Init Containers

If you have a need for additional containers to run within the same pod (e.g. an additional metrics or logging
exporter), you can do so via the `sidecars` config parameter.
Define your container according to the Kubernetes container spec.

```yaml
sidecars:
- name: your-image-name
  image: your-image
  imagePullPolicy: Always
  ports:
  - name: portname
    containerPort: 1234
```

Similarly, you can add extra init containers using the `initContainers` parameter.

```yaml
initContainers:
- name: your-image-name
  image: your-image
  imagePullPolicy: Always
  ports:
  - name: portname
    containerPort: 1234
```

### Setting Pod's affinity

This chart allows you to set your custom affinity using the `affinity` parameter.
Find more information about Pod's affinity in
the [kubernetes documentation](https://kubernetes.io/docs/concepts/configuration/assign-pod-node/#affinity-and-anti-affinity).

## Parameters

### Global Parameters

Contains global parameters; these parameters are mirrored within the Telicent core umbrella chart.
Note: Only global parameters used within this chart will be listed below.

| Name                                    | Description                                                                                                                                                                            | Value                                          |
| --------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ---------------------------------------------- |
| `global.imageRegistry`                  | Global image registry                                                                                                                                                                  | `""`                                           |
| `global.imagePullSecrets`               | Global registry secret names as an array                                                                                                                                               | `[]`                                           |
| `global.releaseNameTelicentPreview`     | Release name used during the Telicent Preview chart installation. Note: ensure the value is correct, otherwise there will be no access to data-catalog, user-portal & paperback-writer | `""`                                           |
| `global.enterprise`                     | Enable enterprise mode, adding additional features and configurations                                                                                                                  | `false`                                        |
| `global.appHostDomain`                  | Domain associated with Telicent application/ui services. This value cannot be changed after it is set                                                                                  | `""`                                           |
| `global.apiHostDomain`                  | Domain associated with Telicent Api services. This value cannot be changed after it is set                                                                                             | `""`                                           |
| `global.authHostDomain`                 | Domain associated with Telicent authentication services, including OIDC providers. This value cannot be changed after it is set                                                        | `""`                                           |
| `global.kafka.bootstrapServers`         | Comma separated list containing Kafka bootstrap servers                                                                                                                                | `kafka-bootstrap.kafka.svc.cluster.local:9092` |
| `global.kafka.existingConfigSecretName` | Name of an existing secret containing Kafka configuration (preferred over individual settings below for security)                                                                      | `""`                                           |
| `global.kafka.username`                 | Username for Kafka authentication                                                                                                                                                      | `your.kafka.username.here`                     |
| `global.kafka.password`                 | Password for Kafka authentication                                                                                                                                                      | `your.kafka.password.here`                     |
| `global.kafka.protocol`                 | Protocol used for Kafka communication                                                                                                                                                  | `SASL_SSL`                                     |
| `global.kafka.mechanism`                | SASL mechanism used for Kafka authentication                                                                                                                                           | `SCRAM-SHA-512`                                |
| `global.truststore.existingSecret`      | Name of an existing secret containing the truststore                                                                                                                                   | `""`                                           |
| `global.truststore.mountPath`           | The mount path for the truststore in the container                                                                                                                                     | `/app/config/truststore`                       |

### Application Parameters - Java

Contains Java configuration parameters to be used by the *Graph* application

| Name                         | Description                                                                                               | Value                                                                                                                                                                                                                                                               |
| ---------------------------- | --------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `java.jvmOptions`            | JVM options for the application                                                                           | `-XX:InitialRAMPercentage=20 -XX:MaxRAMPercentage=40 -XX:MinHeapFreeRatio=20 -XX:MaxHeapFreeRatio=40 -XX:-ShrinkHeapInSteps -XX:InitialCodeCacheSize=8m -XX:ReservedCodeCacheSize=64m -XX:MetaspaceSize=32m -XX:MaxMetaspaceSize=256m -XX:MaxDirectMemorySize=100m` |
| `java.mallocArenaMax`        | glibc malloc arena cap used to limit native memory fragmentation/retention                                | `2`                                                                                                                                                                                                                                                                 |
| `java.jettyOutputBufferSize` | Jetty response output buffer size in bytes (JETTY_OUTPUT_BUFFER_SIZE); empty keeps Fuseki's 5 MiB default | `65536`                                                                                                                                                                                                                                                             |

### Application Parameters - Graph

Contains configuration parameters that configure aspects of the *Graph* application behaviour.

| Name                                          | Description                                                                                                                                                                                                                                                                                                                                                                                    | Value                                                 |
| --------------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ----------------------------------------------------- |
| `graph.enableLabelsQuery`                     | Enable the labels query endpoint at `/$/labels/<dataset>`. Enabled by default; set to false to disable.                                                                                                                                                                                                                                                                                        | `true`                                                |
| `graph.routeToNamedGraphs`                    | Enable or disable routing to named graphs. When set to true, data will be routed into named graphs based on the Distribution-ID header set on the incoming Kafka events. This also enables the Distribution Lifecycle feature, setting the DISTRIBUTION_LIFECYCLE_ENABLED, DATABASE_NAME, DISTRIBUTION_LIFECYCLE_STATE_FILE and DISTRIBUTION_LIFECYCLE_LISTENER_THREADS environment variables. | `false`                                               |
| `graph.distributionLifecycle.databaseName`    | H2 database base path for authoritative lifecycle state. MUST be on a persistent volume; H2 appends .mv.db. Only used when graph.routeToNamedGraphs is true.                                                                                                                                                                                                                                   | `/fuseki/databases/distribution-lifecycle-hibernate`  |
| `graph.distributionLifecycle.stateFile`       | Path to the JSON file of current distribution states that the tracker publishes and query filtering reads. MUST be on a persistent volume. Only used when graph.routeToNamedGraphs is true.                                                                                                                                                                                                    | `/fuseki/databases/distribution-lifecycle-state.json` |
| `graph.distributionLifecycle.listenerThreads` | Number of threads used to fire Distribution Lifecycle listeners. MUST be greater than 1 so that a slow deletion does not block other listeners. Only used when graph.routeToNamedGraphs is true.                                                                                                                                                                                               | `4`                                                   |
| `graph.legacyLabels`                          | Enable or disable legacy label store format.  When set to false then the new label store format will be used, which allows for more efficient storage and querying of labels.  If a pre-existing store exists in the legacy format it will be automatically migrated forwards to the new format.                                                                                               | `false`                                               |
| `graph.enableBackupEncryption`                | Enable GPG encryption of backups. When true, sets BACKUPS_PRIVATE_KEY_URL, BACKUPS_PUBLIC_KEY_URL and BACKUPS_PASSKEY environment variables. Keys are generated on first run if they do not exist.                                                                                                                                                                                             | `false`                                               |
| `graph.backupEncryption.privateKeyUrl`        | URL of the private key file                                                                                                                                                                                                                                                                                                                                                                    | `file:///fuseki/backups/keys/private.asc`             |
| `graph.backupEncryption.publicKeyUrl`         | URL of the public key file                                                                                                                                                                                                                                                                                                                                                                     | `file:///fuseki/backups/keys/public.asc`              |
| `graph.backupEncryption.existingSecret`       | Name of an existing secret containing the backup encryption passphrase. The secret must contain 1 key: 'passphrase'. Public and private keys are generated from this passphrase on first run.                                                                                                                                                                                                  | `""`                                                  |
| `graph.simpleKnowledgeEnabled`                | Enable or disable the simple knowledge service. When set to true, an additional Fuseki service is exposed at `/simple-knowledge`, backed by its own ABAC secured TDB2 dataset, providing SPARQL query, GraphQL and Graph Store Protocol (read) endpoints.                                                                                                                                      | `false`                                               |

### ConfigMap Parameters

| Name                                | Description                                                             | Value |
| ----------------------------------- | ----------------------------------------------------------------------- | ----- |
| `configMap.existingEnvConfigMap`    | Name of existing configmap containing *Graph* Environment Configuration | `""`  |
| `configMap.existingFusekiConfigMap` | Name of existing configmap containing Fuseki Configuration              | `""`  |

### Common Parameters

| Name                | Description                                                            | Value |
| ------------------- | ---------------------------------------------------------------------- | ----- |
| `nameOverride`      | String to partially override fullname (will maintain the release name) | `""`  |
| `fullnameOverride`  | String to fully override the generated release name                    | `""`  |
| `namespaceOverride` | String to fully override all deployed resources namespace              | `""`  |
| `commonLabels`      | Add labels to all the deployed resources                               | `{}`  |

### Statefulset Parameters

| Name                   | Description                                                  | Value |
| ---------------------- | ------------------------------------------------------------ | ----- |
| `replicas`             | Number of *Graph* replicas to deploy                         | `1`   |
| `revisionHistoryLimit` | Number of controller revisions to keep                       | `5`   |
| `annotations`          | Add extra annotations to the Statefulset object              | `{}`  |
| `podLabels`            | Add extra labels to the *Graph* pod                          | `{}`  |
| `podAnnotations`       | Add extra annotations to the *Graph* pod                     | `{}`  |
| `extraEnvVars`         | Array with extra environment variables to add to *Graph* pod | `[]`  |
| `extraVolumes`         | Optionally specify extra list of additional volumes          | `[]`  |
| `extraVolumeMounts`    | Optionally specify extra list of additional volumeMounts     | `[]`  |
| `initContainers`       | Add init containers to the pod                               | `[]`  |
| `sidecars`             | Add sidecars to the pod                                      | `[]`  |

### Statefulset Image Parameters

| Name                | Description                                                            | Value                        |
| ------------------- | ---------------------------------------------------------------------- | ---------------------------- |
| `image.registry`    | *Graph* image registry                                                 | `quay.io`                    |
| `image.repository`  | *Graph* image name                                                     | `telicent/smart-cache-graph` |
| `image.tag`         | *Graph* image tag. If not set, a tag is generated using the appVersion | `""`                         |
| `image.pullPolicy`  | *Graph* image pull policy                                              | `IfNotPresent`               |
| `image.pullSecrets` | Specify registry secret names as an array                              | `[]`                         |

### Statefulset Probe Parameters

| Name                              | Description                                                             | Value |
| --------------------------------- | ----------------------------------------------------------------------- | ----- |
| `startupProbe.periodSeconds`      | How often (in seconds) to perform the startup probe                     | `5`   |
| `startupProbe.failureThreshold`   | Number of failures before the pod is restarted during startup           | `24`  |
| `readinessProbe.periodSeconds`    | How often (in seconds) to perform the readiness probe                   | `30`  |
| `readinessProbe.timeoutSeconds`   | Number of seconds after which the readiness probe times out             | `10`  |
| `readinessProbe.failureThreshold` | Number of failures before the pod is marked unready                     | `3`   |
| `readinessProbe.successThreshold` | Minimum consecutive successes for the probe to be considered successful | `1`   |
| `livenessProbe.periodSeconds`     | How often (in seconds) to perform the liveness probe                    | `60`  |
| `livenessProbe.timeoutSeconds`    | Number of seconds after which the liveness probe times out              | `10`  |
| `livenessProbe.failureThreshold`  | Number of failures before the pod is restarted                          | `5`   |

### Statefulset Resources Parameters - Requests and Limits

| Name        | Description                      | Value |
| ----------- | -------------------------------- | ----- |
| `resources` | Resources for *Graph* containers | `{}`  |

### Statefulset Security Context Parameters - Default Security Context

| Name                                                | Description                                                             | Value            |
| --------------------------------------------------- | ----------------------------------------------------------------------- | ---------------- |
| `podSecurityContext.runAsUser`                      | Set the provisioning pod's Security Context runAsUser User ID           | `185`            |
| `podSecurityContext.runAsGroup`                     | Set the provisioning pod's Security Context runAsGroup Group ID         | `185`            |
| `podSecurityContext.runAsNonRoot`                   | Set the provisioning pod's Security Context runAsNonRoot                | `true`           |
| `podSecurityContext.fsGroup`                        | Set the provisioning pod's Group ID for the mounted volumes' filesystem | `185`            |
| `podSecurityContext.seccompProfile.type`            | Set the provisioning pod's Security Context seccomp profile             | `RuntimeDefault` |
| `containerSecurityContext.runAsUser`                | Set containers' Security Context runAsUser User ID                      | `185`            |
| `containerSecurityContext.runAsGroup`               | Set containers' Security Context runAsGroup Group ID                    | `185`            |
| `containerSecurityContext.runAsNonRoot`             | Set container's Security Context runAsNonRoot                           | `true`           |
| `containerSecurityContext.allowPrivilegeEscalation` | Set container's Security Context allowPrivilegeEscalation               | `false`          |
| `containerSecurityContext.capabilities.drop`        | List of capabilities to be dropped                                      | `["ALL"]`        |
| `containerSecurityContext.seccompProfile.type`      | Set container's Security Context seccomp profile                        | `RuntimeDefault` |

### Statefulset Affinity Parameters

| Name           | Description                    | Value |
| -------------- | ------------------------------ | ----- |
| `affinity`     | Affinity for pod assignment    | `{}`  |
| `nodeSelector` | Node labels for pod assignment | `{}`  |
| `tolerations`  | Tolerations for pod assignment | `[]`  |

### Persistent Volume Claim Parameters

| Name                                                 | Description                                   | Value  |
| ---------------------------------------------------- | --------------------------------------------- | ------ |
| `persistentVolumeClaims.backupsVolume.size`          | PVC Storage Request for the Backup volume     | `25Gi` |
| `persistentVolumeClaims.backupsVolume.storageClass`  | PVC Storage Class for the Backup data volume  | `gp3`  |
| `persistentVolumeClaims.datasetsVolume.size`         | PVC Storage Request for the *Graph* volume    | `25Gi` |
| `persistentVolumeClaims.datasetsVolume.storageClass` | PVC Storage Class for the *Graph* data volume | `gp3`  |

### Service Account Parameters

| Name                         | Description                                                                           | Value  |
| ---------------------------- | ------------------------------------------------------------------------------------- | ------ |
| `serviceAccount.create`      | Specifies whether a service account should be created                                 | `true` |
| `serviceAccount.name`        | Name of the ServiceAccount to use. If not set, a name is generated using the fullname | `""`   |
| `serviceAccount.annotations` | Additional custom annotations for the ServiceAccount                                  | `{}`   |
| `serviceAccount.automount`   | Automatically mount a ServiceAccount's API credentials                                | `true` |

### Traffic Exposure Parameters

| Name           | Description                                                              | Value       |
| -------------- | ------------------------------------------------------------------------ | ----------- |
| `service.name` | *Graph* service name. If not set, a name is generated using the fullname | `""`        |
| `service.port` | *Graph* service port                                                     | `8080`      |
| `service.type` | *Graph* service type                                                     | `ClusterIP` |

### Metrics (Prometheus) Exposure Parameters

| Name                   | Description                     | Value     |
| ---------------------- | ------------------------------- | --------- |
| `metrics.enabled`      | Enable Prometheus metrics       | `true`    |
| `metrics.service.name` | Name for the Prometheus service | `metrics` |
| `metrics.service.port` | Port for the Prometheus service | `9464`    |

### Host(s) Parameters - Contains host information for applications deployed via *telicent-core* chart.

*Graph* interacts directly with other Telicent Applications using their default service/serviceAccount and port.
If either of those details changes, you can use this section to correctly refer to those applications.

| Name                      | Description                                                                                                                                                                                                                        | Value                |
| ------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | -------------------- |
| `hosts.enableAutoCorrect` | Allow for the release name to be automatically pre-fixed to each host value when required (default behavior when installing through the parent chart). Alternatively, the host value will be used as is, without any modification. | `true`               |
| `hosts.auth`              | Auth application default host value, as defined by 'service/serviceAccount:port'                                                                                                                                                   | `auth:8080`          |
| `hosts.traefikProxy`      | Traefik Proxy application default host value, as defined by 'service/serviceAccount:port'                                                                                                                                          | `traefik-proxy:8080` |
| `hosts.search`            | Search application default host value, as defined by 'service/serviceAccount:port'                                                                                                                                                 | `search:8080`        |
| `hosts.catalog`           | Catalog API host value, as defined by 'service/serviceAccount:port'                                                                                                                                                                | `catalog-api:8080`   |

### Host(s) Preview Parameters - Contains host information for applications deployed via *telicent-preview* chart

*Graph* interacts with applications deployed via *telicent-preview* using their default service/serviceAccount and port.
If either of those details changes, you can use this section to correctly refer to those applications.

| Name                             | Description                                                                                                                                        | Value                    |
| -------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------ |
| `hostsPreview.enableAutoCorrect` | Prefix 'global.releaseNameTelicentPreview' value to each host value. Alternatively, the host value will be used as it is, without any modification | `true`                   |
| `hostsPreview.paperbackWriter`   | Paperback Writer application host value, as defined by 'service/serviceAccount:port'                                                               | `paperback-writer:8080`  |
| `hostsPreview.aiSparqlBuilder`   | AI SPARQL Builder application host value, as defined by 'service/serviceAccount:port'                                                              | `ai-sparql-builder:8080` |
| `hostsPreview.apiBuilder`        | API Builder API default host value, as defined by 'service/serviceAccount:port'                                                                    | `api-builder:8000`       |
| `hostsPreview.theManagement`     | The Management API default host value, as defined by 'service/serviceAccount:port'                                                                 | `the-management:8000`    |

## Labels query access

With `global.enterprise: true`, the Istio policy allows only Catalog API to
POST to `/catalog/access/labels` (and its subpaths), which returns only the labels the caller can see.

The admin labels query endpoint (`/$/labels/<dataset>`) is not allowed by this chart's Istio policy for any dataset.
It returns raw security labels without ABAC filtering and requires the `ADMIN_SYSTEM` role. The endpoint is enabled by
default and can be disabled by setting `graph.enableLabelsQuery: false`.

The allowed workload identity is derived from the release namespace and
`hosts.catalog`. For the SI service account `catalog-api` in namespace
`tc-core`, use `hosts.catalog: "catalog-api:8080"` and
`hosts.enableAutoCorrect: false` to produce
`cluster.local/ns/tc-core/sa/catalog-api`. Calls must use Istio mutual TLS so
that the caller's service account can be authenticated.

## CORS

The chart passes `/fuseki/cors/cors.properties` to Fuseki using `--CORS`.
This keeps Fuseki's default origins, methods and allowed headers and adds
`Retry-After` to the exposed response headers so browser clients can read retry hints.
The CORS ConfigMap is managed separately from `configMap.existingFusekiConfigMap`.
For deployments outside this chart, include `Retry-After` in `exposedHeaders` in
the properties file supplied to Fuseki's `--CORS` option.

## Helm Unit Tests
The `Unit Tests for Helm Chart` workflow runs `helm unittest` against the chart to run all the `*_test.yaml` files founder under `charts/graph`.

## Deployment 
### Tests
| Test | Area | What it checks | 
|---|---|---| 
| Should create a Deployment | Basic rendering | Template renders and produces a `Deployment` kind | 
| Should use global imagePullSecrets when set | Pull secrets | `global.imagePullSecrets` appears in `imagePullSecrets[0].name` | 
| Should fall back to image.pullSecrets when global is not set | Pull secrets | `image.pullSecrets` used when `global` is unset | 
| Should build the image from registry, repository and tag | Image | Full `<registry>/<repo>:<tag>` string built correctly | 
| Should fall back to Chart.AppVersion when image.tag is not set | Image | Tag falls back to `Chart.AppVersion` when `image.tag` omitted | 
| Should set the imagePullPolicy from values | Image | `image.pullPolicy` passed through to container |
| Should set a checksum/config annotation| Checksum | `checksum/config` annotation matches a valid sha256 hex pattern | 
| Should set a checksum/secret annotation | Checksum | `checksum/secret` annotation matches a valid sha256 hex pattern  | 
| Should default the pod securityContext| Security | Full `spec.template.spec.securityContext` matches chart defaults (`fsGroup`, `runAsUser`, `runAsGroup` = 185, `runAsNonRoot: true`, `seccompProfile.type: RuntimeDefault`) | 
| Should default the container securityContext | Security | Full container `securityContext` matches defaults (`allowPrivilegeEscalation: false`, `capabilities.drop: [ALL]`, same user/group/nonroot values, `seccompProfile`) | 
| Should not set prometheus annotations when metrics disabled | Prometheus | Annotations absent when `metrics.enabled: false` | 
| Should set prometheus annotations with defaults when metrics enabled | Prometheus | Annotations added when `metrics.enabled: true`|
| Should leave out resources when not set | Resources | `resources` absent when `.Values.resources` is empty | 
| Should set resources when provided | Resources | Full `requests`/`limits` block passes through values provided| 

## Service 
### Tests
 
| Test | What it checks |
|---|---|
| Should create a Service | Template renders and produces a `Service` kind |
| Should set the service type | `service.type`  Only `ClusterIP` is set in `spec.type` |
| Should set the port name to http | The port's `name` is always `http` |
| Should set the app protocol to http | The port's `appProtocol` is always `http`| 
| Should target the http port | `targetPort` is always `http`| 

## Service Account 
### Tests
 
| Test | What it checks |
|---|---|
| Should create a ServiceAccount when enabled | Template renders a `ServiceAccount` kind (default `serviceAccount.create` is truthy) | 
| Should not create a ServiceAccount when disabled | Setting `serviceAccount.create: false` results in no resources being created |
| Should set automountServiceAccountToken to true | Default `serviceAccount.automount` should show as `true` on `automountServiceAccountToken` |
| Should set automountServiceAccountToken to false | Setting `serviceAccount.automount: false` should show `false` |  

## Config Map
### Tests
 
| Test | What it checks |
|---|---|
| Should create a ConfigMap with the generated name when no existingConfigMap given | Checks that configmap is created following `tc-<chart>-env` name | 
| Should use the existingConfigMap name when given | Checks whether existing configmap can be set |

## Authorization Policies
### Tests

| Test | What it checks |
|---|---|
| Should build the principal from release namespace and service account, not a hardcoded value | Checks that the principal substitutes in the release namespace and service account name correctly when `hosts.enableAutoCorrect` is disabled |
| Should apply release-name autocorrect to the service account when enabled | Checks that when `hosts.enableAutoCorrect` is set to true, the release name is correctly prefixed onto the service account in the principal |

## License

Copyright &copy; 2026 Telicent Limited
