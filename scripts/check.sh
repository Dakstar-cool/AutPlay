#!/usr/bin/env bash
set -euo pipefail

usage() {
  echo "usage: bash scripts/check.sh [--android-only|--android-shard {debug|release}|--server-only|--server-shard {core|access|device|self|sync|history|media|concurrency}]" >&2
  exit 2
}

mode="${1:-}"
shard="${2:-}"
case "$mode" in
  "") [[ $# -eq 0 ]] || usage ;;
  --android-only|--server-only) [[ $# -eq 1 ]] || usage ;;
  --android-shard)
    [[ $# -eq 2 ]] || usage
    case "$shard" in
      debug|release) ;;
      *) usage ;;
    esac
    ;;
  --server-shard)
    [[ $# -eq 2 ]] || usage
    case "$shard" in
      core|access|device|self|sync|history|media|concurrency) ;;
      *) usage ;;
    esac
    ;;
  *) usage ;;
esac

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$repo_root"

check_android() {
  local -a options=(--max-workers=1)
  local -a tasks=()
  if [[ $shard == debug ]]; then
    options=(--max-workers=2)
  elif [[ $shard == release ]]; then
    # Compiling Trusted LAN and Release concurrently exhausted the Kotlin daemon heap.
    options+=(-Pkotlin.daemon.jvmargs=-Xmx3g)
  fi
  if [[ -z $shard || $shard == debug ]]; then
    tasks+=(
      :shared:domain:jvmTest :shared:application:jvmTest :shared:ui:jvmTest
      lintDebug testDebugUnitTest assembleDebug
    )
  fi
  if [[ -z $shard || $shard == release ]]; then
    tasks+=(assembleTrustedLan assembleRelease)
  fi
  ./gradlew "-Dorg.gradle.java.home=$JAVA_HOME" --no-daemon --console=plain \
    "${options[@]}" --dependency-verification=strict "${tasks[@]}"
}

if [[ $mode == --android-only || $mode == --android-shard ]]; then
  bash scripts/bootstrap.sh --android-only
  check_android
  exit 0
fi

compose_file="deploy/compose/compose.yaml"
compose_test_file="deploy/compose/compose.test.yaml"
compose_runtime_file="deploy/compose/compose.runtime.yaml"
compose_project="autplay-p06-$$"
compose_touched=0
previous_test_database_url="${AUTPLAY_TEST_DATABASE_URL-}"
previous_runtime_secret_file="${AUTPLAY_RUNTIME_AUTH_SECRET_FILE-}"
previous_public_access_source_secret_file="${AUTPLAY_RUNTIME_PUBLIC_ACCESS_SOURCE_SECRET_FILE-}"
had_test_database_url=0
had_runtime_secret_file=0
had_public_access_source_secret_file=0
if [[ -v AUTPLAY_TEST_DATABASE_URL ]]; then
  had_test_database_url=1
fi
if [[ -v AUTPLAY_RUNTIME_AUTH_SECRET_FILE ]]; then
  had_runtime_secret_file=1
fi
if [[ -v AUTPLAY_RUNTIME_PUBLIC_ACCESS_SOURCE_SECRET_FILE ]]; then
  had_public_access_source_secret_file=1
fi

cleanup_compose() {
  local cleanup_status=0
  if [[ $had_test_database_url -eq 1 ]]; then
    export AUTPLAY_TEST_DATABASE_URL="$previous_test_database_url"
  else
    unset AUTPLAY_TEST_DATABASE_URL
  fi
  if [[ $had_runtime_secret_file -eq 1 ]]; then
    export AUTPLAY_RUNTIME_AUTH_SECRET_FILE="$previous_runtime_secret_file"
  else
    unset AUTPLAY_RUNTIME_AUTH_SECRET_FILE
  fi
  if [[ $had_public_access_source_secret_file -eq 1 ]]; then
    export AUTPLAY_RUNTIME_PUBLIC_ACCESS_SOURCE_SECRET_FILE="$previous_public_access_source_secret_file"
  else
    unset AUTPLAY_RUNTIME_PUBLIC_ACCESS_SOURCE_SECRET_FILE
  fi
  if [[ $compose_touched -eq 1 ]]; then
    docker compose -p "$compose_project" -f "$compose_file" -f "$compose_test_file" \
      down --volumes --remove-orphans || cleanup_status=1
  fi
  if [[ -n "$(docker ps -a --filter "label=com.docker.compose.project=$compose_project" --format '{{.ID}}')" ]] || \
     [[ -n "$(docker volume ls --filter "label=com.docker.compose.project=$compose_project" --format '{{.Name}}')" ]] || \
     [[ -n "$(docker network ls --filter "label=com.docker.compose.project=$compose_project" --format '{{.Name}}')" ]]; then
    echo "Disposable Compose resources remain after cleanup" >&2
    cleanup_status=1
  fi
  return "$cleanup_status"
}

