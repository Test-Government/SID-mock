#!/bin/sh
# The chart's part of the gate (scripts/ci.sh): helm/sid-mock is linted, rendered, validated
# against the Kubernetes API, unit-tested and compared with the mock it deploys.
# No cluster. kubeconform downloads the API schemas of the two pinned Kubernetes versions on
# its first run and keeps them under build/chart/.
set -eu
cd "$(dirname "$0")/.."

chart=helm/sid-mock
# The oldest Kubernetes the chart claims (kubeVersion in Chart.yaml) and a current one.
kube_versions="1.25.0 1.35.0"
# What the gates render. A file missing from this list, or one too many in ci/, is an error.
variants="default all-on minimal"

# helm-unittest is a Helm plugin, installed by devbox next to the other packages.
HELM_PLUGINS="${DEVBOX_PACKAGES_DIR:?run this through devbox: devbox run ci}"
export HELM_PLUGINS

step() {
    printf '\n== chart: %s\n' "$*"
}

fail() {
    printf 'chart: %s\n' "$*" >&2
    exit 1
}

step "Chart.yaml says what the chart is, how far it is supported and where it comes from"
# What neither helm lint nor ct lint asks for. The description has to say that there is no
# support; the lists have to have an entry.
mkdir -p build/chart
helm show chart "$chart" > build/chart/chart.yaml
tr -s '\n ' '  ' < build/chart/chart.yaml | grep -Eq 'description: .*[Nn]o support promise' \
    || fail "Chart.yaml: the description does not say how far the chart is supported (\"no support promise\")"
grep -Eq '^kubeVersion: .*[0-9]' build/chart/chart.yaml || fail "Chart.yaml names no lowest Kubernetes version (kubeVersion)"
grep -Eq '^home: https://' build/chart/chart.yaml || fail "Chart.yaml has no home address"
grep -Eq '^version: 0\.0\.0-SNAPSHOT$' build/chart/chart.yaml || fail "Chart.yaml's version is not 0.0.0-SNAPSHOT: the chart's version is the release's, given when it is published"
if grep -q '^appVersion:' build/chart/chart.yaml; then fail "Chart.yaml has an appVersion: the release gives it when the chart is published"; fi
for list in keywords sources; do
    entries=$(awk -v list="$list:" '$0 == list { inside = 1; next } inside && /^- ./ { count++; next } { inside = 0 } END { print count + 0 }' build/chart/chart.yaml)
    [ "$entries" -ge 1 ] || fail "Chart.yaml has no entry under $list"
    printf '%s: %s\n' "$list" "$entries"
done
grep -E '^(version|kubeVersion|home): ' build/chart/chart.yaml

step "the default image is the one the release workflow pushes"
# The repository of values.yaml against the tag docker-image.yml pushes and the image
# chart-package.sh expects: <repository>:<the release's version>, which a published chart runs.
image_name=$(sed -n 's/^  repository: \(ghcr\.io\/.*\)$/\1/p' "$chart/values.yaml" | head -n 1)
[ -n "$image_name" ] || fail "values.yaml names no image on ghcr.io"
# shellcheck disable=SC2016 # the dollar is the workflow's, nothing is to expand
grep -q "tags: $image_name:"'\${{ steps.tag_version.outputs.new_version }}$' .github/workflows/docker-image.yml \
    || fail ".github/workflows/docker-image.yml does not push $image_name under the release's version"
# shellcheck disable=SC2016 # the dollars are chart-package.sh's
grep -q "^expected=\"$image_name:"'\$version@\$digest"$' scripts/chart-package.sh \
    || fail "scripts/chart-package.sh does not expect $image_name"
printf '%s\n' "$image_name"

step "the image names no user, so the chart's is its own"
# The Dockerfile has no USER: the image would run as root, and security.runAsUser is the
# chart's choice. A USER line in the Dockerfile makes that id the default here.
if grep -q '^USER ' Dockerfile; then
    fail "the Dockerfile names a user: make it the default of security.runAsUser and runAsGroup, and hold them to it here"
fi
values_user=$(sed -n 's/^  runAsUser: \([0-9]*\)$/\1/p' "$chart/values.yaml" | head -n 1)
[ -n "$values_user" ] && [ "$values_user" -gt 0 ] || fail "values.yaml has no default user that is not root"
printf 'no USER in the Dockerfile; the chart runs the mock as %s\n' "$values_user"

