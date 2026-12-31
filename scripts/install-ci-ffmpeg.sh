#!/usr/bin/env bash
# Use the same immutable media tools as the runtime images.
set -euo pipefail

if (( $# > 1 )) || [[ $# == 1 && ${1:-} != --with-fpcalc ]]; then
  echo "usage: bash scripts/install-ci-ffmpeg.sh [--with-fpcalc]" >&2
  exit 2
fi

: "${RUNNER_TEMP:?RUNNER_TEMP must identify the runner scratch directory}"
: "${GITHUB_PATH:?GITHUB_PATH must identify the runner path export file}"
media_image=mwader/static-ffmpeg:8.1.2@sha256:33f770f812cbfc3de96c547157fc9faf8bd95a36481753439ffa761045167585
tool_directory=$(mktemp -d "$RUNNER_TEMP/autplay-ffmpeg.XXXXXX")
container_id=""
cleanup() {
  if [[ -n "$container_id" ]]; then
    docker rm "$container_id" >/dev/null
  fi
}
trap cleanup EXIT

# This container is never started; copy only the two verified image binaries.
container_id=$(docker create "$media_image")
for tool in ffmpeg ffprobe; do
  docker cp "$container_id:/$tool" "$tool_directory/$tool"
  chmod 755 "$tool_directory/$tool"
  version=$("$tool_directory/$tool" -version)
  if [[ "$version" != "$tool version 8.1.2 "* ]]; then
    echo "Unexpected $tool version" >&2
    exit 1
  fi
  printf '%s\n' "${version%%$'\n'*}"
done

install_fpcalc() (
  # Match the archive and extracted binary pinned in server/Dockerfile.
  cd "$tool_directory"
  release=chromaprint-fpcalc-1.6.1-linux-x86_64
  archive_sha256=fc16cd37a70168040bc9ceb45f1d4d1216f5a75bc4c9cf8564bea70ac6a45733
  binary_sha256=e7b14fbf9d544f6ba99b7aced3c07786258e09e37cfcb054a41d2a6eeb0887a7
  curl --fail --silent --show-error --location --proto '=https' --proto-redir '=https' \
    --retry 4 --retry-all-errors --connect-timeout 15 --max-time 120 \
    --output fpcalc.tar.gz \
    "https://github.com/acoustid/chromaprint/releases/download/v1.6.1/$release.tar.gz"
  printf '%s  fpcalc.tar.gz\n' "$archive_sha256" | sha256sum --check -
  tar -xOzf fpcalc.tar.gz -- "$release/fpcalc" > fpcalc
  printf '%s  fpcalc\n' "$binary_sha256" | sha256sum --check -
  rm -- fpcalc.tar.gz
  chmod 755 fpcalc
  version=$(./fpcalc -version 2>&1)
  version=${version%%$'\n'*}
  if [[ "$version" != "fpcalc version 1.6.1" && "$version" != "fpcalc version 1.6.1 "* ]]; then
    echo "Unexpected fpcalc version" >&2
    exit 1
  fi
  printf '%s\n' "$version"
)

if [[ ${1:-} == --with-fpcalc ]]; then
  install_fpcalc
fi
printf '%s\n' "$tool_directory" >> "$GITHUB_PATH"
