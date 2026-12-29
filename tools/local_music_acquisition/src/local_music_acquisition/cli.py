"""Command-line entry point for the portable local acquisition package."""

from __future__ import annotations

import argparse
import json
import signal
import sys
import threading
from collections.abc import Callable, Sequence
from contextlib import ExitStack
from pathlib import Path

from . import network_budget
from .orchestrator import PlaylistDownloadError, download_playlist
from .providers.base import HTTP_SOURCES, SOURCE_ORDERS, AcquisitionProvider, queue_source_order
from .providers.direct_http import DirectHttpProvider
from .providers.hitmo_provider import HitmoProvider
from .providers.jamendo_provider import JamendoProvider
from .providers.music_sites import BandcampProvider, SoundCloudProvider
from .providers.yandex_provider import YandexProvider
from .providers.yt_dlp import YtDlpProvider
from .source_catalog import SourceCatalog
from .xray import XrayConfig, XrayError, XrayManager


def _bounded_integer(minimum: int, maximum: int) -> Callable[[str], int]:
    def parse(value: str) -> int:
        try:
            parsed = int(value)
        except ValueError as error:
            raise argparse.ArgumentTypeError("must be an integer") from error
        if not minimum <= parsed <= maximum:
            raise argparse.ArgumentTypeError(f"must be between {minimum} and {maximum}")
        return parsed

    return parse


def _parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description=(
            "Download an authorized TXT playlist through Jamendo, Hitmo, yt-dlp, "
            "optional SoundCloud, Bandcamp, Yandex and direct HTTP providers."
        )
    )
    parser.add_argument("input", type=Path, help="UTF-8 or CP1251 TXT playlist.")
    parser.add_argument("--output-dir", required=True, type=Path)
    parser.add_argument("--jamendo-client-id-file", type=Path)
    parser.add_argument("--disable-jamendo", action="store_true")
    parser.add_argument("--jamendo-limit", type=_bounded_integer(1, 50), default=10)
    parser.add_argument("--jamendo-timeout", type=_bounded_integer(5, 15), default=10)
    parser.add_argument("--disable-hitmo", action="store_true")
    parser.add_argument(
        "--hitmo-cdp-endpoint", help="Opt into legacy browser transfers via loopback CDP."
    )
    parser.add_argument("--hitmo-timeout", type=float, default=45.0)
    parser.add_argument("--hitmo-rights-confirmed", action="store_true")
    for name in HTTP_SOURCES:
        parser.add_argument(f"--enable-{name}", action="store_true")
        parser.add_argument(f"--{name}-rights-confirmed", action="store_true")
    parser.add_argument(
        "--hitmo-with-soundcloud",
        action="store_true",
        help="Use only Hitmo followed by SoundCloud. Both rights flags are required.",
    )
    parser.add_argument("--disable-yt-dlp", action="store_true")
    parser.add_argument("--yt-dlp-timeout", type=float, default=90.0)
    parser.add_argument("--yt-dlp-rights-confirmed", action="store_true")
    for site in ("soundcloud", "bandcamp"):
        parser.add_argument(f"--enable-{site}", action="store_true")
        parser.add_argument(f"--{site}-timeout", type=float, default=120.0)
        parser.add_argument(f"--{site}-rights-confirmed", action="store_true")
    parser.add_argument("--soundcloud-client-id-file", type=Path)
    for provider in ("yt-dlp", "soundcloud", "bandcamp", "jamendo"):
        parser.add_argument(f"--{provider}-requires-proxy", action="store_true")
    parser.add_argument("--xray-binary", type=Path, default=Path("/usr/local/bin/xray"))
    parser.add_argument("--xray-config", type=Path, default=Path("/usr/local/etc/xray/config.json"))
    parser.add_argument("--xray-proxy-url", default="socks5h://127.0.0.1:10808")
    parser.add_argument("--xray-startup-timeout", type=float, default=15.0)
    parser.add_argument("--xray-idle-timeout", type=float, default=60.0)
    parser.add_argument("--xray-stop-timeout", type=float, default=5.0)
    parser.add_argument(
        "--yandex-token-file",
        type=Path,
        help="Enable the Yandex contour using a protected OAuth token file.",
    )
    parser.add_argument("--yandex-quality", choices=("low", "normal", "lossless"), default="normal")
    parser.add_argument("--yandex-timeout", type=_bounded_integer(5, 30), default=10)
    parser.add_argument("--yandex-rights-confirmed", action="store_true")
    parser.add_argument("--max-mib", type=_bounded_integer(1, 1024), default=200)
    parser.add_argument("--normalize-numbered", action="store_true")
    parser.add_argument(
        "--normalization-catalog",
        type=Path,
        help="Reviewed corrections; defaults to output-dir/normalization-catalog.json.",
    )
    parser.add_argument("--workers", type=_bounded_integer(1, 4), default=1)
    parser.add_argument(
        "--source-catalog",
        type=Path,
        help="Reviewed recording links; defaults to output-dir/source-catalog.json.",
    )
    parser.add_argument(
        "--continue-on-provider-failure",
        action="store_true",
        help="Continue to the next contour after a bounded terminal provider failure.",
    )
    parser.add_argument("--provider-failure-threshold", type=_bounded_integer(1, 100), default=2)
    parser.add_argument("--queue-dir", type=Path, help="Use a durable per-track server queue.")
    parser.add_argument("--require-network-budget-v1", action="store_true", help=argparse.SUPPRESS)
    parser.add_argument("--source-order", choices=SOURCE_ORDERS, default="ordered")
    parser.add_argument(
        "--auto-durations",
        action="store_true",
        help="Look up missing durations via Apple's song catalog for new queues.",
    )
    parser.add_argument("--queue-max-attempts", type=_bounded_integer(1, 10), default=3)
    parser.add_argument("--queue-retry-seconds", type=_bounded_integer(1, 3600), default=60)
    parser.add_argument("--index-recheck-seconds", type=_bounded_integer(0, 86400), default=86400)
    parser.add_argument(
        "--hitmo-concurrency",
        type=_bounded_integer(1, 2),
        help="Simultaneous independent Hitmo HTTP tracks in a standard queue (default: 2).",
    )
    parser.add_argument("--yt-dlp-concurrency", type=_bounded_integer(1, 2), default=1)
    parser.add_argument("--soundcloud-concurrency", type=_bounded_integer(1, 2), default=1)
    parser.add_argument("--miss-cache-ttl-seconds", type=_bounded_integer(0, 86400), default=0)
    parser.add_argument(
        "--expand-missing-from",
        type=Path,
        help="Read unsuccessful parents and acquire related identities in a separate queue.",
    )
    parser.add_argument("--candidate-limit", type=_bounded_integer(1, 3), default=3)
    parser.add_argument("--expansion-parent-limit", type=_bounded_integer(1, 10000), default=10000)
    parser.add_argument("--expansion-parent-key", action="append", default=[])
    parser.add_argument(
        "--check-runtime",
        action="store_true",
        help="Check local prerequisites without downloading.",
    )
    return parser