step "the chart's port, paths and variables are the mock's"
# The container port of the Deployment and the Service's default port against the port the
# mock listens on; the two variables the chart sets against the lines that read them.
grep -q '^    port: 6666$' src/main/resources/application.yml || fail "application.yml does not listen on 6666"
grep -q '^EXPOSE 6666$' Dockerfile || fail "the Dockerfile does not expose 6666"
grep -q 'containerPort: 6666$' "$chart/templates/deployment.yaml" || fail "the Deployment has no container port 6666"
grep -q '^  port: 6666$' "$chart/values.yaml" || fail "values.yaml has no Service port 6666"
# shellcheck disable=SC2016 # the dollar is the Dockerfile's, nothing is to expand
grep -q '^ENTRYPOINT java -Dmicronaut.config.files=$MOCK_CONFIGURATION_PATH ' Dockerfile \
    || fail "the Dockerfile's entry point does not read MOCK_CONFIGURATION_PATH"
tr '\n' ' ' < src/main/resources/application.yml | grep -q 'redis:   uri: ' \
    || fail "application.yml has no redis.uri, the property REDIS_URI sets"
for path in /conf /tmp; do
    grep -q "mountPath: $path\$" "$chart/templates/deployment.yaml" || fail "the Deployment mounts nothing at $path"
done
# The metrics: the endpoint the mock opens against the path the chart hands to a Prometheus.
tr '\n' ' ' < src/main/resources/application.yml | grep -q 'endpoints:.*  prometheus:     enabled: true     sensitive: false' \
    || fail "application.yml does not open the prometheus endpoint to a scrape without a login"
grep -q '^      path: /prometheus$' "$chart/templates/servicemonitor.yaml" || fail "the ServiceMonitor does not scrape /prometheus"
grep -q '^        prometheus.io/path: /prometheus$' "$chart/templates/deployment.yaml" || fail "the pod annotations do not name /prometheus"
printf '6666, MOCK_CONFIGURATION_PATH, REDIS_URI, /conf /tmp, /prometheus\n'

step "config holds the mock's settings with the mock's defaults"
# The sid-mock block of application.yml against config in values.yaml, key by key and value by
# value. trust-store-path is left to the mock: its default is a file in the jar.
awk '/^sid-mock:$/ { inside = 1; next } inside && /^  [a-z]/ { print; next } inside && !/^ *$/ { inside = 0 }' \
    src/main/resources/application.yml | grep -v '^  trust-store-path: ' | sort > build/chart/config-mock.txt
awk '/^config:$/ { inside = 1; next } inside && /^  [a-z]/ { print; next } inside && /^[^ #]/ { inside = 0 }' \
    "$chart/values.yaml" | sort > build/chart/config-chart.txt
[ -s build/chart/config-mock.txt ] || fail "application.yml has no sid-mock block: this check reads nothing"
diff build/chart/config-mock.txt build/chart/config-chart.txt \
    || fail "config in values.yaml (>) is not the sid-mock block of application.yml (<)"
# Every key is known to the schema, to the README of the repository and to the list of names
# extraEnv may not set.
sed 's/^  \([a-z-]*\):.*/\1/' build/chart/config-chart.txt > build/chart/config-keys.txt
while IFS= read -r key; do
    grep -q "\"$key\": " "$chart/values.schema.json" || fail "values.schema.json does not know config.$key"
    grep -q "sid-mock\\.$key " README.md || fail "README.md does not describe sid-mock.$key"
    grep -q "list .*\"$key\"" "$chart/templates/_helpers.tpl" || fail "_helpers.tpl does not keep extraEnv from setting config.$key"
done < build/chart/config-keys.txt
cat build/chart/config-chart.txt

step "ci/ holds the gate's overlays and nothing else"
expected=$(for v in $variants; do printf '%s\n' "$chart/ci/$v-values.yaml"; done | sort)
found=$(find "$chart/ci" -type f ! -name ct.yaml | sort)
[ "$found" = "$expected" ] \
    || fail "ci/ must hold exactly ct.yaml and one <name>-values.yaml for each of: $variants. Found: $found"
stray=$(find "$chart" -maxdepth 1 -type f -name 'values*.yaml' ! -name values.yaml)
[ -z "$stray" ] || fail "a values file of a deployment does not belong in the chart: $stray"
printf '%s\n' "$found"

for kube in $kube_versions; do
    for variant in $variants; do
        values="$chart/ci/$variant-values.yaml"
        step "helm lint --strict, $variant, Kubernetes $kube"
        helm lint --strict --quiet --kube-version "$kube" -f "$values" "$chart"
    done
done

mkdir -p build/chart/schemas
: > build/chart/kinds.txt
for kube in $kube_versions; do
    for variant in $variants; do
        step "helm template | kubeconform -strict, $variant, Kubernetes $kube"
        helm template gate "$chart" --namespace gate --kube-version "$kube" -f "$chart/ci/$variant-values.yaml" \
            > build/chart/rendered.yaml
        # A ServiceMonitor is the Prometheus Operator's, not the Kubernetes API's: there is no schema
        # for it here, and helm/sid-mock/tests/servicemonitor_test.yaml holds its whole spec.
        kubeconform -strict -summary -skip ServiceMonitor -kubernetes-version "$kube" -cache build/chart/schemas build/chart/rendered.yaml
        sed -n 's/^kind: //p' build/chart/rendered.yaml >> build/chart/kinds.txt
    done
