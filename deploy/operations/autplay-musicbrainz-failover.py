#!/usr/bin/env python3
"""Select a MusicBrainz route through the local Xray RoutingService."""

from __future__ import annotations

import argparse
from copy import deepcopy
import ipaddress
import json
import logging
import subprocess
import time
from dataclasses import dataclass

BALANCER = "autplay-musicbrainz"
ROUTES = {"proxy": 10818, "autplay-musicbrainz-route": 10819}
PRIMARY, RESERVE = ROUTES
ARTIST = "20aafd54-f3a2-4855-a73e-0773ba70359a"
PROBES = (
    (f"artist/{ARTIST}?fmt=json", "id", ARTIST),
    (f"recording?artist={ARTIST}&limit=1&fmt=json", "recordings", list),
    (f"release?artist={ARTIST}&limit=1&fmt=json", "releases", list),
)
USER_AGENT = "AutPlay/0.3.7 (personal music library; https://github.com/Dakstar-cool/AutPlay)"


def configure(config: dict) -> dict:
    """Add MusicBrainz-only switching to a config containing both outbounds."""
    result = deepcopy(config)
    routing = result.setdefault("routing", {})
    rules = routing.setdefault("rules", [])
    if "api" in result or "balancers" in routing:
        raise ValueError("expected an Xray config without an existing routing API or balancer")
    if not set(ROUTES).issubset(outbound["tag"] for outbound in result["outbounds"]):
        raise ValueError("both MusicBrainz outbounds must already be present")
    result["api"] = {
        "tag": "autplay-musicbrainz-api", "listen": "127.0.0.1:10885", "services": ["RoutingService"],
    }
    routing["balancers"] = [{"tag": BALANCER, "selector": [PRIMARY]}]
    blocked = "autplay-musicbrainz-probe-denied"
    result["outbounds"].append({"tag": blocked, "protocol": "blackhole"})
    hosts = {"domain": ["full:musicbrainz.org"], "port": "443", "network": "tcp"}
    probe_rules = []
    for route, port in ROUTES.items():
        tag = f"autplay-musicbrainz-probe-{port}"
        result["inbounds"].append({"tag": tag, "port": port, "protocol": "socks", "listen": "0.0.0.0"})
        probe_rules.extend([
            {"type": "field", "inboundTag": [tag], "outboundTag": route, **hosts},
            {"type": "field", "inboundTag": [tag], "outboundTag": blocked},
        ])
    routing["rules"] = [*probe_rules, {"type": "field", "balancerTag": BALANCER, **hosts}, *rules]
    return result


@dataclass
class RouteHealth:
    route: str
    confirmations: int = 0

    def should_switch(self, active: str, backup: str) -> bool:
        # An upstream busy response is shared backpressure, not reason to change egress.
        if active == "failed" and backup == "healthy":
            self.confirmations += 1
        else:
            self.confirmations = 0
        return self.confirmations >= 2


def docker(*args: str) -> bytes:
    command = subprocess.run(["docker", *args], capture_output=True, timeout=10, check=True)
    return command.stdout


def xray(container: str, command: str, *arguments: str) -> bytes:
    return docker("exec", container, "/opt/xray/xray", "api", command,
                  "--server=127.0.0.1:10885", *arguments)


def active_route(container: str) -> str:
    result = json.loads(xray(container, "bi", "--json", BALANCER))["balancer"]
    route = result.get("override", {}).get("target", PRIMARY)
    if route not in ROUTES:
        raise ValueError("unrecognized MusicBrainz route")
    return route


def container_address(container: str, network: str) -> str:
    networks = json.loads(docker("inspect", "--format", "{{json .NetworkSettings.Networks}}", container))
    return str(ipaddress.IPv4Address(networks[network]["IPAddress"]))


def probe(address: str, route: str, index: int) -> str:
    path, field, expectation = PROBES[index % len(PROBES)]
    result = subprocess.run(
        ["curl", "--disable", "--silent", "--noproxy", "", "--socks5-hostname",
         f"{address}:{ROUTES[route]}", "--max-time", "6", "--max-filesize", "65536",
         "--user-agent", USER_AGENT, "--header", "Accept: application/json", "--write-out",
         "\n%{http_code}", f"https://musicbrainz.org/ws/2/{path}"],
        capture_output=True, timeout=8,
    )
    body, _, status = result.stdout.rpartition(b"\n")
    if status in {b"429", b"503"}:
        return "busy"
    if result.returncode or status != b"200":
        return "failed"
    try:
        value = json.loads(body)[field]
    except (ValueError, TypeError, KeyError):
        return "failed"
    valid = isinstance(value, list) if expectation is list else value == expectation
    return "healthy" if valid else "failed"


def run(container: str, network: str, check: bool) -> None:
    health = RouteHealth(PRIMARY)
    index = 0
    while True:
        address = container_address(container, network)
        route = active_route(container)
        if route != health.route:
            health = RouteHealth(route)
        backup = RESERVE if route == PRIMARY else PRIMARY
        result = probe(address, route, index)
        if check or result == "failed":
            time.sleep(2)
            backup_result = probe(address, backup, index)
        else:
            backup_result = "unchecked"
        if check:
            print(json.dumps({route: result, backup: backup_result}))
            return
        if health.should_switch(result, backup_result):
            xray(container, "bo", "-b", BALANCER, backup)
            if active_route(container) != backup:
                raise RuntimeError("Xray did not select the verified MusicBrainz route")
            logging.info("MusicBrainz route selected %s", backup)
            health = RouteHealth(backup)
        index += 1
        time.sleep(60 if "busy" in (result, backup_result) else 20)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--container", default="autplay-music-proxy")
    parser.add_argument("--network", default="autplay-production_default")
    parser.add_argument("--check", action="store_true")
    arguments = parser.parse_args()
    logging.basicConfig(level=logging.INFO)
    try:
        run(arguments.container, arguments.network, arguments.check)
    except (subprocess.SubprocessError, OSError, ValueError, KeyError, RuntimeError) as error:
        raise SystemExit(f"MusicBrainz route check failed ({type(error).__name__})") from None


if __name__ == "__main__":
    main()
