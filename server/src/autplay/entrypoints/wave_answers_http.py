"""Opt-in personal answers. No identifiers in URLs, access logs or shared journals."""

import re
from collections.abc import Callable
from dataclasses import asdict
from typing import Literal
from uuid import UUID

from fastapi import APIRouter, Depends, Request, Response
from fastapi.responses import JSONResponse

from autplay.adapters.postgresql.wave_answer_authority import WaveAnswerAccessDenied
from autplay.adapters.postgresql.wave_answers import WaveAnswers
from autplay.application.music_library import MusicError
from autplay.domain.wave_answer import (
    WaveAnswer,
    WaveAnswerState,
    WaveAnswerStatus,
    WaveAnswerTarget,
    wave_answer_offset,
)
from autplay.runtime.http import WAVE_ANSWER_REQUEST_BYTES, ApiError

_HEADERS = {"Cache-Control": "private, no-store", "Pragma": "no-cache"}


def _journal_epoch(request: Request) -> UUID:
    values = request.headers.getlist("autplay-journal-epoch")
    if len(values) != 1 or len(values[0]) != 36:
        raise ValueError("WAVE_ANSWER_INVALID")
    epoch = UUID(values[0])
    if epoch.int == 0 or str(epoch) != values[0]:
        raise ValueError("WAVE_ANSWER_INVALID")
    return epoch


async def _body(request: Request) -> bytes:
    types = request.headers.getlist("content-type")
    if "content-encoding" in request.headers or request.scope.get("query_string"):
        raise ApiError("wave_answer_invalid", "Invalid request.", 400)
    if request.method == "POST" and (
        len(types) != 1
        or not re.fullmatch(
            r'application/json(?:\s*;\s*charset\s*=\s*(?:utf-8|"utf-8"))?', types[0].strip(), re.I
        )
    ):
        raise ApiError("wave_answer_invalid", "Invalid request.", 400)
    raw = bytearray()
    async for chunk in request.stream():
        if len(raw) + len(chunk) > WAVE_ANSWER_REQUEST_BYTES:
            raise ApiError("wave_answer_too_large", "Request too large.", 413)
        raw.extend(chunk)
    if request.method == "GET" and raw:
        raise ApiError("wave_answer_invalid", "Invalid request.", 400)
    return bytes(raw)


def _response(state: WaveAnswerState | None, result: WaveAnswerStatus | None = None) -> Response:
    headers = dict(_HEADERS)
    if result is not None:
        headers["AutPlay-Wave-Result"] = result.value
    return Response(
        content=b"null" if state is None else state.encode(),
        media_type="application/json",
        headers=headers,
        status_code=409 if result is WaveAnswerStatus.CONFLICT else 200,
    )


def wave_answers_router(service: WaveAnswers, authenticate: Callable[[Request], None]) -> APIRouter:
    router = APIRouter(prefix="/wave-answers/v1", dependencies=[Depends(authenticate)])

    @router.get("", dependencies=[Depends(_body)])
    def capability() -> JSONResponse:
        return JSONResponse({"version": 1}, headers=_HEADERS)

    def exchange(
        request: Request, raw: bytes, operation: Literal["page", "read", "write"]
    ) -> Response:
        actor = request.state.principal
        try:
            if operation == "page":
                answers, offset = service.page(actor, wave_answer_offset(raw))
                return JSONResponse(
                    {"states": [asdict(answer) for answer in answers], "next": offset},
                    headers=_HEADERS,
                )
            if operation == "read":
                return _response(service.read(actor, WaveAnswerTarget.decode(raw)))
            status, state = service.write(actor, WaveAnswer.decode(raw), _journal_epoch(request))
            return _response(state, status)
        except WaveAnswerAccessDenied:
            raise ApiError("wave_answer_unavailable", "Recording unavailable.", 403) from None
        except ValueError:
            raise ApiError("wave_answer_invalid", "Invalid request.", 400) from None
        except MusicError as exc:
            raise ApiError(
                exc.code,
                exc.message,
                exc.status_code,
                retryable=exc.retryable,
                headers={"Retry-After": str(exc.retry_after_seconds)}
                if exc.retry_after_seconds
                else None,
            ) from None

    @router.post("/read")
    def read(request: Request, raw: bytes = Depends(_body)) -> Response:
        return exchange(request, raw, "read")

    @router.post("/write")
    def write(request: Request, raw: bytes = Depends(_body)) -> Response:
        return exchange(request, raw, "write")

    @router.post("/page")
    def page(request: Request, raw: bytes = Depends(_body)) -> Response:
        return exchange(request, raw, "page")

    return router