finish() {
  local status=$?
  trap - EXIT
  set +e
  cleanup_compose
  if [[ $? -ne 0 ]]; then
    status=1
  fi
  exit "$status"
}

trap finish EXIT

if [[ -z $mode ]]; then
  bash scripts/bootstrap.sh
else
  bash scripts/bootstrap.sh --server-only
fi

check_server_static() {
  local dependency_tree_json prohibited_packages
  uv lock --check
  uv run --frozen ruff check tests/contract tests/release
  uv run --frozen ruff format --check tests/contract tests/release
  uv run --frozen python -m mypy tests/contract tests/release
  uv run --frozen python -m pytest tests/contract tests/release

  uv lock --project server --check
  uv run --project server --frozen python -c "import autplay"
  uv run --project server --frozen ruff check --config server/pyproject.toml server
  uv run --project server --frozen ruff format --check --config server/pyproject.toml server
  uv run --project server --frozen python -m mypy --config-file server/pyproject.toml server/src server/tests
  dependency_tree_json="$(uv tree --project server --frozen --universal --format json --preview-features json-output)"
  prohibited_packages="$(printf '%s' "$dependency_tree_json" | uv run --project server --frozen python -c '
import json
import re
import sys

document = json.load(sys.stdin)
pattern = re.compile(r"^(cupy|jax|jaxlib|tensorflow|torch|torchvision|torchaudio|nvidia($|-)|cuda($|-)|onnxruntime($|-)|transformers$|scikit-learn$)")
names = sorted({entry.get("name", "") for entry in document["resolution"].values() if pattern.match(entry.get("name", ""))})
print(", ".join(names))
  ')"
  if [[ -n "$prohibited_packages" ]]; then
    echo "CPU dependency graph contains prohibited GPU or ML packages: $prohibited_packages" >&2
    exit 1
  fi

  export AUTPLAY_RUNTIME_AUTH_SECRET_FILE="$repo_root/server/pyproject.toml"
  export AUTPLAY_RUNTIME_PUBLIC_ACCESS_SOURCE_SECRET_FILE="$repo_root/pyproject.toml"
  docker compose -p "$compose_project" -f "$compose_file" -f "$compose_runtime_file" \
    --profile runtime config --quiet
}

if [[ -z $shard || $shard == core ]]; then
  check_server_static
fi

if [[ -z $mode ]]; then
  uv lock --project gpu --check
  uv run --project gpu --frozen python -m ruff check --config gpu/pyproject.toml gpu/src gpu/tests
  uv run --project gpu --frozen python -m ruff format --check --config gpu/pyproject.toml gpu/src gpu/tests
  uv run --project gpu --frozen python -m mypy --config-file gpu/pyproject.toml gpu/src gpu/tests
  uv run --project gpu --frozen python -m pytest -c gpu/pyproject.toml gpu/tests

  uv lock --project gpu/training --check
  uv run --project gpu/training --frozen python -m ruff check \
    --config gpu/training/pyproject.toml gpu/training
  uv run --project gpu/training --frozen python -m ruff format --check \
    --config gpu/training/pyproject.toml gpu/training
  uv run --project gpu/training --frozen python -m mypy \
    --config-file gpu/training/pyproject.toml gpu/training/src gpu/training/tests
  uv lock --project tools/local_music_acquisition --check
  uv run --project tools/local_music_acquisition --frozen python -m ruff check \
    --config tools/local_music_acquisition/pyproject.toml tools/local_music_acquisition
  uv run --project tools/local_music_acquisition --frozen python -m ruff format --check \
    --config tools/local_music_acquisition/pyproject.toml tools/local_music_acquisition
  uv run --project tools/local_music_acquisition --frozen python -m mypy \
    --config-file tools/local_music_acquisition/pyproject.toml tools/local_music_acquisition/src
  uv run --project tools/local_music_acquisition --frozen python -m pytest \
    -c tools/local_music_acquisition/pyproject.toml tools/local_music_acquisition/tests

  check_android
