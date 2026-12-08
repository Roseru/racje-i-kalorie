"""One bounded export run; scheduling and production sink deployment belong to O3."""

import json
import os
import ssl
from contextlib import contextmanager

from sqlalchemy import create_engine

from calorie_app.modules.identity.ledger_transport import HTTPSLedgerTransport, export_once


@contextmanager
def configured_delivery():
    context = ssl.create_default_context(cafile=os.environ["LEDGER_RECEIVER_CA"])
    engine = create_engine(os.environ["LEDGER_EXPORT_DATABASE_URL"], hide_parameters=True)
    try:
        transport = HTTPSLedgerTransport(
            os.environ["LEDGER_RECEIVER_URL"],
            bearer=os.environ["LEDGER_RECEIVER_TOKEN"],
            ssl_context=context,
        )
        try:
            yield lambda: export_once(engine, transport)
        finally:
            transport.close()
    finally:
        engine.dispose()


def main():
    try:
        with configured_delivery() as deliver:
            print(json.dumps({"version": 1, "delivered_batches": deliver()}))
        return 0
    except Exception:
        print("Ledger delivery failed; completion remains blocked")
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
