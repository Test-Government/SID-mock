{{/*
Expand the name of the chart.
*/}}
{{- define "sid-mock.name" -}}
{{- default .Chart.Name .Values.nameOverride | trunc 63 | trimSuffix "-" }}
{{- end }}

{{/*
Fully qualified name: the release name when it contains the chart name, else <release>-<chart>.
*/}}
{{- define "sid-mock.fullname" -}}
{{- if .Values.fullnameOverride }}
{{- .Values.fullnameOverride | trunc 63 | trimSuffix "-" }}
{{- else }}
{{- $name := default .Chart.Name .Values.nameOverride }}
{{- if contains $name .Release.Name }}
{{- .Release.Name | trunc 63 | trimSuffix "-" }}
{{- else }}
{{- printf "%s-%s" .Release.Name $name | trunc 63 | trimSuffix "-" }}
{{- end }}
{{- end }}
{{- end }}

{{/*
Name of the objects of the chart's own store.
*/}}
{{- define "sid-mock.redisName" -}}
{{- printf "%s-redis" (include "sid-mock.fullname" . | trunc 57 | trimSuffix "-") }}
{{- end }}

{{/*
Selector labels of a component ("mock" or "redis"): neither Service selects the other's pod.
Usage: include "sid-mock.selectorLabels" (dict "root" $ "component" "mock")
*/}}
{{- define "sid-mock.selectorLabels" -}}
app.kubernetes.io/name: {{ include "sid-mock.name" .root }}
app.kubernetes.io/instance: {{ .root.Release.Name }}
app.kubernetes.io/component: {{ .component }}
{{- end }}

{{/*
Common labels of a component. The version is the mock's release a published chart belongs to,
on the store's objects as well; a checkout has only the chart's own.
*/}}
{{- define "sid-mock.labels" -}}
helm.sh/chart: {{ printf "%s-%s" .root.Chart.Name .root.Chart.Version | replace "+" "_" | trunc 63 | trimSuffix "-" }}
{{ include "sid-mock.selectorLabels" . }}
app.kubernetes.io/version: {{ .root.Chart.AppVersion | default .root.Chart.Version | quote }}
app.kubernetes.io/managed-by: {{ .root.Release.Service }}
{{- end }}

{{/*
Labels of the helm test pod. Its name label is its own, so that no Service selects it.
*/}}
{{- define "sid-mock.testLabels" -}}
helm.sh/chart: {{ printf "%s-%s" .Chart.Name .Chart.Version | replace "+" "_" | trunc 63 | trimSuffix "-" }}
app.kubernetes.io/name: {{ printf "%s-test" (include "sid-mock.name" . | trunc 58 | trimSuffix "-") }}
app.kubernetes.io/instance: {{ .Release.Name }}
app.kubernetes.io/component: test
app.kubernetes.io/managed-by: {{ .Release.Service }}
{{- end }}

{{/*
Name of the ServiceAccount the pods run as.
*/}}
{{- define "sid-mock.serviceAccountName" -}}
{{- if .Values.serviceAccount.create }}
{{- default (include "sid-mock.fullname" .) .Values.serviceAccount.name }}
{{- else }}
{{- default "default" .Values.serviceAccount.name }}
{{- end }}
{{- end }}

{{/*
The mock's image reference: repository[:tag][@digest]. One of the two is required: no tag is guessed.
*/}}
{{- define "sid-mock.image" -}}
{{- if not (or .Values.image.tag .Values.image.digest) -}}
{{- fail "image.tag or image.digest is required: a chart from a checkout has no default, because the release that follows a commit is not known to it. Take a release of ghcr.io/test-government/sid-mock and, better, its digest (--set image.tag=<x.y.z> --set image.digest=sha256:<digest>), or install the published chart, which has both." -}}
{{- end -}}
{{- .Values.image.repository }}{{ with .Values.image.tag }}:{{ . }}{{ end }}{{ with .Values.image.digest }}@{{ . }}{{ end }}
{{- end }}

