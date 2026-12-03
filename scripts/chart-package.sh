#!/bin/sh
# Packages helm/sid-mock for publishing: under the version of the mock's release and with that
# release's image as the default, by tag and digest. The chart in the repository is not touched.
#
#   sh scripts/chart-package.sh VERSION DIGEST OUT_DIR
#
#   VERSION   the release, x.y.z: the chart's version and appVersion, and the default image tag
#   DIGEST    sha256:… of the image: the default of image.digest, so that the chart runs these
#             bytes whatever the tag points to later
#
# Writes OUT_DIR/sid-mock-VERSION.tgz and checks that its defaults render that image.
# scripts/chart.sh runs it with a made-up release; scripts/chart-publish.sh with a real one.
set -eu
cd "$(dirname "$0")/.."

chart=helm/sid-mock

fail() {
    printf 'chart-package: %s\n' "$*" >&2
    exit 1
}

[ $# -eq 3 ] || fail "usage: chart-package.sh VERSION DIGEST OUT_DIR"
version=$1
digest=$2
out=$3

printf '%s\n' "$digest" | grep -Eqx 'sha256:[a-f0-9]{64}' || fail "'$digest' is not a digest (sha256: and 64 hexadecimal digits)"
printf '%s\n' "$version" | grep -Eqx '[0-9]+\.[0-9]+\.[0-9]+' || fail "'$version' is not a release version x.y.z"

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/charts"
cp -R "$chart" "$work/charts/sid-mock"
copy=$work/charts/sid-mock

# The defaults of image.tag and image.digest: the first such lines of values.yaml, two spaces
# deep, which are those of the top-level `image`. The render below fails if that ever changes.
awk -v tag="$version" -v digest="$digest" '
    !tag_done && /^  tag: ""$/ { $0 = "  tag: \"" tag "\""; tag_done = 1 }
    !digest_done && /^  digest: ""$/ { $0 = "  digest: \"" digest "\""; digest_done = 1 }
    { print }
    END { if (!tag_done || !digest_done) exit 1 }
' "$chart/values.yaml" > "$copy/values.yaml" || fail "values.yaml has no empty image.tag and image.digest to fill in"

# Chart.yaml: the release as version and as appVersion. The README's first line and values
# table follow it.
grep -q '^appVersion:' "$chart/Chart.yaml" && fail "Chart.yaml has an appVersion: the release gives it"
sed -e "s/^version: .*/version: $version/" "$chart/Chart.yaml" > "$copy/Chart.yaml"
printf 'appVersion: "%s"\n' "$version" >> "$copy/Chart.yaml"
helm-docs --chart-search-root "$work/charts" --log-level warning

mkdir -p "$out"
helm package "$copy" --destination "$out" > /dev/null
package=$out/sid-mock-$version.tgz
[ -f "$package" ] || fail "helm package did not write $package"

expected="ghcr.io/test-government/sid-mock:$version@$digest"
rendered=$(helm template check "$package" --show-only templates/deployment.yaml | sed -n 's/^ *image: //p')
[ "$rendered" = "$expected" ] || fail "the package's defaults run '$rendered', not '$expected'"
printf '%s runs %s\n' "$package" "$rendered"
