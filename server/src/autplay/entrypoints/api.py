"""FastAPI application factory and CPU-only API process entrypoint."""

from __future__ import annotations

import argparse
import asyncio
import json
import sys
from collections.abc import AsyncIterator, Iterator, Sequence
from contextlib import asynccontextmanager, contextmanager, nullcontext, suppress
from dataclasses import asdict
from typing import Any, Final

import uvicorn
from fastapi import APIRouter, FastAPI, Request
from sqlalchemy.orm import Session, sessionmaker
from starlette.concurrency import run_in_threadpool
from starlette.responses import JSONResponse, Response

from autplay.adapters.artist_release_sources import ArtistReleaseSources
from autplay.adapters.postgresql.admin_users import SqlAlchemyAdminUsers
from autplay.adapters.postgresql.artist_onboarding import ArtistOnboarding
from autplay.adapters.postgresql.artist_portrait_overrides import ArtistPortraitOverrides
from autplay.adapters.postgresql.diagnostic_history import PostgresDiagnosticStore
from autplay.adapters.postgresql.media_source import SystemElapsedClock
from autplay.adapters.postgresql.media_source_runtime import MediaSourceDatabaseRuntime
from autplay.adapters.postgresql.online_playback import OnlinePlaybackService
from autplay.adapters.postgresql.readiness import (
    PostgreSQLReadinessProbe,
    ReadinessProbe,
    ReadinessResult,
)
from autplay.adapters.postgresql.resource_policy import SqlAlchemyResourcePolicyUnitOfWorkFactory
from autplay.adapters.postgresql.runtime_database import create_runtime_engine
from autplay.adapters.postgresql.service_control import ServiceAuthorizations
from autplay.adapters.postgresql.sync_binding_v2 import BindingDatabaseRuntime
from autplay.adapters.postgresql.wave_answers import WaveAnswers
from autplay.adapters.public_music_search import MusicBrainzDiscoveryProvider
from autplay.application.acquisition_control import AcquisitionControlService
from autplay.application.admin_deletion import AdminDeletionService
from autplay.application.artist_release_index import ArtistReleaseIndex
from autplay.application.artist_subscriptions import ArtistSubscriptions
from autplay.application.auth import AuthService
from autplay.application.backup_control import (
    BackupControlService,
    parse_backup_targets,
)
from autplay.application.catalog_downloads import CatalogDownloads
from autplay.application.catalogue_context import CatalogueContextService
from autplay.application.discovery_automation import DiscoveryAutomationService
from autplay.application.external_collections import ExternalCollections
from autplay.application.follow_admin import FollowAdmin
from autplay.application.guest_room import GuestRoomService
from autplay.application.internet_music import InternetMusicService
from autplay.application.music_account_reset import MusicAccountReset
from autplay.application.music_discovery import MusicDiscoveryService
from autplay.application.playlist_shares import PlaylistShares
from autplay.application.profile_pairing import ProfilePairingService
from autplay.application.public_access import PublicAccessService
from autplay.application.resource_policy import ResourcePolicyService
from autplay.application.shared_acquisition import SharedAcquisition
from autplay.application.sona_collection import SonaCollectionService
from autplay.application.track_metadata import TrackMetadataService
from autplay.application.training_consent import TrainingConsentService
from autplay.application.vault_integrity import VaultIntegrityService
from autplay.application.vault_integrity_jobs import VaultIntegrityJobs
from autplay.application.vault_name_jobs import VaultNameJobs
from autplay.application.web_admin import WebAdminService
from autplay.domain.auth import Principal
from autplay.domain.resource_admission import ResourceAdmissionError
from autplay.entrypoints.account_deletion_http import create_account_deletion_router
from autplay.entrypoints.account_recovery_http import create_account_recovery_router
from autplay.entrypoints.acquisition_control_http import create_acquisition_control_router
from autplay.entrypoints.admin_users_http import create_admin_users_router
from autplay.entrypoints.admin_web_http import (
    AdminCommandsHttp,
    AdminViewsHttp,
    Renderer,
    create_admin_web_router,
)
from autplay.entrypoints.artist_onboarding_http import artist_onboarding_router
from autplay.entrypoints.auth_http import bearer_authentication, create_auth_router
from autplay.entrypoints.backup_control_http import create_backup_control_router
from autplay.entrypoints.catalog_composition import CatalogRuntime
from autplay.entrypoints.catalog_view_http import (
    CatalogViewDatabaseRuntime,
    CatalogViewIngressMiddleware,
    create_catalog_view_router,
)
from autplay.entrypoints.composition import (
    build_account_deletion_service,
    build_account_recovery_service,
    build_admin_command_service,
    build_admin_view_service,
    build_auth_service,
    build_bulk_discovery_service,
    build_device_admission_v2_service,
    build_device_compatibility_service,
    build_device_deletion_v2_service,
    build_device_profile_v2_service,
    build_device_recovery_v2_service,
    build_device_self_v2_service,
    build_discovery_automation_service,
    build_guest_room_service,
    build_import_service,
    build_library_service,
    build_manual_discovery_service,
    build_media_source_authenticator,
    build_media_source_service,
    build_portable_account_service,
    build_profile_pairing_service,
    build_public_access_service,
    build_recommendation_service,
    build_self_device_pairing_service,
    build_social_service,
    build_stream_lookup,
    build_sync_binding_authenticator,
    build_sync_binding_v2_service,
    build_sync_service,
    build_training_consent_service,
    build_vault_http_service,
    build_wave_service,
    build_web_admin_service,
    build_web_passkey_service,
)
from autplay.entrypoints.device_admission_http import create_device_admission_router
from autplay.entrypoints.device_admission_v2_http import create_device_admission_v2_router
from autplay.entrypoints.device_admission_web import DeviceAdmissionWebAdapter
from autplay.entrypoints.device_compatibility_http import create_device_compatibility_router
from autplay.entrypoints.device_deletion_v2_http import create_device_deletion_v2_router
from autplay.entrypoints.device_portable_v2_http import (
    build_device_portable_v2_service,
    create_device_portable_v2_router,
)
from autplay.entrypoints.device_profile_v2_http import create_device_profile_v2_router
from autplay.entrypoints.device_recovery_v2_http import create_device_recovery_v2_router
from autplay.entrypoints.device_self_v2_http import create_device_self_v2_router
from autplay.entrypoints.discovery_admin_http import (
    ManualDiscoveryHttp,
    create_discovery_admin_router,
)
from autplay.entrypoints.discovery_automation_api import (
    create_discovery_automation_api_router,
)
from autplay.entrypoints.discovery_automation_http import create_discovery_automation_router
from autplay.entrypoints.external_collection_http import external_collection_router
from autplay.entrypoints.guest_room_http import create_guest_room_router
from autplay.entrypoints.import_http import ImportHttpService, create_import_router
from autplay.entrypoints.library_http import LibraryQueryService, create_library_router
from autplay.entrypoints.media_source_http import (
    MediaSourceIngressMiddleware,
    create_media_source_router,
)
from autplay.entrypoints.metadata_http import create_metadata_router
from autplay.entrypoints.music_account_reset_http import create_music_account_reset_router
from autplay.entrypoints.music_catalogue_context_http import create_catalogue_context_router
from autplay.entrypoints.music_discovery_http import create_music_discovery_router
from autplay.entrypoints.music_http import create_music_router
from autplay.entrypoints.music_share_http import create_music_share_router
from autplay.entrypoints.network_diagnostics_http import network_diagnostics_router
from autplay.entrypoints.online_playback_http import create_online_playback_router
from autplay.entrypoints.playlist_share_http import create_playlist_share_router
from autplay.entrypoints.portable_account_http import create_portable_account_router
from autplay.entrypoints.privacy_deletion import DeletionEvidenceRuntime
from autplay.entrypoints.profile_pairing_http import create_profile_pairing_router
from autplay.entrypoints.public_access_http import (
    build_exact_proxy_source_resolver,
    create_public_access_router,
)
from autplay.entrypoints.recommendation_http import (
    RecommendationHttpService,
    create_recommendation_router,
)
from autplay.entrypoints.resource_admission_http import create_resource_admission_router
from autplay.entrypoints.resource_composition import ResourceIoRuntime
from autplay.entrypoints.resource_policy_web_http import create_resource_policy_web_router
from autplay.entrypoints.self_device_pairing_http import create_self_device_pairing_router
from autplay.entrypoints.social_http import create_social_router
from autplay.entrypoints.sync_binding_v2_http import (
    SyncBindingV2IngressMiddleware,
    create_sync_binding_v2_router,
)
from autplay.entrypoints.sync_http import create_sync_router
from autplay.entrypoints.training_consent_http import create_training_consent_router
from autplay.entrypoints.vault_http import AdmittedUploadService, UploadService, create_vault_router
from autplay.entrypoints.wave_answers_http import wave_answers_router
from autplay.entrypoints.wave_http import WaveBroadcaster, create_wave_router
from autplay.entrypoints.wave_share_http import create_wave_share_router
from autplay.entrypoints.web_passkey_http import create_web_passkey_router
from autplay.ports.music_discovery import MusicDiscoveryHttp
from autplay.runtime.api_metrics_peers import (
    METRICS_HEADER,
    METRICS_PATH,
    ApiMetricsPeers,
    valid_metrics_window_proof,
)
from autplay.runtime.diagnostic_history import DiagnosticRecorder, DiagnosticStore, recording
from autplay.runtime.dispatch_monitor import DispatchMonitor
from autplay.runtime.http import (
    RequestRuntimeMiddleware,
    error_response,
    install_error_handlers,
)
from autplay.runtime.logging import configure_json_logging
from autplay.runtime.metrics import RuntimeMetrics
from autplay.runtime.resource_io_scope import ResourceIoFastAPI
from autplay.runtime.resource_io_transport import ResourceIoH11Protocol
from autplay.runtime.settings import ApiSettings, SettingsLoadError, load_api_settings
from autplay.runtime.vault_io import VaultIoCoordinator
from autplay.runtime.web_security import AdminWebSecurityMiddleware
from autplay.runtime.worker_health import catalog_bulk_slots
from autplay.web.renderer import AdminTemplateRenderer