done

step "the chart renders a ConfigMap, Deployments, Services, a ServiceAccount, a ServiceMonitor, the helm test Pod and no other kind"
# Every variant taken together. A Secret, a claim or an object of a custom resource type fails
# here until this line names it, and the chart's README with it.
kinds=$(sort -u build/chart/kinds.txt | tr '\n' ' ')
[ "$kinds" = "ConfigMap Deployment Pod Service ServiceAccount ServiceMonitor " ] \
    || fail "the variants render the kinds '$kinds', not 'ConfigMap Deployment Pod Service ServiceAccount ServiceMonitor '"
printf '%s\n' "$kinds"

step "helm unittest"
helm unittest --strict "$chart"

step "every refusal written in a template has a unit test"
# The opening of a fail call's text (to its first colon or placeholder, 40 characters at most)
# has to stand in a test.
grep -rhoE 'fail \(?(printf )?"[^":%]{1,40}' "$chart/templates" | sed 's/^fail (\{0,1\}\(printf \)\{0,1\}"//' | sort -u \
    > build/chart/refusals.txt
[ -s build/chart/refusals.txt ] || fail "no fail call found in the templates: this check reads nothing"
while IFS= read -r message; do
    grep -rqF -- "$message" "$chart/tests" || fail "no unit test expects the refusal: $message"
    printf 'tested: %s\n' "$message"
done < build/chart/refusals.txt

step "ct lint"
ct lint --config "$chart/ci/ct.yaml" --charts "$chart"

step "the package holds the chart and not its tests"
rm -rf build/chart/package
helm package "$chart" --destination build/chart/package > /dev/null
tar -tzf build/chart/package/sid-mock-*.tgz | sort > build/chart/package/files.txt
if grep -E '^sid-mock/(ci|tests)/|gotmpl' build/chart/package/files.txt; then
    fail "the package contains files .helmignore should keep out"
fi
for file in Chart.yaml values.yaml values.schema.json README.md templates/deployment.yaml templates/service.yaml \
    templates/configmap.yaml templates/redis-deployment.yaml templates/redis-service.yaml templates/servicemonitor.yaml templates/tests/test-connection.yaml; do
    grep -qx "sid-mock/$file" build/chart/package/files.txt || fail "the package lacks $file"
done
cat build/chart/package/files.txt

step "a published chart runs the image of its release"
# scripts/chart-package.sh with a made-up release: the package's defaults render the image by
# tag and digest, its version and appVersion are the release, and its README says so. Then
# what it refuses.
made_up=sha256:$(printf '%064d' 0)
rm -rf build/chart/published
chart_sum() { find "$chart" -type f -exec cksum {} + | sort -k 3 | cksum; }
before=$(chart_sum)
sh scripts/chart-package.sh 9.9.9 "$made_up" build/chart/published
helm show chart build/chart/published/sid-mock-9.9.9.tgz > build/chart/published/chart.yaml
grep -qx 'version: 9.9.9' build/chart/published/chart.yaml || fail "the package's version is not the release"
grep -qx 'appVersion: 9.9.9' build/chart/published/chart.yaml || fail "the package's appVersion is not the release"
tar -xzOf build/chart/published/sid-mock-9.9.9.tgz sid-mock/README.md | grep -q '^Chart version 9\.9\.9\. ' \
    || fail "the packaged README does not name the package's version"
for refused in "9.9.9-SNAPSHOT $made_up" "v9.9.9 $made_up" "latest $made_up" "9.9.9 sha256:00"; do
    # shellcheck disable=SC2086 # two arguments on purpose
    if sh scripts/chart-package.sh $refused build/chart/published 2> /dev/null; then
        fail "chart-package.sh accepted: $refused"
    fi
done
[ "$(chart_sum)" = "$before" ] || fail "chart-package.sh changed the chart in the repository"

step "README.md is what helm-docs writes"
helm-docs --chart-search-root helm --log-level warning
git diff --exit-code -- "$chart/README.md" \
    || fail "$chart/README.md is stale: commit what helm-docs wrote"
# A row of the values table (the section "Values") that ends in an empty cell.
if awk '/^## /{ values = ($0 == "## Values") } values && /^\| .* \| *\|$/' "$chart/README.md" | grep .; then
    fail "a value has no description: every key in values.yaml carries a '# --' comment"
fi
git ls-files --error-unmatch "$chart/README.md" > /dev/null || fail "$chart/README.md is not in git"

printf '\n== chart: all checks passed\n'
