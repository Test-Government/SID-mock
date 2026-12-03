# sid-mock

Chart version 0.0.0-SNAPSHOT. Kubernetes >=1.25.0-0.

[SID-mock](https://github.com/Test-Government/SID-mock), a mock of the Smart-ID relying party
API v2, on Kubernetes: a Deployment and a Service for the mock, its configuration as a
ConfigMap, a ServiceAccount, on request a ServiceMonitor, and one Valkey pod with its Service as the store the mock keeps
its sessions in. A test tool: maintained on a best-effort basis, no support promise, never for
production.

Licence: MIT, the licence of the repository this chart is part of.

## Before you install

- **Take the published chart.** Every release of the mock publishes this chart to
  `oci://ghcr.io/test-government/charts/sid-mock` under the release's version, and that chart
  runs the release's image, `ghcr.io/test-government/sid-mock:<version>`, by tag and digest.
  Both are pulled without a login.
- **A checkout has no default image.** The chart in the repository (version
  `0.0.0-SNAPSHOT`) does not know the release that follows its commit: give it `image.tag`
  and, better, `image.digest`.
- **Releases up to 1.5.0 are on Docker Hub only**, with a `v` in the tag:
  `image.repository: docker.io/nortal/sid-mock` and `image.tag: v1.5.0`. They have no chart
  of their own and no metrics; 1.4.0 has no image at all
  ([Versions](https://github.com/Test-Government/SID-mock#versions) in the repository).
- **Two images, one of them not the mock's.** The store is `docker.io/valkey/valkey`. Behind a
  registry mirror both repositories change (see [Behind a registry mirror](#behind-a-registry-mirror)),
  or the store is one of your own (`redis.enabled: false`, `redis.uri`).
- **Decide the name of the Service.** The relying party is configured with it. Set
  `fullnameOverride` when other configuration has to name it.

## Install

```sh
helm install sid oci://ghcr.io/test-government/charts/sid-mock --version <version> \
  --set fullnameOverride=sid-mock
```

The relying party's Smart-ID address is then
`http://sid-mock.<namespace>.svc:6666/smart-id-rp/v2/`. The install notes print it, and
`helm test sid` fetches the mock's user list through the Service.

| Service port | Name | What |
|---|---|---|
| 6666 | `http` | the Smart-ID relying party API v2 (`/smart-id-rp/v2/`), the accounts (`/users`), the last requests (`/latest-request`), the metrics (`/prometheus`) |

What the mock answers, and to which accounts, is described in the
[README of the repository](https://github.com/Test-Government/SID-mock#readme).

## Configuration

| Values | Where it goes | |
|---|---|---|
| `config.*` | the `sid-mock:` block of the configuration file the image reads (`MOCK_CONFIGURATION_PATH`) | the mock's settings under their own names, typed by the schema |
| `redis.enabled`, `redis.uri` | `REDIS_URI` | the chart's own store, or the address of yours |
| `extraEnv` | the container's environment | Kubernetes `env` entries, as written: `JAVA_TOOL_OPTIONS`, a Micronaut property |

- A key under `config` that is not listed is refused when the chart is rendered. A key set to
  `null` is left out of the file and the mock uses its own default.
- A setting of the mock that the chart does not know goes into `extraEnv` under its Micronaut
  name: `sid-mock.some-key` is `SID_MOCK_SOME_KEY`.
- An `extraEnv` entry that names a variable the chart sets is refused, and so is the Micronaut
  name of a `config` key: the setting would have two sources.
- The mock reads its configuration when it starts. A change of `config` changes a checksum on
  the pod template, so `helm upgrade` replaces the mock's pods; `helm rollback` brings the
  earlier configuration back the same way.
- The chart renders no Secret. The mock has no secret setting but the address of a store with
  a password: leave `redis.uri` empty and give `REDIS_URI` in `extraEnv` with
  `valueFrom.secretKeyRef`.

## Certificates from a test PKI

By default the mock answers with the certificates built into its image, which are issued by
SK's `TEST of EID-SK 2016` and share one key. With `config.pki-url` set to the management API
of an [ee-eid-test-pki](https://github.com/Test-Government/ee-eid-test-pki), it takes every
user's certificate and key from that PKI instead (CA `community-eidq2024e`), so that a
signature made through the mock validates against the PKI's chain, OCSP and CRL, and nothing
outside the test setup is called:

```yaml
config:
  pki-url: http://eid-test-pki:8082
```

- The mock asks the PKI on the first use of an identifier, issues the identity if the PKI
  does not have it, and keeps certificate and key for the life of its process. **Restart the
  mock after the PKI's pod was replaced** and has lost its identities:
  `kubectl rollout restart deployment/<name>`.
- The first use of an identifier takes as long as the PKI's key generation. Before a test
  run, call each identifier once; a certificate choice session is enough.
- The PKI's management API has no authentication, and the address is reached over plain HTTP
  inside the cluster.
- The README of the repository, "Certificates from ee-eid-test-pki", has the rest: which
  identifiers work, and what the certificates say.

## The store, and what is forgotten

- **Sessions are in the store**, each for `config.expiration`. Every mock pod answers for every
  session, so `replicaCount` may be more than 1.
- **The chart's own store is one Valkey pod that keeps everything in memory**, without
  persistence and without a password, reachable inside the cluster only. A new pod of it (an
  upgrade of the store's image, a rollout, the loss of its node) starts empty: a session that
  was open then answers 404 to its status poll. `redis.maxmemory` bounds it, and beyond the
  bound the sessions used least recently are evicted.
- **`redis.enabled: false` with `redis.uri`** uses a Redis-compatible store of your own
  instead. The chart then renders neither the store's Deployment nor its Service.
- **Accounts are in the mock's pod, not in the store.** A change made through `/users` reaches
  the one pod that answered the request and is gone when that pod is. With more than one
  replica, pods answer with different accounts after such a change: keep `replicaCount` at 1
  when tests change accounts.
- **`replicaCount: 0`** stops the mock and the chart's own store.

## Metrics

The mock serves its own metrics at `/prometheus` on port 6666, in the Prometheus text format
and without authentication, whatever the values say. The chart only tells a Prometheus where:

```yaml
metrics:
  serviceMonitor:
    enabled: true        # with the Prometheus Operator; its CRD has to be installed
    labels:
      release: <the label your Prometheus selects ServiceMonitors by>
  podAnnotations:
    enabled: true        # without it: prometheus.io/scrape, /port and /path on the pod
```

Both are off by default. The names and labels are the ones the Test-Government mocks share:

| Metric | What |
|---|---|
| `http_server_requests_seconds` | histogram of the requests answered, by `method`, `uri` (the route, such as `/smart-id-rp/v2/session/{sessionId}`) and `status`; a status poll's wait is in its time |
| `mock_sessions_live` | sessions the store holds (the keys of its database), completed ones included until they expire |
| `mock_status_polls_open` | status polls a pod is holding open |
| `mock_pki_requests_seconds` | histogram of the requests to the test PKI (`config.pki-url`), by `operation` (`fetch`, `issue`) and `outcome` (`success`, `error`, `timeout`) |
| `process_cpu_seconds_total`, `process_resident_memory_bytes` | the process |
| `jvm_*`, `executor_*`, `lettuce_command_*` | the JVM (memory, `jvm_gc_pause_seconds`, threads), the executors, the store's commands as the mock sees them |

`mock_status_polls_open` is per pod and adds up over the pods; `mock_sessions_live` is the same
figure from every pod, since they share the store: take its maximum, not its sum. The
[README of the repository](https://github.com/Test-Government/SID-mock#metrics) has the details.
The store's pod has no metrics of its own.

## Security

- **The mock's port has no authentication.** Whoever reaches it starts sessions, and changes,
  adds and deletes the mock's accounts through `/users`. The chart has no Ingress and no
  NetworkPolicy: keep the Service inside the test environment.
- **The store has no password.** Its Service is a ClusterIP whatever `service.type` is;
  whoever reaches it inside the cluster reads and writes the sessions. Put a NetworkPolicy of
  your own in front of it where the namespace is shared.
- All pods meet the Pod Security "restricted" profile, and no value weakens it: not root, no
  privilege escalation, all capabilities dropped, the runtime's default seccomp profile, a
  read-only root file system. The mock's image names no user and would run as root: the chart
  runs it as `security.runAsUser` (`null` leaves the id to the cluster, which then has to give
  one that is not root), with `/tmp` as its only writable path. The store runs as the Valkey
  image's own user.
- The ServiceAccount has no role, its token is not mounted, and the namespace's Services are
  not injected as environment variables.
- The mock signs with test certificates and keys that are built into its image and public in
  the repository. Their OCSP and CA addresses are SK ID Solutions' test services: a relying
  party that validates a certificate calls those, not the cluster.
- The pods speak plain HTTP.

## Behind a registry mirror

Only the two repositories change, and the `helm test` pod follows the mock's:

```yaml
image:
  repository: <mirror>/test-government/sid-mock
  digest: sha256:<digest>
  pullSecrets:
    - name: <secret>
redis:
  image:
    repository: <mirror>/valkey/valkey
```

## Known limits

- The probes only open the mock's port, and `helm test` fetches the user list. The mock's
  `/health` is not used: it also asks the store, and a store that is away would restart the mock.
- The image starts the JVM without a heap size. Set `resources.limits.memory`; the JVM takes a
  quarter of it unless `JAVA_TOOL_OPTIONS` in `extraEnv` says otherwise
  (`-XX:MaxRAMPercentage=75`).

## Versions

- The chart has no version of its own: it is published with every release of the mock, as
  version `x.y.z` for the tag `vx.y.z`, which is the commit it was built from. Its `appVersion`
  is the same, and its default image is that release by tag and digest.
- The version in the repository, `0.0.0-SNAPSHOT`, is a checkout and is never published.
- Another image is a value (`image.tag`, `image.digest`), not a change of the chart.
- The values are a contract. A key that is renamed or removed is named in the notes of the
  release that does it.

## Not in this chart

No Ingress, no NetworkPolicy, no persistence or password for the store, no
autoscaling, no PodDisruptionBudget: a test tool.

## Values

| Key | Type | Default | Description |
|-----|------|---------|-------------|
| affinity | object | `{}` | Affinity of the mock's pod. |
| config.delay | string | `"1s"` | The least time a session stays `RUNNING` before the mock completes it (`500ms`, `1s`, `2m`). A status poll that waits for it holds no thread. |
| config.expiration | string | `"5m"` | How long the store keeps a session and its answer. |
| config.override-document-number | bool | `false` | On the `/document/` addresses: answer with the document number of the request instead of accepting only numbers that end in `MOCK-Q`. The certificate keeps its own number. |
| config.pki-url | string | `""` | Base address of the management API of an [ee-eid-test-pki](https://github.com/Test-Government/ee-eid-test-pki), such as `http://eid-test-pki:8082`. When set, the mock takes every user's certificate and key from that PKI instead of the keystores built into its image. Empty: the built-in certificates. |
| config.store-session-init-requests | bool | `false` | Keep the request that started a session, for `expiration`, to be read back from `/latest-request`. |
| extraEnv | list | `[]` | Further environment variables of the mock's container, as Kubernetes `env` entries (`name` with `value` or `valueFrom`): `JAVA_TOOL_OPTIONS`, or a Micronaut property. A name the chart sets itself is refused, and so is the Micronaut name of a `config` key. |
| extraVolumeMounts | list | `[]` | Extra volume mounts of the mock's container. |
| extraVolumes | list | `[]` | Extra volumes of the mock's pod. |
| fullnameOverride | string | `""` | Replaces the whole object name (default: the release name, with the chart name appended unless it already contains it). Set it when other configuration has to name the Service. |
| image.digest | string | `""` | Image digest (`sha256:` and 64 hexadecimal digits). When set, the reference is `repository:tag@digest` and the digest decides what runs. A published chart has the digest of its release as its default. |
| image.pullPolicy | string | `"IfNotPresent"` | When the kubelet pulls the image. |
| image.pullSecrets | list | `[]` | Names of the pull secrets, as `- name: <secret>`. Used by all pods of the chart: the mock's, the store's and the `helm test` pod. |
| image.repository | string | `"ghcr.io/test-government/sid-mock"` | The mock's image. Behind a registry mirror only this changes. |
| image.tag | string | `""` | Image tag: a release of the mock (`1.6.0`). Required unless `digest` is set; `latest` is refused. A published chart has the release it was published with as its default; a checkout has none. |
| metrics.podAnnotations.enabled | bool | `false` | Annotate the mock's pod with `prometheus.io/scrape`, `prometheus.io/port` and `prometheus.io/path`, for a Prometheus that finds its targets by these annotations. |
| metrics.serviceMonitor.enabled | bool | `false` | Create a ServiceMonitor (`monitoring.coreos.com/v1`) that has the mock's Service scraped at `/prometheus`. For a cluster that runs the Prometheus Operator: without its CRD the install fails. |
| metrics.serviceMonitor.interval | string | `""` | How often to scrape (`15s`). Empty: the Prometheus' own interval. |
| metrics.serviceMonitor.labels | object | `{}` | Extra labels of the ServiceMonitor, such as the one a Prometheus selects its ServiceMonitors by. |
| metrics.serviceMonitor.scrapeTimeout | string | `""` | When a scrape is given up (`10s`). Empty: the Prometheus' own. |
| nameOverride | string | `""` | Replaces the chart name in object names and labels. |
| nodeSelector | object | `{}` | Node selector of all pods of the chart. |
| podAnnotations | object | `{}` | Annotations of the mock's pod. |
| podLabels | object | `{}` | Extra labels of all pods of the chart. |
| priorityClassName | string | `""` | Priority class of the mock's pod and the store's. |
| probes.liveness.enabled | bool | `true` | Restart the container when its port stays closed. |
| probes.liveness.failureThreshold | int | `3` | Failed attempts before the container is restarted. |
| probes.liveness.periodSeconds | int | `20` | Seconds between attempts. |
| probes.liveness.timeoutSeconds | int | `2` | Seconds one attempt may take. |
| probes.readiness.enabled | bool | `true` | Take the pod out of the Service while its port is closed. |
| probes.readiness.failureThreshold | int | `3` | Failed attempts before the pod is not ready. |
| probes.readiness.periodSeconds | int | `5` | Seconds between attempts. |
| probes.readiness.timeoutSeconds | int | `2` | Seconds one attempt may take. |
| probes.startup.enabled | bool | `true` | Hold the other probes back until the port is open once. |
| probes.startup.failureThreshold | int | `60` | Attempts before the container is restarted. With `periodSeconds` this is the start-up budget: 120 seconds by default. The mock listens within a few seconds on an idle machine; it has not been measured on a loaded node. |
| probes.startup.periodSeconds | int | `2` | Seconds between attempts. |
| probes.startup.timeoutSeconds | int | `2` | Seconds one attempt may take. |
| redis.data.sizeLimit | string | `"16Mi"` | Size limit of the `emptyDir` at `/data`, the store's working directory. Persistence is off: nothing is written there. |
| redis.enabled | bool | `true` | Run the chart's own store: one Valkey pod and its Service, without persistence, without a password. `false`: a store of your own, named by `uri`. |
| redis.image.digest | string | `""` | Digest of that image, as `image.digest`. |
| redis.image.repository | string | `"docker.io/valkey/valkey"` | Image of the chart's own store. It has to be a Valkey image: the chart starts `valkey-server` and probes with `valkey-cli`. Behind a registry mirror only this changes. |
| redis.image.tag | string | `"9.0.8-alpine"` | Tag of that image. Required unless `digest` is set; `latest` is refused. |
| redis.maxmemory | string | `"96mb"` | Memory the store may fill with sessions, as Valkey's `maxmemory` reads it: a number and `kb`, `mb` or `gb`. One signature is two sessions of about 4 kB each; beyond this the store evicts the sessions it used least recently. Keep it below the container's memory limit. |
| redis.resources | object | `{}` | Requests and limits of the store's container. Empty by default, as `resources`. |
| redis.security.runAsGroup | int | `1000` | Group id of the store's process, as `runAsUser`. |
| redis.security.runAsUser | int | `999` | User id of the store's process. The default is the `valkey` user of the Valkey image. `null` leaves the choice to the cluster. |
| redis.uri | string | `""` | Address of a store of your own (`redis://host:6379`, `rediss://` for TLS), used when `enabled` is false; it is the mock's `REDIS_URI`. An address that holds a password does not belong in values: leave this empty and give `REDIS_URI` in `extraEnv` from a Secret (`valueFrom.secretKeyRef`). |
| replicaCount | int | `1` | Number of mock pods, or 0 to stop the mock and the chart's own store. Sessions are in the store, so any pod answers for any session. The accounts are not: a change made through `/users` is in the memory of the pod that received it, and gone when that pod is. |
| resources | object | `{}` | Requests and limits of the mock's container. Empty by default: the mock has not been load-tested, so the chart has no figure to offer. The image sets no heap size, so the JVM takes a quarter of the memory limit, and of the node's memory when there is no limit: set `limits.memory`, and `JAVA_TOOL_OPTIONS` in `extraEnv` for another share. |
| security.runAsGroup | int | `10001` | Group id of the mock's process, as `runAsUser`. |
| security.runAsUser | int | `10001` | User id of the mock's process. The image names no user and would run as root; the mock only reads its jar and its configuration, so any other id works. `null` leaves the choice to the cluster, which then has to give one that is not root. |
| service.annotations | object | `{}` | Annotations of the Service. |
| service.nodePort | string | `nil` | Fixed node port, used only when `type` is `NodePort`; empty lets the cluster choose. |
| service.port | int | `6666` | Port of the Service. The container always listens on 6666. |
| service.type | string | `"ClusterIP"` | Service type. |
| serviceAccount.annotations | object | `{}` | Annotations of the created ServiceAccount. |
| serviceAccount.create | bool | `true` | Create a ServiceAccount for the pods. It has no role and its token is not mounted. |
| serviceAccount.name | string | `""` | Name of the ServiceAccount. Empty: the chart's full name when `create` is true, else `default`. |
| terminationGracePeriodSeconds | int | `30` | Seconds between the stop signal and the kill. The mock stops at once on the signal. |
| tests.enabled | bool | `true` | Render the `helm test` pod: it fetches the mock's user list (`/users`) through the Service. It exists only while `helm test` runs. |
| tmp.sizeLimit | string | `"64Mi"` | Size limit of the `emptyDir` at `/tmp`, the only writable path of the mock's container. The mock writes no file there. |
| tolerations | list | `[]` | Tolerations of all pods of the chart. |
| topologySpreadConstraints | list | `[]` | Topology spread constraints of the mock's pod. |
