"""Read bounded API histograms from explicitly configured private service peers."""

from __future__ import annotations

import hmac
import json
import re
from dataclasses import dataclass, field
from http.client import HTTPConnection, HTTPException
from math import isfinite
from time import time

from prometheus_client import Histogram

from .metrics import ApiMetricPoint, ApiWindowBucket, api_window_points

METRICS_PATH = "/metrics/api-window"
METRICS_HEADER = "X-AutPlay-Metrics-Window"
_MAX_RESPONSE_BYTES = 16_384


def metrics_window_proof(secret: bytes, minute: int) -> str:
    return hmac.digest(
        secret, f"autplay.internal.api-metrics.v1\n{minute}".encode(), "sha256"
    ).hex()


def valid_metrics_window_proof(secret: bytes, proof: str) -> bool:
    minute = int(time()) // 60
    return re.fullmatch(r"[0-9a-f]{64}", proof) is not None and any(
        hmac.compare_digest(proof, metrics_window_proof(secret, slot))
        for slot in (minute, minute - 1)
    )


@dataclass(frozen=True, slots=True)
class ApiMetricsPeers:
    addresses: tuple[tuple[str, int], ...]
    secret: bytes = field(repr=False)

    @classmethod
    def from_config(cls, config: str, secret: bytes) -> ApiMetricsPeers:
        entries = tuple(item.strip() for item in config.split(","))
        if not 1 <= len(entries) <= 4 or len(set(entries)) != len(entries):
            raise ValueError("API metrics peers must list one to four distinct internal services")
        addresses = []
        for entry in entries:
            match = re.fullmatch(r"([a-z0-9][a-z0-9-]{0,62}):([1-9][0-9]{0,4})", entry)
            if match is None or int(match[2]) > 65_535:
                raise ValueError("API metrics peer must be an internal service name and port")
            addresses.append((match[1], int(match[2])))
        return cls(tuple(addresses), secret)

    def read(self) -> tuple[tuple[ApiMetricPoint, ...], int]:
        proof = metrics_window_proof(self.secret, int(time()) // 60)
        buckets: list[ApiWindowBucket] = []
        missing = 0
        for host, port in self.addresses:
            connection = HTTPConnection(host, port, timeout=1.0)
            try:
                connection.request("GET", METRICS_PATH, headers={METRICS_HEADER: proof})
                response = connection.getresponse()
                if response.status != 200:
                    raise ValueError("peer response unavailable")
                data = response.read(_MAX_RESPONSE_BYTES + 1)
                if len(data) > _MAX_RESPONSE_BYTES:
                    raise ValueError("peer response too large")
                buckets.extend(_parse_buckets(json.loads(data)))
            except OSError, HTTPException, ValueError, UnicodeError:
                missing += 1
            finally:
                connection.close()
        return api_window_points(buckets), missing


def _parse_buckets(document: object) -> tuple[ApiWindowBucket, ...]:
    if not isinstance(document, list) or len(document) > 30:
        raise ValueError("invalid metrics window")
    seen = set()
    points = []
    current = int(time()) // 60
    for row in document:
        if not isinstance(row, dict):
            raise ValueError("invalid metrics bucket")
        minute, errors, counts, maximum = (
            row.get("minute"),
            row.get("errors"),
            row.get("counts"),
            row.get("maximum_seconds"),
        )
        if (
            type(minute) is not int
            or minute in seen
            or not current - 31 <= minute <= current + 1
            or type(errors) is not int
            or not isinstance(counts, list)
            or len(counts) != len(Histogram.DEFAULT_BUCKETS)
            or any(type(count) is not int or not 0 <= count <= 10_000_000 for count in counts)
            or not 0 <= errors <= sum(counts)
            or not isinstance(maximum, (float, int))
            or not isfinite(maximum)
            or maximum < 0
        ):
            raise ValueError("invalid metrics bucket")
        seen.add(minute)
        points.append(ApiWindowBucket(minute, errors, tuple(counts), maximum))
    return tuple(points)
