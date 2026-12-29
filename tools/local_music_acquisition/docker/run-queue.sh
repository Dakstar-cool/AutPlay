#!/bin/bash
# Generic operator launcher. Catalogs and playlists remain external to the image.
set -euo pipefail
umask 077
if (( $# < 3 )); then
    printf 'Usage: run-queue.sh PLAYLIST QUEUE_DIRECTORY MUSIC_DIRECTORY [acquisition options]\n' >&2
    exit 2
fi
playlist=$(realpath -e -- "$1")
queue=$(realpath -m -- "$2")
music=$(realpath -m -- "$3")
shift 3
: "${ACQUISITION_IMAGE:?Set the tested image ID or tag}"
cpus=${ACQUISITION_CPUS:-6}
workers=${ACQUISITION_WORKERS:-2}
index_recheck=${ACQUISITION_INDEX_RECHECK_SECONDS:-86400}
if [[ ! "$cpus" =~ ^([1-9]|[1-5][0-9]|6[0-4])$ || ! "$workers" =~ ^[1-4]$ ||
      ! "$index_recheck" =~ ^[0-9]{1,5}$ ]] || (( 10#$index_recheck > 86400 )); then
    printf 'Invalid acquisition CPU, worker or index setting\n' >&2
    exit 2
fi
for path in "$playlist" "$queue" "$music"; do
    if [[ "$path" == *','* || "$path" == *$'\n'* ]]; then
        printf 'Unsupported mount path\n' >&2
        exit 2
    fi
done
test -f "$playlist"
if [[ ! -v ACQUISITION_NETWORK_BUDGET ]]; then
    mkdir -p -- "$queue" "$music"
fi
queue_target=/queue
if [[ -n "${ACQUISITION_CATALOGUE_QUEUE_ID:-}" ]]; then
    [[ "$ACQUISITION_CATALOGUE_QUEUE_ID" =~ ^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$ ]]
    [[ "${queue##*/}" == "$ACQUISITION_CATALOGUE_QUEUE_ID" ]]
    queue_target="/queue-$ACQUISITION_CATALOGUE_QUEUE_ID"
fi
mounts=(--mount "type=bind,src=$playlist,dst=/input/playlist.txt,readonly"
        --mount "type=bind,src=$queue,dst=$queue_target"
        --mount "type=bind,src=$music,dst=/music")
options=(--output-dir /music --queue-dir "$queue_target" --normalize-numbered --workers "$workers"
         --index-recheck-seconds "$index_recheck")
if [[ "${ACQUISITION_AUTO_DURATIONS:-0}" == 1 && -z "${ACQUISITION_EXPAND_SOURCE:-}" ]]; then
    options+=(--auto-durations)
fi
if [[ -n "${ACQUISITION_EXPAND_SOURCE:-}" ]]; then
    source_queue=$(realpath -e -- "$ACQUISITION_EXPAND_SOURCE")
    [[ "$source_queue" != *','* && "$source_queue" != *$'\n'* ]]
    [[ "$source_queue" != "$queue" ]]
    test -f "$source_queue/queue.json"
    mounts+=(--mount "type=bind,src=$source_queue,dst=/source-queue,readonly")
    options+=(--expand-missing-from /source-queue --candidate-limit "${ACQUISITION_CANDIDATE_LIMIT:-3}")
fi
container_options=()
if [[ -n "${ACQUISITION_VAULT_INDEX+x}${ACQUISITION_VAULT_OWNER+x}" ]]; then
    : "${ACQUISITION_VAULT_INDEX:?Set the operator publication index}"
    : "${ACQUISITION_VAULT_OWNER:?Set the matching owner UUID}"
    index=$(realpath -e -- "$ACQUISITION_VAULT_INDEX")
    [[ "$index" == "$ACQUISITION_VAULT_INDEX" && "$index" != *','* && "$index" != *$'\n'* ]]
    [[ "$index/" != "$music/"* && "$index/" != "$queue/"* ]]
    [[ "$music/" != "$index/"* && "$queue/" != "$index/"* && "$index" != / ]]
    test -f "$index/owner.json"
    mounts+=(--mount "type=bind,src=$index,dst=/published,readonly")
    container_options+=(--env ACQUISITION_VAULT_INDEX=/published --env ACQUISITION_VAULT_OWNER)
fi
# Use Docker's default profile unless an operator supplies a local profile.
if [[ -n "${ACQUISITION_SECCOMP:-}" ]]; then
    seccomp=$(realpath -e -- "$ACQUISITION_SECCOMP")
    test -f "$seccomp"
    container_options+=(--security-opt "seccomp=$seccomp")
fi
if [[ -n "${ACQUISITION_CONTAINER_NAME:-}" ]]; then
    container_options+=(--name "$ACQUISITION_CONTAINER_NAME")
fi
for provider in HITMO YOUTUBE SOUNDCLOUD BANDCAMP; do
    variable="ACQUISITION_ENABLE_${provider}"
    default=1
    if [[ "$provider" == YOUTUBE ]]; then default=0; fi
    enabled=${!variable:-$default}
    if [[ "$enabled" != 0 && "$enabled" != 1 ]]; then
        printf 'Source enable settings must be 0 or 1\n' >&2
        exit 2
    fi
    flag=${provider,,}
    if [[ "$provider" == YOUTUBE ]]; then flag=yt-dlp; fi
    if [[ "$enabled" == 1 ]]; then
        options+=("--$flag-rights-confirmed")
        if [[ "$provider" == SOUNDCLOUD || "$provider" == BANDCAMP ]]; then
            options+=("--enable-$flag")
        fi
    elif [[ "$provider" == HITMO || "$provider" == YOUTUBE ]]; then
        options+=("--disable-$flag")
    fi
done
if [[ -n "${ACQUISITION_JAMENDO_ID:-}" ]]; then
    secret=$(realpath -e -- "$ACQUISITION_JAMENDO_ID")
    test -f "$secret"
    [[ "$secret" != *','* && "$secret" != *$'\n'* ]]
    mounts+=(--mount "type=bind,src=$secret,dst=/run/secrets/jamendo-client-id,readonly")
    options+=(--jamendo-client-id-file /run/secrets/jamendo-client-id)
else
    options+=(--disable-jamendo)
fi
if [[ -n "${ACQUISITION_YANDEX_TOKEN:-}" ]]; then
    yandex_token=$(realpath -e -- "$ACQUISITION_YANDEX_TOKEN")
    test -f "$yandex_token"
    [[ "$yandex_token" != *','* && "$yandex_token" != *$'\n'* ]]
    mounts+=(--mount "type=bind,src=$yandex_token,dst=/run/secrets/yandex-token,readonly")
    options+=(--yandex-token-file /run/secrets/yandex-token --yandex-rights-confirmed)
fi
# Enabling a direct HTTP source alone must never confirm the operator's rights.
IFS=',' read -ra declared <<< "${ACQUISITION_AUTHORIZED_SOURCES:-}"
for provider in zvyki zvukofon lightaudio morsmusic; do
    variable="ACQUISITION_ENABLE_${provider^^}"
    enabled=${!variable:-0}
    [[ "$enabled" == 0 || "$enabled" == 1 ]] || exit 2
    [[ "$enabled" == 1 ]] || continue
    for source in "${declared[@]}"; do
        if [[ "$source" =~ ^[[:space:]]*$provider[[:space:]]*$ ]]; then
            options+=("--enable-$provider" "--$provider-rights-confirmed")
            break
        fi
    done
done
for catalog_name in NORMALIZATION SOURCE; do
    variable="ACQUISITION_${catalog_name}_CATALOG"
    if [[ -n "${!variable:-}" ]]; then
        catalog=$(realpath -e -- "${!variable}")
        test -f "$catalog"
        [[ "$catalog" != *','* && "$catalog" != *$'\n'* ]]
        target="/catalog/${catalog_name,,}-catalog.json"
        mounts+=(--mount "type=bind,src=$catalog,dst=$target,readonly")
        options+=("--${catalog_name,,}-catalog" "$target")
    fi
done
if [[ -n "${ACQUISITION_SOUNDCLOUD_CLIENT_ID:-}" ]]; then
    client_id_file=$(realpath -e -- "$ACQUISITION_SOUNDCLOUD_CLIENT_ID")
    test -f "$client_id_file"
    [[ "$client_id_file" != *','* && "$client_id_file" != *$'\n'* ]]
    mounts+=(--mount "type=bind,src=$client_id_file,dst=/run/secrets/soundcloud-client-id,readonly")
    options+=(--soundcloud-client-id-file /run/secrets/soundcloud-client-id)
fi
if [[ -n "${ACQUISITION_PROXY_PROVIDERS:-}" ]]; then
    : "${ACQUISITION_XRAY_BINARY:?Set the existing Xray binary path}"
    : "${ACQUISITION_XRAY_CONFIG:?Set the existing Xray config path}"
    xray_binary=$(realpath -e -- "$ACQUISITION_XRAY_BINARY")
    xray_config=$(realpath -e -- "$ACQUISITION_XRAY_CONFIG")
    test -x "$xray_binary"
    test -f "$xray_config"
    for path in "$xray_binary" "$xray_config"; do
        [[ "$path" != *','* && "$path" != *$'\n'* ]]
    done
    mounts+=(--mount "type=bind,src=$xray_binary,dst=/opt/xray/xray,readonly"
             --mount "type=bind,src=$xray_config,dst=/run/secrets/xray-config.json,readonly")
    options+=(--xray-binary /opt/xray/xray --xray-config /run/secrets/xray-config.json
              --xray-proxy-url "${ACQUISITION_XRAY_PROXY_URL:-socks5h://127.0.0.1:10808}"
              --xray-startup-timeout "${ACQUISITION_XRAY_STARTUP_TIMEOUT:-15}"
              --xray-idle-timeout "${ACQUISITION_XRAY_IDLE_TIMEOUT:-60}"
              --xray-stop-timeout "${ACQUISITION_XRAY_STOP_TIMEOUT:-5}")
    IFS=',' read -ra proxy_providers <<< "$ACQUISITION_PROXY_PROVIDERS"
    for provider in "${proxy_providers[@]}"; do
        case "$provider" in
            yt_dlp|yt-dlp) options+=(--yt-dlp-requires-proxy) ;;
            soundcloud|bandcamp|jamendo) options+=("--$provider-requires-proxy") ;;
            *) printf 'Unsupported proxy provider\n' >&2; exit 2 ;;
        esac
    done
    # Optional geo assets, kept separate from the configuration and never modified.
    if [[ -n "${ACQUISITION_XRAY_ASSETS:-}" ]]; then
        xray_assets=$(realpath -e -- "$ACQUISITION_XRAY_ASSETS")
        test -d "$xray_assets"
        [[ "$xray_assets" != *','* && "$xray_assets" != *$'\n'* ]]
        mounts+=(--mount "type=bind,src=$xray_assets,dst=/usr/local/share/xray,readonly")
        container_options+=(--env XRAY_LOCATION_ASSET=/usr/local/share/xray)
    fi
fi
if [[ -v ACQUISITION_NETWORK_BUDGET ]]; then
    # SQLite must create its journal beside the database. Share only this private directory.
    budget=$ACQUISITION_NETWORK_BUDGET
    invalid_budget() {
        printf 'Invalid acquisition network budget directory\n' >&2
        # Configuration failure. Preserve the catalogue job until the operator fixes it.
        exit 78
    }
    [[ "$budget" == /* && "$budget" != / && "$budget" != *[,\"]* &&
       "$budget" != *[[:cntrl:]]* && "$budget" == "$(realpath -e -- "$budget" 2>/dev/null)" &&
       -d "$budget" && -w "$budget" && -x "$budget" &&
       "${ACQUISITION_UID:-$EUID}" == "$EUID" &&
       "$(stat -c '%u:%a' -- "$budget")" == "$EUID:700" ]] || invalid_budget
    # All mount sources above are canonical and reject commas. Reject overlap both ways,
    # including a database below the output tree or a second bind exposing the same path.
    for mount in "${mounts[@]}"; do
        [[ "$mount" == type=bind,src=* ]] || continue
        host_path=${mount#type=bind,src=}
        host_path=${host_path%%,*}
        [[ "$budget/" != "${host_path%/}/"* && "$host_path/" != "$budget/"* ]] || invalid_budget
    done
    [[ -f "$budget/budget.sqlite3" && "${seccomp:-}" != "$budget/"* ]] || invalid_budget
    (
        shopt -s dotglob nullglob
        for file in "$budget"/*; do
            case "${file##*/}" in
                budget.sqlite3|budget.sqlite3-journal|budget.sqlite3-wal|budget.sqlite3-shm) ;;
                *) invalid_budget ;;
            esac
            if [[ ! -f "$file" || -L "$file" || ! -r "$file" || ! -w "$file" ||
                  "$(stat -c '%u:%h:%a' -- "$file" 2>/dev/null)" != "$EUID:1:600" ]]; then
                # Another connection may have closed and removed its sidecars.
                [[ "$file" != "$budget/budget.sqlite3" && ! -e "$file" && ! -L "$file" ]] ||
                    invalid_budget
            fi
        done
    )
    mounts+=(--mount "type=bind,src=$budget,dst=/network-budget")
    container_options+=(--env ACQUISITION_NETWORK_BUDGET=/network-budget)
    # Older images reject this flag before a transfer, instead of ignoring the environment.
    options+=(--require-network-budget-v1)
    # Do not create the queue or music tree inside the budget directory on rejected input.
    mkdir -p -- "$queue" "$music"
fi
exec docker run --rm --init \
    --user "${ACQUISITION_UID:-$(id -u)}:${ACQUISITION_GID:-$(id -g)}" \
    --read-only --tmpfs /tmp:size=1g,mode=1777 --cap-drop ALL \
    --security-opt no-new-privileges:true \
    --pids-limit 256 --memory 2g --cpus "$cpus" --env HOME=/tmp \
    "${container_options[@]}" "${mounts[@]}" \
    "$ACQUISITION_IMAGE" /input/playlist.txt "${options[@]}" "$@"