def main(arguments: Sequence[str] | None = None) -> int:
    arguments = list(sys.argv[1:] if arguments is None else arguments)
    if arguments and arguments[0] == "soundcloud-client-id":
        from .source_client import main as client_main

        return client_main(arguments[1:])
    if arguments and arguments[0] == "queue":
        from .queue_cli import main as queue_main

        return queue_main(arguments[1:])
    resources = ExitStack()
    cleanup_failed = False
    try:
        options = _parser().parse_args(arguments)
        if options.source_order != "ordered" and (
            options.queue_dir is None
            or options.expand_missing_from
            or options.hitmo_with_soundcloud
        ):
            raise PlaylistDownloadError("source_order_requires_standard_queue")
        if options.auto_durations and (options.queue_dir is None or options.expand_missing_from):
            raise PlaylistDownloadError("auto_durations_requires_standard_queue")
        if options.hitmo_with_soundcloud:
            if (
                options.disable_hitmo
                or options.enable_bandcamp
                or any(getattr(options, f"enable_{name}") for name in HTTP_SOURCES)
                or options.yandex_token_file
                or options.jamendo_client_id_file
                or options.yt_dlp_requires_proxy
                or options.jamendo_requires_proxy
            ):
                raise PlaylistDownloadError("hitmo_soundcloud_provider_conflict")
            options.disable_jamendo = options.disable_yt_dlp = options.enable_soundcloud = True
        if options.require_network_budget_v1 and not network_budget.enabled():
            raise PlaylistDownloadError("network_budget_unavailable")
        if network_budget.enabled():
            if options.queue_dir is None or options.expand_missing_from is not None:
                raise PlaylistDownloadError("network_budget_requires_standard_queue")
            if not options.disable_hitmo and options.hitmo_cdp_endpoint is not None:
                raise PlaylistDownloadError("network_budget_unsupported_transfer")
            try:
                resources.enter_context(network_budget.session())
            except network_budget.BudgetUnavailable as error:
                raise PlaylistDownloadError("network_budget_unavailable") from error
        if options.queue_dir is None and (
            options.miss_cache_ttl_seconds
            or options.hitmo_concurrency == 2
            or options.yt_dlp_concurrency != 1
            or options.soundcloud_concurrency != 1
        ):
            raise PlaylistDownloadError("performance_options_require_queue")
        http_queue = (
            options.queue_dir is not None
            and not options.disable_hitmo
            and options.hitmo_cdp_endpoint is None
            and options.expand_missing_from is None
        )
        if options.hitmo_concurrency == 2 and not http_queue:
            raise PlaylistDownloadError("hitmo_concurrency_requires_http_queue")
        if options.hitmo_concurrency is None:
            options.hitmo_concurrency = min(2, options.workers) if http_queue else 1
        enabled_http = [name for name in HTTP_SOURCES if getattr(options, f"enable_{name}")]
        for name in enabled_http:
            if not options.check_runtime and not getattr(options, f"{name}_rights_confirmed"):
                raise PlaylistDownloadError(f"{name}_rights_confirmation_required")
        catalog = options.normalization_catalog
        if catalog is None and (options.output_dir / "normalization-catalog.json").is_file():
            catalog = options.output_dir / "normalization-catalog.json"
        source_path = options.source_catalog
        if source_path is None and (options.output_dir / "source-catalog.json").is_file():
            source_path = options.output_dir / "source-catalog.json"
        sources = SourceCatalog(source_path)
        if options.check_runtime:
            from .preflight import check_runtime

            report = check_runtime(options)
            report["source_catalog"] = sources.summary()
            print(json.dumps(report, sort_keys=True))
            return 0
        providers: list[AcquisitionProvider] = []
        rights: set[str] = set()
        xray = None
        if any(
            getattr(options, f"{name}_requires_proxy")
            for name in ("yt_dlp", "soundcloud", "bandcamp", "jamendo")
        ):
            xray = XrayManager(
                XrayConfig(
                    binary=options.xray_binary,
                    config=options.xray_config,
                    proxy_url=options.xray_proxy_url,
                    startup_timeout=options.xray_startup_timeout,
                    idle_timeout=options.xray_idle_timeout,
                    stop_timeout=options.xray_stop_timeout,
                )
            )
        if not options.disable_jamendo:
            if options.jamendo_client_id_file is None:
                raise PlaylistDownloadError("jamendo_client_id_file_required")
            providers.append(
                JamendoProvider(
                    options.jamendo_client_id_file,
                    limit=options.jamendo_limit,
                    timeout_seconds=options.jamendo_timeout,
                    media_route=xray if options.jamendo_requires_proxy else None,
                    max_bytes=options.max_mib * 1024 * 1024,
                )
            )
        if not options.disable_hitmo:
            providers.append(
                HitmoProvider(
                    cdp_endpoint=options.hitmo_cdp_endpoint,
                    timeout_seconds=options.hitmo_timeout,
                    max_bytes=options.max_mib * 1024 * 1024,
                )
            )
            if options.hitmo_rights_confirmed:
                rights.add("hitmo")
        if not options.disable_yt_dlp:
            providers.append(
                YtDlpProvider(
                    timeout_seconds=options.yt_dlp_timeout,
                    max_bytes=options.max_mib * 1024 * 1024,
                    source_catalog=sources,
                    requires_proxy=options.yt_dlp_requires_proxy,
                    xray=xray,
                )
            )
            if options.yt_dlp_rights_confirmed:
                rights.add("yt_dlp")
        for site, provider_type in (
            ("soundcloud", SoundCloudProvider),
            ("bandcamp", BandcampProvider),
        ):
            if getattr(options, f"enable_{site}"):
                providers.append(
                    provider_type(
                        timeout_seconds=getattr(options, f"{site}_timeout"),
                        max_bytes=options.max_mib * 1024 * 1024,
                        source_catalog=sources,
                        client_id_file=options.soundcloud_client_id_file
                        if site == "soundcloud"
                        else None,
                        requires_proxy=getattr(options, f"{site}_requires_proxy"),
                        xray=xray,
                    )
                )
                if getattr(options, f"{site}_rights_confirmed"):
                    rights.add(site)
        if options.yandex_token_file is not None:
            providers.append(
                YandexProvider(
                    options.yandex_token_file,
                    quality=options.yandex_quality,
                    timeout_seconds=options.yandex_timeout,
                    max_bytes=options.max_mib * 1024 * 1024,
                )
            )
            if options.yandex_rights_confirmed:
                rights.add("yandex")
        for name in enabled_http:
            providers.append(
                DirectHttpProvider(
                    name,
                    rights_confirmed=getattr(options, f"{name}_rights_confirmed"),
                    max_bytes=options.max_mib * 1024 * 1024,
                )
            )
            rights.add(name)
        if options.queue_dir is not None:
            order = queue_source_order(provider.name for provider in providers)
            providers.sort(key=lambda provider: order.index(provider.name))
        stop = threading.Event()
        if threading.current_thread() is threading.main_thread():
            for signum in (signal.SIGINT, signal.SIGTERM):
                previous = signal.signal(signum, lambda *_args: stop.set())
                resources.callback(signal.signal, signum, previous)
        if xray is not None:
            resources.callback(xray.close)
        if options.expand_missing_from is not None:
            from .expansion import run_expansion

            if options.queue_dir is None:
                raise PlaylistDownloadError("expansion_queue_required")
            summary = run_expansion(
                options.expand_missing_from,
                options.queue_dir,
                options.output_dir,
                providers=tuple(providers),
                rights_confirmed=frozenset(rights),
                stop=stop,
                candidate_limit=options.candidate_limit,
                parent_limit=options.expansion_parent_limit,
                parent_keys=tuple(options.expansion_parent_key),
                normalization_catalog=catalog,
                workers=options.workers,
                max_bytes=options.max_mib * 1024 * 1024,
                index_recheck_seconds=options.index_recheck_seconds,
                retry_seconds=options.queue_retry_seconds,
            )
        elif options.queue_dir is not None:
            from .provider_cache import cache_namespace
            from .queue import enqueue, run_queue

            namespace = None
            if options.miss_cache_ttl_seconds:
                inputs = [
                    path
                    for path in (
                        source_path,
                        catalog,
                        options.jamendo_client_id_file,
                        options.soundcloud_client_id_file,
                        options.yandex_token_file,
                        options.xray_config if xray is not None else None,
                    )
                    if path is not None
                ]
                namespace = cache_namespace(
                    {
                        "providers": [provider.name for provider in providers],
                        "jamendo_limit": options.jamendo_limit,
                        "yandex_quality": options.yandex_quality,
                        "max_mib": options.max_mib,
                        "proxy": [
                            provider.name
                            for provider in providers
                            if getattr(provider, "requires_proxy", False)
                        ],
                    },
                    inputs,
                )

            enqueue(
                options.input,
                options.queue_dir,
                options.output_dir,
                normalize=options.normalize_numbered,
                normalization_catalog=catalog,
                auto_durations=options.auto_durations,
                stop=stop,
            )
            if options.soundcloud_concurrency == 1 and not options.disable_hitmo:
                for provider in providers:
                    if isinstance(provider, SoundCloudProvider) and provider.name in rights:
                        resources.enter_context(provider.warm_standby())
            summary = run_queue(
                options.queue_dir,
                providers=tuple(providers),
                rights_confirmed=frozenset(rights),
                max_workers=options.workers,
                max_attempts=options.queue_max_attempts,
                retry_seconds=options.queue_retry_seconds,
                max_bytes=options.max_mib * 1024 * 1024,
                stop=stop,
                index_recheck_seconds=options.index_recheck_seconds,
                provider_concurrency={
                    provider.name: getattr(options, f"{provider.name}_concurrency", 1)
                    for provider in providers
                },
                miss_cache_ttl_seconds=options.miss_cache_ttl_seconds,
                miss_cache_namespace=namespace,
                source_order=options.source_order,
            )
        else:
            from .queue import StandaloneDownloadProvider

            summary = download_playlist(
                options.input,
                options.output_dir,
                providers=tuple(
                    StandaloneDownloadProvider(provider, options.max_mib * 1024 * 1024)
                    for provider in providers
                ),
                rights_confirmed=frozenset(rights),
                normalize_numbered=options.normalize_numbered,
                normalization_catalog=catalog,
                max_workers=options.workers,
                continue_on_provider_failure=options.continue_on_provider_failure,
                provider_failure_threshold=options.provider_failure_threshold,
                stop=stop,
            )
    except (PlaylistDownloadError, RuntimeError, ValueError, OSError) as error:
        code = "queue_filesystem_unavailable" if isinstance(error, OSError) else str(error)
        print(json.dumps({"error": code}, sort_keys=True), file=sys.stderr)
        # EX_CONFIG is distinct from a failed provider pass or an empty catalogue result.
        return 78 if code.startswith("network_budget_") else 2
    finally:
        try:
            resources.close()
        except XrayError as error:
            print(json.dumps({"error": str(error)}), file=sys.stderr)
            cleanup_failed = True
    if cleanup_failed:
        return 2
    print(json.dumps(summary, ensure_ascii=False, sort_keys=True))
    if options.expand_missing_from is not None:
        return 0 if summary["paused"] or summary["remaining_parents"] == 0 else 75
    if options.queue_dir is not None:
        if summary.get("paused", False):
            return 0
        if summary["state"] != "finished":
            return 75
        return (
            1
            if any(summary[key] for key in ("failed", "not_found", "needs_review", "malformed"))
            else 0
        )
    return 0 if summary["failed"] == 0 else 1
