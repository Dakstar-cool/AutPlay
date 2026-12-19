"""The coordinator counts occupied capacity without reading I/O target details."""

from datetime import UTC, datetime
from uuid import uuid4

from autplay.adapters.postgresql.models.resource_admission import ResourceAdmissionRow
from autplay.adapters.postgresql.resource_admission import SqlAlchemyResourceAdmissionRepository
from sqlalchemy import create_engine, func, select


def test_charged_with_column_scoped_reader(database_url: str) -> None:
    engine = create_engine(database_url)
    role = f"dispatch_reader_{uuid4().hex}"
    try:
        # Keep the temporary role and its grants in a transaction rolled back on close.
        with engine.connect() as connection:
            connection.exec_driver_sql(f"CREATE ROLE {role} NOLOGIN NOINHERIT")
            connection.exec_driver_sql(f"GRANT USAGE ON SCHEMA account TO {role}")
            connection.exec_driver_sql(f"GRANT SELECT ON account.resource_admission TO {role}")
            connection.exec_driver_sql(
                f"GRANT SELECT (operation_id, expires_at) ON account.resource_io_permit TO {role}"
            )
            connection.exec_driver_sql(
                f"GRANT SELECT (operation_id, closed_at) ON account.resource_io_execution TO {role}"
            )
            connection.exec_driver_sql(f"SET LOCAL ROLE {role}")
            charged = SqlAlchemyResourceAdmissionRepository.charged(datetime.now(UTC))
            assert (
                connection.scalar(
                    select(func.count()).select_from(ResourceAdmissionRow).where(charged)
                )
                == 0
            )
    finally:
        engine.dispose()
