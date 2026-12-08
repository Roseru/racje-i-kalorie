"""Run against a fresh PostgreSQL 17 database migrated to head as the migrator."""

import os
from uuid import uuid4

import pytest
from sqlalchemy import create_engine, text
from sqlalchemy.exc import DBAPIError

from calorie_app.health import EXPECTED_REVISION


@pytest.mark.integration
def test_nemesis_activation_at_current_revision():
    database_url = os.environ.get("TEST_DATABASE_URL")
    if not database_url:
        pytest.skip("Set TEST_DATABASE_URL to an isolated, migrated PostgreSQL database")

    engine = create_engine(database_url)
    try:
        # Closing the connection rolls back activation even when the test succeeds.
        with engine.connect() as connection:
            revisions = connection.scalars(text("SELECT version_num FROM app.alembic_version"))
            assert revisions.all() == [EXPECTED_REVISION]
            assert connection.scalar(text("SELECT app.e8n_gate()")) is False
            epoch = connection.scalar(text("SELECT sync_epoch FROM app.installation_state"))
            activate = text("SELECT app.e8n_activate(:epoch)")

            with pytest.raises(DBAPIError) as failure, connection.begin_nested():
                connection.execute(activate, {"epoch": uuid4()})
            assert failure.value.orig.sqlstate == "55000"

            connection.execute(activate, {"epoch": epoch})
            assert connection.scalar(text("SELECT app.e8n_gate()")) is True
    finally:
        engine.dispose()