API_V1_PREFIX: Final = "/api/v1"
SERVICE_NAME: Final = "autplay-api"


def create_app(
    settings: ApiSettings | None = None,
    *,
    readiness_probe: ReadinessProbe | None = None,
    metrics: RuntimeMetrics | None = None,
    diagnostic_store: DiagnosticStore | None = None,
    auth_service: AuthService | None = None,
    upload_service: UploadService | None = None,
    library_service: LibraryQueryService | None = None,
    import_service: ImportHttpService | None = None,
    recommendation_service: RecommendationHttpService | None = None,
    sync_service: object | None = None,
    wave_service: Any | None = None,
    guest_room_service: GuestRoomService | None = None,
    social_service: Any | None = None,
    training_consent_service: TrainingConsentService | None = None,
    profile_pairing_service: ProfilePairingService | None = None,
    public_access_service: PublicAccessService | None = None,
    admin_web_service: WebAdminService | None = None,
    admin_view_service: AdminViewsHttp | None = None,
    admin_command_service: AdminCommandsHttp | None = None,
    backup_control_service: BackupControlService | None = None,
    acquisition_control_service: AcquisitionControlService | None = None,
    admin_renderer: Renderer | None = None,
    discovery_service: ManualDiscoveryHttp | None = None,
    discovery_automation_service: DiscoveryAutomationService | None = None,
    resource_io: VaultIoCoordinator | None = None,
    resource_runtime: ResourceIoRuntime | None = None,
    music_discovery_service: MusicDiscoveryService | None = None,
    catalog_runtime: CatalogRuntime | None = None,
    catalogue_context_service: CatalogueContextService | None = None,
) -> FastAPI:
    """Create one API instance without connecting to PostgreSQL at import time."""

    if resource_runtime is not None:
        if resource_io is not None:
            raise ValueError("resource runtime and coordinator are mutually exclusive")
        resource_io = resource_runtime.coordinator
    resolved_settings = settings or load_api_settings()
    runtime_metrics = metrics or RuntimeMetrics()
    metrics_secret = resolved_settings.auth_signing_secret.get_secret_value().encode()
    engine = create_runtime_engine(resolved_settings)
    # Public mobile API and admin API may run in separate processes on the same DB.
    if diagnostic_store is None and (
        resolved_settings.admin_web_enabled or resolved_settings.profile_identity_private_key_pem
    ):
        diagnostic_store = PostgresDiagnosticStore(engine)
    if diagnostic_store is not None:
        runtime_metrics.recorder = DiagnosticRecorder(diagnostic_store)
    deletion_evidence = DeletionEvidenceRuntime(resolved_settings, engine)
    probe = readiness_probe or PostgreSQLReadinessProbe(engine)
    pairing = (
        profile_pairing_service
        if profile_pairing_service is not None
        else build_profile_pairing_service(
            resolved_settings, engine, deletion_evidence=deletion_evidence
        )
    )
    authentication = auth_service or build_auth_service(
        resolved_settings,
        engine,
        deletion_evidence=deletion_evidence,
        identity=pairing,
    )
    uploads = upload_service or build_vault_http_service(resolved_settings, engine)
    library = library_service or build_library_service(engine)
    imports = import_service or build_import_service(engine)
    recommendations = recommendation_service or build_recommendation_service(
        engine, resolved_settings
    )
    sync = sync_service or build_sync_service(resolved_settings, engine)
    wave = wave_service or build_wave_service(engine)
    guest_room = guest_room_service or build_guest_room_service(engine)
    social = social_service or build_social_service(resolved_settings, engine)
    training_consent = training_consent_service or build_training_consent_service(
        resolved_settings, engine
    )
    binding_database = BindingDatabaseRuntime(engine.url)
    catalog_view_database = CatalogViewDatabaseRuntime(engine.url)
    media_source_clock = SystemElapsedClock()
    media_source_database = MediaSourceDatabaseRuntime(engine.url)
    media_source = build_media_source_service(
        resolved_settings, media_source_database, identity=pairing, clock=media_source_clock
    )
    public_access = public_access_service or build_public_access_service(
        resolved_settings,
        engine,
        deletion_evidence=deletion_evidence,
    )
    discovery_automation = (
        discovery_automation_service or build_discovery_automation_service(engine)
        if resolved_settings.discovery_automation_enabled
        else None
    )
    catalog = catalog_runtime
    catalog_unavailable: ReadinessResult | None = None
    music_discovery = music_discovery_service
    yandex_artist_lookup = (
        resolved_settings.internet_music_enabled and resolved_settings.yandex_artist_lookup
    )
    catalogue_context = catalogue_context_service
    if resolved_settings.internet_music_enabled and (
        music_discovery is None or catalogue_context is None
    ):
        try:
            catalog = catalog or CatalogRuntime(resolved_settings)
        except ResourceAdmissionError as error:
            catalog_unavailable = ReadinessResult(False, "music_catalog", error.code)
        if catalog is not None:
            from autplay.adapters.filesystem.vault import FilesystemVaultStorage
            from autplay.adapters.postgresql.catalog_pages import CatalogPageCache

            catalog_sessions = sessionmaker(engine, class_=Session, expire_on_commit=False)
            page_cache = CatalogPageCache(
                catalog_sessions,
                storage=lambda: FilesystemVaultStorage.open_existing(resolved_settings.vault_root),
            )

            def catalogue_http_factory(principal: Principal) -> nullcontext[MusicDiscoveryHttp]:
                assert catalog is not None
                return nullcontext(catalog.work.http(principal))

            @contextmanager
            def provider_factory(principal: Principal) -> Iterator[MusicBrainzDiscoveryProvider]:
                with catalogue_http_factory(principal) as http:
                    yield MusicBrainzDiscoveryProvider(http, page_cache.remember_tracks)

            music_discovery = music_discovery or MusicDiscoveryService(
                provider_factory,
                page_cache,
                read_public=catalog.work.get,
                discogs_search=bool(resolved_settings.discogs_token.get_secret_value()),
                release_index=ArtistReleaseIndex(
                    page_cache,
                    ArtistReleaseSources(
                        yandex_enabled=yandex_artist_lookup,
                        jamendo_client_id=resolved_settings.jamendo_client_id.get_secret_value()
                        if resolved_settings.jamendo_client_id
                        else None,
                    ),
                ),
            )
            catalogue_context = catalogue_context or CatalogueContextService(
                catalog_sessions, catalogue_http_factory, page_cache
            )

    def readiness_check(*, active_probe: bool = False) -> ReadinessResult:
        """Only /health/ready exercises OS containment and publishes readiness gauges."""
        result = probe.check()
        evidence_ready = deletion_evidence.evidence_ready()
        if active_probe:
            runtime_metrics.set_readiness(result.component, ready=result.ready)
            runtime_metrics.set_readiness("privacy_deletion", ready=evidence_ready)
        if not result.ready:
            return result
        if not evidence_ready:
            return ReadinessResult(False, "privacy_deletion", "deletion_evidence_unavailable")
        if resolved_settings.internet_music_enabled:
            if catalog_unavailable is not None:
                result = catalog_unavailable
            elif catalog is not None:
                result = catalog.check() if active_probe else catalog.read_status()
            if active_probe:
                runtime_metrics.set_readiness(result.component, ready=result.ready)
        return result

    dispatch = (
        DispatchMonitor(
            engine,
            runtime_metrics.registry,
            shadow=resolved_settings.dispatch_shadow,
            audio_sample=resolved_settings.dispatch_audio_sample,
            host_sample=resolved_settings.dispatch_host_sample,
        )
        if resolved_settings.dispatch_metrics
        else None
    )
    managed_admin_views = (
        build_admin_view_service(engine, vault_root=resolved_settings.vault_root)
        if resolved_settings.admin_web_enabled and admin_view_service is None
        else None
    )

    @asynccontextmanager
    async def lifespan(application: FastAPI) -> AsyncIterator[None]:
        deletion_evidence.reset()
        disk_sample_task = None
        dispatch_task = None
        try:
            deletion_evidence.restore_guard()
            binding_database.start()
            catalog_view_database.start()
            media_source_database.start()
            if resource_runtime is not None:
                resource_runtime.start()
            elif resource_io is not None:
                resource_io.start()
            if dispatch is not None:
                dispatch_task = asyncio.create_task(dispatch.run())
            if managed_admin_views is not None:
                disk_sample_task = asyncio.create_task(managed_admin_views.keep_disk_sample_fresh())
            async with recording(runtime_metrics.recorder):
                yield
        finally:
            if dispatch_task is not None:
                dispatch_task.cancel()
                with suppress(asyncio.CancelledError):
                    await dispatch_task
            if disk_sample_task is not None:
                disk_sample_task.cancel()
                with suppress(asyncio.CancelledError):
                    await disk_sample_task
            if isinstance(pairing, ProfilePairingService):
                # Invalidate prepared reads before waiting on any shutdown owner.
                pairing.configure_media_source_policy(enabled=False)
            deletion_evidence.reset()
            try:
                if catalog is not None:
                    application.state.unconfirmed_catalog_io = await run_in_threadpool(
                        catalog.shutdown, timeout=5
                    )
            finally:
                try:
                    if resource_runtime is not None:
                        application.state.unconfirmed_resource_io = (
                            await resource_runtime.shutdown()
                        )
                    elif resource_io is not None:
                        application.state.unconfirmed_resource_io = await resource_io.shutdown()
                finally:
                    try:
                        await media_source_database.shutdown()
                    finally:
                        try:
                            await binding_database.shutdown()
                        finally:
                            try:
                                await catalog_view_database.shutdown()
                            finally:
                                engine.dispose()

    app = ResourceIoFastAPI(
        title="AutPlay API",
        version="0.0.0",
        docs_url=None,
        redoc_url=None,
        openapi_url=None,
        lifespan=lifespan,
    )
    app.state.settings = resolved_settings
    app.state.metrics = runtime_metrics
    app.state.readiness_probe = probe
    app.state.auth_service = authentication
    app.state.deletion_evidence = deletion_evidence
    app.state.sync_binding_database = binding_database
    app.state.catalog_view_database = catalog_view_database
    app.state.profile_pairing_service = pairing
    app.state.media_source_database = media_source_database
    app.state.media_source_service = media_source
    app.state.media_source_clock = media_source_clock
    app.state.media_source_policy = media_source.current_policy
    app.state.catalog_runtime = catalog
    app.state.music_discovery_service = music_discovery
    app.state.catalogue_context_service = catalogue_context
    install_error_handlers(app, deletion_evidence_failed=deletion_evidence.reset)
    app.add_middleware(RequestRuntimeMiddleware, metrics=runtime_metrics)
    app.add_middleware(SyncBindingV2IngressMiddleware)
    api_router = APIRouter(prefix=API_V1_PREFIX)
    api_router.include_router(create_auth_router(authentication))
    if diagnostic_store is not None:
        api_router.include_router(
            network_diagnostics_router(diagnostic_store, bearer_authentication(authentication))
        )
    api_router.include_router(
        create_music_account_reset_router(
            MusicAccountReset(sessionmaker(engine)),
            bearer_authentication(authentication, allow_music_reset=True),
        )
    )
    api_router.include_router(
        wave_answers_router(
            WaveAnswers(sessionmaker(engine)), bearer_authentication(authentication)
        )
    )
    api_router.include_router(
        artist_onboarding_router(
            ArtistOnboarding(sessionmaker(engine)), bearer_authentication(authentication)
        )
    )
    api_router.include_router(
        external_collection_router(
            ExternalCollections(
                sessionmaker(engine, expire_on_commit=False),
                yandex_artist_lookup=yandex_artist_lookup,
            ),
            bearer_authentication(authentication),
        )
    )
    shares = PlaylistShares(sessionmaker(engine, expire_on_commit=False))
    share_auth = bearer_authentication(authentication)
    api_router.include_router(create_playlist_share_router(shares, share_auth))
    api_router.include_router(create_music_share_router(shares, share_auth))
    api_router.include_router(
        create_catalog_view_router(
            authentication, catalog_view_database, configure_sessions=deletion_evidence.configure
        )
    )
    api_router.include_router(
        create_portable_account_router(
            build_portable_account_service(
                resolved_settings, engine, deletion_evidence=deletion_evidence
            ),
            exclusion_writes=resolved_settings.artist_exclusion_writes,
            authenticated=bearer_authentication(authentication),
            canonical_source=build_exact_proxy_source_resolver(
                resolved_settings.public_access_trusted_proxy_ip
            ),
        )
    )
    api_router.include_router(
        create_metadata_router(
            TrackMetadataService(sessionmaker(engine, class_=Session, expire_on_commit=False)),
            authenticated=bearer_authentication(authentication),
        )
    )
    internet_sources = InternetMusicService(
        sessionmaker(engine, class_=Session, expire_on_commit=False),
        uploads,
        release_lookup=music_discovery.recording_sources if music_discovery else None,
        recording_lookup=music_discovery.recording_candidates if music_discovery else None,
        agent=SharedAcquisition(
            resolved_settings.catalogue_acquisition_control_root,
            resolved_settings.catalogue_acquisition_owner_id,
            sessionmaker(engine, class_=Session, expire_on_commit=False),
        )
        if resolved_settings.catalogue_acquisition_control_root is not None
        and resolved_settings.catalogue_acquisition_owner_id is not None
        else None,
    )
    follow_refresh = None
    if music_discovery and resolved_settings.artist_release_approvals_path is not None:
        from autplay.application.follow_refresh import FollowReleaseRefresh

        follow_refresh = FollowReleaseRefresh(
            music_discovery,
            internet_sources,
            resolved_settings.artist_release_approvals_path,
            bulk_slots=catalog_bulk_slots(),
        )
    catalogue_acquisition = (
        AcquisitionControlService(
            resolved_settings.catalogue_acquisition_control_root,
            catalogue_owner=resolved_settings.catalogue_acquisition_owner_id,
        )
        if music_discovery
        and catalogue_context
        and resolved_settings.catalogue_acquisition_control_root is not None
        else None
    )
    api_router.include_router(
        create_music_router(
            internet_sources,
            authenticated=bearer_authentication(authentication),
            internet_enabled=resolved_settings.internet_music_enabled,
        )
    )
    api_router.include_router(
        create_music_discovery_router(
            music_discovery,
            yandex_artist_lookup=yandex_artist_lookup,
            portraits=ArtistPortraitOverrides(sessionmaker(engine)),
            follow_refresh=follow_refresh,
            subscriptions=ArtistSubscriptions(sessionmaker(engine))
            if resolved_settings.artist_subscriptions_enabled
            else None,
            downloads=CatalogDownloads(
                sessionmaker(engine, class_=Session, expire_on_commit=False),
                music_discovery,
                catalogue_context,
                internet_sources,
                bulk_slots=catalog_bulk_slots(),
                catalogue_acquisition=catalogue_acquisition,
            )
            if music_discovery and catalogue_context
            else None,
            authenticated=bearer_authentication(authentication),
            enabled=resolved_settings.internet_music_enabled,
        )
    )
    api_router.include_router(
        create_catalogue_context_router(
            catalogue_context,
            authenticated=bearer_authentication(authentication),
            enabled=resolved_settings.internet_music_enabled,
        )
    )
    admission_source = build_exact_proxy_source_resolver(
        resolved_settings.public_access_trusted_proxy_ip
    )
    api_router.include_router(
        create_profile_pairing_router(
            pairing,
            authenticated=bearer_authentication(authentication),
            decode_access=getattr(authentication, "decode_access", None),
            canonical_source=admission_source,
        )
    )
    api_router.include_router(
        create_device_admission_router(pairing, canonical_source=admission_source)
    )
    api_router.include_router(
        create_device_admission_v2_router(
            build_device_admission_v2_service(
                resolved_settings, engine, identity=pairing, deletion_evidence=deletion_evidence
            ),
            canonical_source=admission_source,
        )
    )
    api_router.include_router(
        create_device_compatibility_router(
            build_device_compatibility_service(
                resolved_settings, engine, identity=pairing, deletion_evidence=deletion_evidence
            ),
            authenticate=getattr(authentication, "authenticate_access_with_claims", None),
        )
    )
    api_router.include_router(
        create_sync_binding_v2_router(
            build_sync_binding_v2_service(
                resolved_settings, engine, identity=pairing, deletion_evidence=deletion_evidence
            ),
            authenticate=getattr(authentication, "authenticate_access_with_claims", None),
            database=binding_database,
            authenticate_sessions=lambda sessions: build_sync_binding_authenticator(
                authentication, sessions, deletion_evidence=deletion_evidence
            ),
            preflight_access=getattr(authentication, "preflight_access", None),
        )
    )
    api_router.include_router(
        create_media_source_router(
            media_source,
            authenticate=getattr(authentication, "authenticate_access_with_claims", None),
            clock=media_source_clock,
            database=media_source_database,
            authenticate_sessions=lambda sessions: build_media_source_authenticator(
                authentication, sessions, identity=pairing, deletion_evidence=deletion_evidence
            ),
            preflight_access=getattr(authentication, "preflight_access", None),
            current_policy=media_source.current_policy,
        )
    )
    api_router.include_router(
        create_device_profile_v2_router(
            build_device_profile_v2_service(
                resolved_settings, engine, identity=pairing, deletion_evidence=deletion_evidence
            ),
        )
    )
    api_router.include_router(
        create_device_portable_v2_router(
            build_device_portable_v2_service(
                resolved_settings, engine, identity=pairing, deletion_evidence=deletion_evidence
            ),
            canonical_source=build_exact_proxy_source_resolver(
                resolved_settings.public_access_trusted_proxy_ip
            ),
        )
    )
    api_router.include_router(
        create_account_deletion_router(
            build_account_deletion_service(
                resolved_settings, engine, deletion_evidence=deletion_evidence
            ),
            authenticated=bearer_authentication(authentication),
            canonical_source=build_exact_proxy_source_resolver(
                resolved_settings.public_access_trusted_proxy_ip
            ),
        )
    )
    api_router.include_router(
        create_account_recovery_router(
            build_account_recovery_service(
                resolved_settings, engine, deletion_evidence=deletion_evidence
            ),
            authenticated=bearer_authentication(authentication),
            canonical_source=admission_source,
        )
    )
    api_router.include_router(
        create_device_recovery_v2_router(
            build_device_recovery_v2_service(
                resolved_settings, engine, identity=pairing, deletion_evidence=deletion_evidence
            ),
            canonical_source=admission_source,
        )
    )
    api_router.include_router(
        create_device_deletion_v2_router(
            build_device_deletion_v2_service(
                resolved_settings, engine, identity=pairing, deletion_evidence=deletion_evidence
            ),
            authenticate=getattr(authentication, "authenticate_access_with_claims", None),
            canonical_source=admission_source,
        )
    )
    api_router.include_router(
        create_device_self_v2_router(
            build_device_self_v2_service(
                resolved_settings, engine, identity=pairing, deletion_evidence=deletion_evidence
            ),
            authenticated=bearer_authentication(authentication),
            canonical_source=admission_source,
        )
    )
    api_router.include_router(
        create_self_device_pairing_router(
            build_self_device_pairing_service(
                resolved_settings, engine, deletion_evidence=deletion_evidence
            ),
            authenticated=bearer_authentication(authentication),
            canonical_source=admission_source,
        )
    )
    api_router.include_router(
        create_public_access_router(
            public_access,
            authenticated=bearer_authentication(authentication),
            canonical_source=build_exact_proxy_source_resolver(
                resolved_settings.public_access_trusted_proxy_ip
            ),
        )
    )
    api_router.include_router(
        create_vault_router(
            uploads,
            authenticated=bearer_authentication(authentication),
            coordinator=resource_io,
            admitted=uploads
            if resource_io is not None and isinstance(uploads, AdmittedUploadService)
            else None,
        )
    )
    if resource_io is not None:
        api_router.include_router(
            create_resource_admission_router(
                resource_io.service, authenticated=bearer_authentication(authentication)
            )
        )
    api_router.include_router(
        create_library_router(library, authenticated=bearer_authentication(authentication))
    )
    api_router.include_router(
        create_online_playback_router(
            OnlinePlaybackService(sessionmaker(engine)), bearer_authentication(authentication)
        )
    )
    api_router.include_router(
        create_import_router(imports, authenticated=bearer_authentication(authentication))
    )
    api_router.include_router(
        create_recommendation_router(
            recommendations, authenticated=bearer_authentication(authentication)
        )
    )
    api_router.include_router(
        create_sync_router(sync, authenticated=bearer_authentication(authentication))  # type: ignore[arg-type]
    )
    wave_broadcaster = WaveBroadcaster()
    api_router.include_router(
        create_wave_router(
            wave,
            authenticated=bearer_authentication(authentication),
            auth_service=authentication,
            source_lookup=build_stream_lookup(engine),
            prepare_room_playback=getattr(library, "prepare_room_playback", None),
            metrics=runtime_metrics,
            broadcaster=wave_broadcaster,
        )
    )
    api_router.include_router(
        create_guest_room_router(
            guest_room,
            authenticated=bearer_authentication(authentication),
            source_secret=resolved_settings.auth_signing_secret.get_secret_value().encode("utf-8"),
            broadcaster=wave_broadcaster,
        )
    )
    api_router.include_router(
        create_social_router(social, authenticated=bearer_authentication(authentication))
    )
    api_router.include_router(
        create_wave_share_router(
            social, recommendations.shared_wave, authenticated=bearer_authentication(authentication)
        )
    )
    api_router.include_router(
        create_training_consent_router(
            training_consent, authenticated=bearer_authentication(authentication)
        )
    )
    if discovery_automation is not None:
        api_router.include_router(
            create_discovery_automation_api_router(
                discovery_automation,
                authenticated=bearer_authentication(authentication),
            )
        )
    app.include_router(api_router)
    if resolved_settings.admin_web_enabled:
        app.add_middleware(AdminWebSecurityMiddleware, origin=resolved_settings.admin_web_origin)
        web = admin_web_service or build_web_admin_service(resolved_settings, engine)
        if web is None:
            raise RuntimeError("admin Web service configuration is unavailable")
        origin = resolved_settings.admin_web_origin
        source_secret = resolved_settings.admin_web_source_hmac_secret
        if origin is None or source_secret is None:
            raise RuntimeError("admin Web security configuration is unavailable")
        discovery = discovery_service or build_manual_discovery_service(resolved_settings)
        if discovery is not None:
            app.include_router(
                create_discovery_admin_router(
                    web=web,
                    discovery=discovery,
                    imports=build_import_service(engine),
                    bulk=build_bulk_discovery_service(engine),
                    renderer=admin_renderer or AdminTemplateRenderer(),
                    origin=origin,
                    token_secret=source_secret.get_secret_value().encode("utf-8"),
                    discovery_automation_enabled=(resolved_settings.discovery_automation_enabled),
                )
            )
            if resolved_settings.discovery_automation_enabled and discovery_automation is not None:
                app.include_router(
                    create_discovery_automation_router(
                        web=web,
                        automation=discovery_automation,
                        renderer=admin_renderer or AdminTemplateRenderer(),
                        origin=origin,
                    )
                )
        passkeys = build_web_passkey_service(resolved_settings, engine)
        if passkeys is not None:
            app.include_router(
                create_web_passkey_router(
                    web=web,
                    passkeys=passkeys,
                    users_enabled=True,
                    admission_enabled=pairing is not None,
                    history_enabled=diagnostic_store is not None,
                    quotas_enabled=resource_io is not None,
                    acquisition_enabled=acquisition_control_service is not None
                    or resolved_settings.admin_acquisition_control_root is not None,
                    artist_releases_enabled=resolved_settings.artist_subscriptions_enabled
                    and resolved_settings.internet_music_enabled,
                    renderer=admin_renderer or AdminTemplateRenderer(),
                    origin=origin,
                    source_secret=source_secret.get_secret_value().encode("utf-8"),
                    discovery_enabled=discovery is not None,
                    discovery_automation_enabled=(
                        discovery is not None and resolved_settings.discovery_automation_enabled
                    ),
                )
            )
        backups = backup_control_service
        if backups is None and resolved_settings.admin_backup_control_root is not None:
            targets_json = resolved_settings.admin_backup_targets_json
            if targets_json is None:
                raise RuntimeError("Admin backup target configuration is unavailable")
            backups = BackupControlService(
                resolved_settings.admin_backup_control_root,
                parse_backup_targets(targets_json),
            )
        if backups is not None:
            app.include_router(
                create_backup_control_router(
                    web=web,
                    backups=backups,
                    renderer=admin_renderer or AdminTemplateRenderer(),
                    origin=origin,
                    passkeys_enabled=passkeys is not None,
                    discovery_enabled=discovery is not None,
                    discovery_automation_enabled=(
                        discovery is not None and resolved_settings.discovery_automation_enabled
                    ),
                )
            )
        acquisition = acquisition_control_service
        if acquisition is None and resolved_settings.admin_acquisition_control_root is not None:
            acquisition = AcquisitionControlService(
                resolved_settings.admin_acquisition_control_root
            )
        if acquisition is not None:
            app.include_router(
                create_acquisition_control_router(
                    web=web,
                    acquisition=acquisition,
                    preservation_sessions=sessionmaker(engine, expire_on_commit=False),
                    renderer=admin_renderer or AdminTemplateRenderer(),
                    origin=origin,
                    discovery_enabled=discovery is not None,
                    discovery=discovery,
                )
            )
        admin_sessions = sessionmaker(engine, expire_on_commit=False)
        deletion_evidence.configure(admin_sessions)
        admin_commands = build_admin_command_service(engine)
        app.include_router(
            create_admin_users_router(
                web=web,
                directory=SqlAlchemyAdminUsers(admin_sessions),
                deletion=AdminDeletionService(
                    admin_sessions,
                    deletion_evidence.ledger,
                    accept_requests=resolved_settings.account_deletion_enabled,
                )
                if resolved_settings.privacy_ledger_path is not None
                else None,
                commands=admin_commands,
                renderer=admin_renderer or AdminTemplateRenderer(),
                origin=origin,
                acquisition_enabled=acquisition is not None,
                discovery_enabled=discovery is not None,
                discovery_automation_enabled=(
                    discovery is not None and resolved_settings.discovery_automation_enabled
                ),
                passkeys_enabled=passkeys is not None,
                quotas_enabled=resource_io is not None,
            )
        )
        if resource_io is not None:
            app.include_router(
                create_resource_policy_web_router(
                    web=web,
                    policy=ResourcePolicyService(
                        SqlAlchemyResourcePolicyUnitOfWorkFactory(admin_sessions)
                    ),
                    renderer=admin_renderer or AdminTemplateRenderer(),
                    origin=origin,
                    passkeys_enabled=passkeys is not None,
                    discovery_enabled=discovery is not None,
                    discovery_automation_enabled=(
                        discovery is not None and resolved_settings.discovery_automation_enabled
                    ),
                )
            )
        views = admin_view_service if admin_view_service is not None else managed_admin_views
        if views is None:
            raise RuntimeError("admin Web views are unavailable")
        app.include_router(
            create_admin_web_router(
                web=web,
                views=views,
                commands=admin_command_service or admin_commands,
                renderer=admin_renderer or AdminTemplateRenderer(),
                origin=origin,
                mobile_api_origin=resolved_settings.profile_api_origin,
                source_secret=source_secret.get_secret_value().encode("utf-8"),
                discovery_enabled=discovery is not None,
                acquisition_enabled=acquisition is not None,
                discovery_automation_enabled=(
                    discovery is not None and resolved_settings.discovery_automation_enabled
                ),
                follow_admin=FollowAdmin(admin_sessions, configured=follow_refresh is not None)
                if resolved_settings.artist_subscriptions_enabled
                and resolved_settings.internet_music_enabled
                else None,
                sona_collection=SonaCollectionService(sessionmaker(engine, expire_on_commit=False)),
                name_jobs=VaultNameJobs(sessionmaker(engine, expire_on_commit=False)),
                service_authorizations=ServiceAuthorizations(admin_sessions),
                service_socket=resolved_settings.admin_service_socket,
                integrity_jobs=VaultIntegrityJobs(
                    admin_sessions,
                    VaultIntegrityService(
                        admin_sessions,
                        resolved_settings.vault_root,
                        replica_configured=resolved_settings.vault_replica_root is not None,
                        controlled=True,
                    ),
                ),
                device_admission=(
                    DeviceAdmissionWebAdapter(pairing) if pairing is not None else None
                ),
                passkeys_enabled=passkeys is not None,
                users_enabled=True,
                quotas_enabled=resource_io is not None,
                vault_low_disk_bytes=resolved_settings.vault_low_disk_bytes,
                metrics=runtime_metrics,
                diagnostic_store=diagnostic_store,
                readiness_check=readiness_check,
                metrics_peers=(
                    ApiMetricsPeers.from_config(
                        resolved_settings.admin_api_metrics_peers, metrics_secret
                    )
                    if resolved_settings.admin_api_metrics_peers is not None
                    else None
                ),
            )
        )

    # Added last: this raw ingress is OUTSIDE every user middleware, including
    # RequestRuntime's body buffer and Admin Web security. It closes unknown
    # paths/slashes/framing before routing, redirect handling or authentication.
    app.add_middleware(CatalogViewIngressMiddleware)
    app.add_middleware(MediaSourceIngressMiddleware, clock=media_source_clock)

    @app.get("/health/live", include_in_schema=False)
    async def health_live() -> dict[str, str]:
        return {"status": "live", "component": "api"}

    @app.get("/health/ready", include_in_schema=False)
    async def health_ready(request: Request) -> Response:
        result = await run_in_threadpool(readiness_check, active_probe=True)
        if not result.ready:
            return error_response(
                request_id=str(request.state.request_id),
                code=result.code or "service_not_ready",
                message="A required service component is not ready.",
                status_code=503,
                retryable=True,
            )
        return Response(
            content=json.dumps({"status": "ready", "component": "api"}),
            media_type="application/json",
            status_code=200,
        )

    @app.get("/metrics", include_in_schema=False)
    async def prometheus_metrics() -> Response:
        content, content_type = runtime_metrics.render()
        return Response(content=content, headers={"Content-Type": content_type})

    @app.get(METRICS_PATH, include_in_schema=False)
    async def api_metrics_window(request: Request) -> Response:
        headers = {"Cache-Control": "no-store"}
        if not valid_metrics_window_proof(metrics_secret, request.headers.get(METRICS_HEADER, "")):
            return Response(status_code=404, headers=headers)
        return JSONResponse(
            [asdict(bucket) for bucket in runtime_metrics.api_window_buckets()], headers=headers
        )

    return app


def main(argv: Sequence[str] | None = None) -> int:
    """Validate configuration and run one bounded Uvicorn API process."""

    parser = argparse.ArgumentParser(prog="autplay-api")
    parser.add_argument(
        "--check-config",
        action="store_true",
        help="validate configuration without opening a network listener",
    )
    arguments = parser.parse_args(argv)
    try:
        settings = load_api_settings()
    except SettingsLoadError as error:
        sys.stderr.write(
            json.dumps({"event": error.code, "service": SERVICE_NAME}, separators=(",", ":")) + "\n"
        )
        return 2
    if arguments.check_config:
        sys.stdout.write('{"status":"ok","service":"autplay-api"}\n')
        return 0

    configure_json_logging(service=SERVICE_NAME, level=settings.log_level)
    uvicorn.run(
        create_app(settings),
        http=ResourceIoH11Protocol,
        host=settings.host,
        port=settings.port,
        access_log=False,
        date_header=True,
        limit_concurrency=32,
        log_config=None,
        proxy_headers=False,
        server_header=False,
        timeout_graceful_shutdown=10,
        timeout_keep_alive=5,
        workers=1,
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())


__all__ = ("API_V1_PREFIX", "SERVICE_NAME", "create_app", "main")
