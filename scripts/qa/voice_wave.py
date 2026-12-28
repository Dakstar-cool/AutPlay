"""Local Android I17 fixture. Run with the server test environment, without a database."""

import sys
from pathlib import Path
from uuid import UUID, uuid4

import uvicorn
from fastapi import FastAPI, HTTPException, Request, Response

SERVER = Path(__file__).resolve().parents[2] / "server"
USER = UUID("22222222-2222-4222-8222-222222222222")
DEVICE = UUID("33333333-3333-4333-8333-333333333333")


def make_app():
    sys.path[:0] = [str(SERVER / "src"), str(SERVER / "tests")]
    from autplay.application.recommendations import (
        RecommendationService,
        StaticRecommendationVersionRegistry,
    )
    from autplay.domain.auth import AccountRole, Principal
    from autplay.entrypoints.recommendation_http import create_recommendation_router
    from test_recommendations import NOW, _MemoryRuntime, _snapshot, _track

    class Fixture(_MemoryRuntime):
        def capture(self, user_id, **kwargs):
            if user_id != USER:
                raise ValueError("Unexpected owner")
            return self.snapshot

    tracks = tuple(
        _track(UUID(f"85bcfa0a-16b2-4ac7-a219-{i:012d}"), artist=f"artist{i}", preference="LIKED")
        for i in range(8)
    )
    source = Fixture(_snapshot(tracks))
    service = RecommendationService(
        snapshots=source,
        traces=source,
        registry=StaticRecommendationVersionRegistry(),
        ids=uuid4,
        clock=lambda: NOW,
    )
    principal = Principal(USER, DEVICE, uuid4(), AccountRole.USER)

    def authenticate(request: Request):
        if request.headers.get("authorization") != "Bearer synthetic-wave":
            raise HTTPException(401)
        request.state.principal = principal

    app = FastAPI(openapi_url=None, docs_url=None, redoc_url=None)
    app.include_router(
        create_recommendation_router(service, authenticated=authenticate), prefix="/api/v1"
    )

    @app.middleware("http")
    async def restrict_to_wave(request: Request, call_next):
        if request.url.path != "/api/v1/recommendations" or request.method != "POST":
            return Response(status_code=404)
        return await call_next(request)

    return app


if __name__ == "__main__":
    uvicorn.run(make_app(), host="127.0.0.1", port=49187)