fi

if [[ -n "$(docker ps -a --filter "label=com.docker.compose.project=$compose_project" --format '{{.ID}}')" ]] || \
   [[ -n "$(docker volume ls --filter "label=com.docker.compose.project=$compose_project" --format '{{.Name}}')" ]] || \
   [[ -n "$(docker network ls --filter "label=com.docker.compose.project=$compose_project" --format '{{.Name}}')" ]]; then
  echo "Refusing to reuse non-empty disposable Compose project $compose_project" >&2
  exit 1
fi

docker compose -p "$compose_project" -f "$compose_file" -f "$compose_test_file" config --quiet
compose_touched=1
docker compose -p "$compose_project" -f "$compose_file" -f "$compose_test_file" up --detach --wait
database_ready=0
database_versions=""
last_database_error="PostgreSQL final server did not become ready"
for ((attempt = 1; attempt <= 30; attempt++)); do
  if docker compose -p "$compose_project" -f "$compose_file" -f "$compose_test_file" logs --no-color postgres 2>&1 | \
      grep -Fq "PostgreSQL init process complete; ready for start up."; then
    if extension_output="$(docker compose -p "$compose_project" -f "$compose_file" -f "$compose_test_file" exec -T postgres \
        psql -U autplay -d autplay -v ON_ERROR_STOP=1 -c "CREATE EXTENSION IF NOT EXISTS vector;" 2>&1)"; then
      if database_versions="$(docker compose -p "$compose_project" -f "$compose_file" -f "$compose_test_file" exec -T postgres \
          psql -U autplay -d autplay -tA -v ON_ERROR_STOP=1 \
          -c "SELECT current_setting('server_version') || '|' || extversion FROM pg_extension WHERE extname = 'vector';" 2>&1)" && \
          [[ "$database_versions" =~ ^18\.4.*\|0\.8\.6$ ]]; then
        database_ready=1
        break
      fi
      last_database_error="Unexpected PostgreSQL/pgvector versions: $database_versions"
    else
      last_database_error="pgvector extension creation failed: $extension_output"
    fi
  fi
  if [[ "$attempt" -lt 30 ]]; then
    sleep 1
  fi
done
if [[ $database_ready -ne 1 ]]; then
  echo "$last_database_error" >&2
  exit 1
fi
echo "PostgreSQL|pgvector=$database_versions"

published_endpoint="$(docker compose -p "$compose_project" -f "$compose_file" -f "$compose_test_file" port postgres 5432)"
if [[ ! "$published_endpoint" =~ ^127\.0\.0\.1:([0-9]+)$ ]]; then
  echo "PostgreSQL test port is not a dynamic loopback endpoint" >&2
  exit 1
fi
published_port="${BASH_REMATCH[1]}"
if (( published_port < 1 || published_port > 65535 )); then
  echo "PostgreSQL test port is outside the valid range" >&2
  exit 1
fi
export AUTPLAY_TEST_DATABASE_URL="postgresql+psycopg://autplay:autplay_dev_only@127.0.0.1:${published_port}/autplay"

if [[ -z $mode ]]; then
  uv run --project gpu/training --frozen python -m pytest \
    -c gpu/training/pyproject.toml gpu/training/tests
fi

pytest_options=()
if [[ -n $shard ]]; then
  pytest_options=(--ci-shard "$shard" --durations=25)
fi
uv run --project server --frozen python -m pytest -c server/pyproject.toml server/tests "${pytest_options[@]}"