{{/*
The store's image reference: repository[:tag][@digest]. One of the two is required.
*/}}
{{- define "sid-mock.redisImage" -}}
{{- with .Values.redis.image -}}
{{- if not (or .tag .digest) -}}
{{- fail "redis.image.tag or redis.image.digest is required: the chart does not guess a tag for the store's image." -}}
{{- end -}}
{{- .repository }}{{ with .tag }}:{{ . }}{{ end }}{{ with .digest }}@{{ . }}{{ end }}
{{- end -}}
{{- end }}

{{/*
The address of the mock's Service inside the cluster.
*/}}
{{- define "sid-mock.serviceUrl" -}}
{{- printf "http://%s.%s.svc:%v" (include "sid-mock.fullname" .) .Release.Namespace (.Values.service.port | int64) -}}
{{- end }}

{{/*
REDIS_URI as the chart knows it: its own store, or the one named in values. Empty when neither
is given: extraEnv then has to carry it.
*/}}
{{- define "sid-mock.redisUri" -}}
{{- if .Values.redis.enabled -}}
redis://{{ include "sid-mock.redisName" . }}:6379
{{- else -}}
{{- .Values.redis.uri -}}
{{- end -}}
{{- end }}

{{/*
The mock's environment: what the chart owns first, then extraEnv, which may not name a variable
set before it, the port, or the Micronaut name of a setting that config carries. Without a
store of the chart's own and without redis.uri, extraEnv has to give REDIS_URI.
*/}}
{{- define "sid-mock.env" -}}
{{- $owned := dict "MOCK_CONFIGURATION_PATH" "the chart (the configuration file is mounted at /conf; its settings are config.*)" "MICRONAUT_CONFIG_FILES" "the chart (the configuration file is mounted at /conf; its settings are config.*)" "MICRONAUT_SERVER_PORT" "the chart (the container port is 6666; service.port is the Service's)" -}}
{{- range $key := list "delay" "expiration" "store-session-init-requests" "override-document-number" "pki-url" }}
{{- $_ := set $owned (printf "SID_MOCK_%s" ($key | upper | replace "-" "_")) (printf "config.%s" $key) }}
{{- end }}
{{- $uri := include "sid-mock.redisUri" . -}}
- name: MOCK_CONFIGURATION_PATH
  value: /conf/application.yml
{{- if $uri }}
{{- $_ := set $owned "REDIS_URI" (ternary "the chart (redis.enabled runs its own store)" "redis.uri" .Values.redis.enabled) }}
- name: REDIS_URI
  value: {{ $uri | quote }}
{{- end }}
{{- $names := list }}
{{- range .Values.extraEnv }}
{{- if hasKey $owned .name }}
{{- fail (printf "extraEnv must not set %s: that variable is set by %s. Change it there and remove it from extraEnv." .name (get $owned .name)) }}
{{- end }}
{{- $names = append $names .name }}
{{- end }}
{{- if not (or $uri (has "REDIS_URI" $names)) }}
{{- fail "redis.uri is required when redis.enabled is false: the address of your own store (redis://host:6379). One that holds a password goes into extraEnv instead, as REDIS_URI with valueFrom.secretKeyRef." }}
{{- end }}
{{- with .Values.extraEnv }}
{{ toYaml . }}
{{- end }}
{{- end }}

{{/*
The pod-level security context. Everything but the ids is fixed: the Pod Security "restricted"
profile is not a default that values can weaken.
Usage: include "sid-mock.podSecurityContext" .Values.security
*/}}
{{- define "sid-mock.podSecurityContext" -}}
runAsNonRoot: true
{{- with .runAsUser }}
runAsUser: {{ . }}
{{- end }}
{{- with .runAsGroup }}
runAsGroup: {{ . }}
{{- end }}
seccompProfile:
  type: RuntimeDefault
{{- end }}

{{/*
The container-level security context of every container the chart runs.
*/}}
{{- define "sid-mock.containerSecurityContext" -}}
allowPrivilegeEscalation: false
readOnlyRootFilesystem: true
privileged: false
capabilities:
  drop:
    - ALL
{{- end }}

{{/*
A probe that opens the container's port.
Usage: include "sid-mock.probe" .Values.probes.liveness
*/}}
{{- define "sid-mock.probe" -}}
tcpSocket:
  port: http
periodSeconds: {{ .periodSeconds }}
timeoutSeconds: {{ .timeoutSeconds }}
failureThreshold: {{ .failureThreshold }}
{{- end }}
