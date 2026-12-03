#!/bin/sh
# The chart step of .github/workflows/docker-image.yml: packages the chart for the image the
# run has just pushed (scripts/chart-package.sh) and pushes it to
# oci://ghcr.io/test-government/charts, as sid-mock x.y.z for the release vx.y.z.
#
# From the workflow: VERSION (the release, without its v), IMAGE_DIGEST (the digest the image
# was pushed under), GITHUB_ACTOR, REGISTRY_TOKEN (packages: write).
set -eu
cd "$(dirname "$0")/.."

: "${VERSION:?the release step gave no version}" "${IMAGE_DIGEST:?the image step gave no digest}" "${GITHUB_ACTOR:?}" "${REGISTRY_TOKEN:?}"

out=build/chart/publish
rm -rf "$out"
sh scripts/chart-package.sh "$VERSION" "$IMAGE_DIGEST" "$out"
printf '%s' "$REGISTRY_TOKEN" | helm registry login ghcr.io --username "$GITHUB_ACTOR" --password-stdin
helm push "$out/sid-mock-$VERSION.tgz" oci://ghcr.io/test-government/charts
