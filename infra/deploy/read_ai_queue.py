"""Return a read-only aggregate using the API container's existing database role."""

import json
import os
import sys

from sqlalchemy import create_engine, text
from sqlalchemy.exc import SQLAlchemyError

QUEUE_SQL = """
WITH active AS (
    SELECT state, next_attempt_at, started_at, queue_deadline, processing_deadline, lease_until,
           statement_timestamp() AS checked_at
    FROM app.ai_jobs
    WHERE state IN ('queued', 'running')
)
SELECT count(*) FILTER (WHERE state = 'queued') AS queued,
       count(*) FILTER (WHERE state = 'queued' AND next_attempt_at <= checked_at) AS ready,
       count(*) FILTER (WHERE state = 'running') AS running,
       count(*) FILTER (WHERE state = 'running' AND lease_until <= checked_at) AS expired_leases,
       count(*) FILTER (WHERE (state = 'queued' AND started_at IS NULL AND queue_deadline <= checked_at)
                            OR processing_deadline <= checked_at) AS past_deadline,
       coalesce(floor(max(extract(epoch FROM checked_at - next_attempt_at)) FILTER (
           WHERE state = 'queued' AND next_attempt_at <= checked_at)), 0)::bigint AS oldest_ready_seconds
FROM active
"""


def main():
    enabled = os.environ.get("AI_OPENAI_LIVE_ENABLED", "false") == "true"
    try:
        engine = create_engine(
            os.environ["DATABASE_URL"], connect_args={"connect_timeout": 5}
        )
        with engine.connect() as connection:
            connection.execute(text("SET TRANSACTION READ ONLY"))
            connection.execute(text("SET LOCAL statement_timeout = '3000ms'"))
            counts = dict(connection.execute(text(QUEUE_SQL)).mappings().one())
    except (KeyError, SQLAlchemyError, ValueError):
        sys.exit("Could not read the aggregated AI queue state.")
    print(json.dumps({"enabled": enabled, **counts}))


if __name__ == "__main__":
    main()
