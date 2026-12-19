"""Local owner selection, independent sampler and delegated host watchdog."""

import argparse
import time
from contextlib import suppress
from pathlib import Path
from uuid import UUID

from prometheus_client import CollectorRegistry
from sqlalchemy import Engine
from sqlalchemy.exc import SQLAlchemyError
from sqlalchemy.orm import sessionmaker

from autplay.adapters.postgresql.dispatch_control import choose, publish, rollout
from autplay.adapters.postgresql.dispatch_limits import read_control
from autplay.adapters.postgresql.dispatch_origin import recover_origin
from autplay.adapters.postgresql.runtime_database import create_resource_control_engine
from autplay.domain.dispatch import INTERVAL_SECONDS
from autplay.domain.resource_admission import ResourceAdmissionError
from autplay.runtime.dispatch_host import DelegatedGroups
from autplay.runtime.dispatch_monitor import DispatchMonitor
from autplay.runtime.dispatch_supervisor import (
    Supervisor,
    exclusive_writer,
    run_watch,
    service_groups,
)
from autplay.runtime.settings import load_worker_settings


class Coordinator:
    """One sampler. The persisted serial fences late results from other processes."""

    def __init__(self, engine: Engine, audio: Path, *, root: Path = Path("/sys/fs/cgroup")):
        self.sessions = sessionmaker(engine, expire_on_commit=False)
        self.sampler = DispatchMonitor(
            engine, CollectorRegistry(), shadow=False, audio_sample=audio, root=root
        )

    def tick(self) -> bool:
        with self.sessions() as session:
            view = read_control(session)
            if view is None or view.row.selected != "C":
                return False
            serial = view.row.serial
        start = time.monotonic()
        try:
            sample = self.sampler.pressure()
        except SQLAlchemyError, ResourceAdmissionError, ValueError, OSError, ArithmeticError:
            sample = None
        if time.monotonic() - start >= INTERVAL_SECONDS:
            sample = None
        with self.sessions.begin() as session:
            return publish(session, serial, sample)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="action", required=True)
    commands.add_parser("select").add_argument("mode", choices=("B", "C"))
    gate = commands.add_parser("rollout")
    gate.add_argument("feature", choices=("assignments", "extra_internet", "enrichment"))
    gate.add_argument("value", choices=("on", "off"))
    recovery = commands.add_parser("recover-origin")
    recovery.add_argument("job_id", type=UUID)
    recovery.add_argument("--apply", action="store_true")
    sampler = commands.add_parser("coordinator")
    sampler.add_argument("--audio", type=Path, required=True)
    sampler.add_argument(
        "--cgroup", type=Path, required=True, help="read-only measured workload group"
    )
    for name in ("watch", "supervise"):
        group = commands.add_parser(name).add_mutually_exclusive_group(required=True)
        group.add_argument("--group", action="append", help="service=inherited-directory-fd")
        if name == "supervise":
            group.add_argument("--systemd", action="store_true", help="named OpenFile descriptors")
    args = parser.parse_args()
    if args.action in ("watch", "supervise"):
        if args.group:
            pairs = [arg.split("=", 1) for arg in args.group]
            groups = DelegatedGroups({name: int(fd) for name, fd in pairs})
            if len(groups.groups) != len(pairs):
                raise ValueError("duplicate service")
        else:
            groups = service_groups()
        # No controller connection or database pool may be inherited across fork.
        with exclusive_writer(groups):
            if args.action == "supervise":
                Supervisor(groups).run()
            else:
                run_watch(groups)
        return
    engine = create_resource_control_engine(load_worker_settings())
    sessions = sessionmaker(engine, expire_on_commit=False)
    try:
        if args.action == "select":
            with sessions.begin() as session:
                choose(session, args.mode)
        elif args.action == "rollout":
            with sessions.begin() as session:
                rollout(session, args.feature, args.value == "on")
        elif args.action == "recover-origin":
            with sessions.begin() as session:
                result = recover_origin(session, args.job_id, apply=args.apply)
            print(result)
        elif args.action == "coordinator":
            coordinator = Coordinator(engine, args.audio, root=args.cgroup)
            while True:
                with suppress(SQLAlchemyError):
                    coordinator.tick()
                time.sleep(INTERVAL_SECONDS)
    finally:
        engine.dispose()


if __name__ == "__main__":
    main()
