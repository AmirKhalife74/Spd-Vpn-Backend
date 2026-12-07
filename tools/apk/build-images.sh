#!/usr/bin/env bash
# Package the tested fat JAR onto the two exact, locally verified v4 runtimes.
set -euo pipefail
cd "$(dirname "$0")/../.."
umask 077
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
cp build/libs/spd-vpn-backend-all.jar "$work/app.jar"
for pair in \
  'spdvpn/backend:v4-readiness-local 1202de7186fd91e379cabdd5df7a7978bdb7c51dc1a420dbd6e721ef4d3eb63f spdvpn/backend:apk-hosting-candidate-local' \
  'spdvpn/backend:v4-runtime-parity-local ef60a4a5b3d8173a4ea3a6b2a7c3ebe7d3d02fc0463cb3a3501aeefc3246bede spdvpn/backend:apk-hosting-fallback-local'
do
  read -r base expected output <<< "$pair"
  test "$(docker image inspect --format '{{.Id}} {{.Os}}/{{.Architecture}}' "$base")" = "sha256:$expected linux/amd64"
  cat > "$work/Dockerfile" <<DOCKER
FROM $base
COPY --chown=999:999 app.jar /app/app.jar
DOCKER
  docker build --network none --platform linux/amd64 --tag "$output" "$work"
  docker image inspect --format '{{.Id}} {{.Os}}/{{.Architecture}}' "$output"
done
