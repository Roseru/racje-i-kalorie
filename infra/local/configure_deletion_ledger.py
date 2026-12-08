"""Initialize the original deletion-ledger stream and print its receiver pin."""

import argparse
import json
import sys
from pathlib import Path
from urllib.parse import urlsplit
from uuid import UUID

import psycopg
from provision_deletion_operator import STARTUP_OPTIONS, verify_session


def configure(issuer: str, receiver_id: UUID, source_key: bytes, ack_key: bytes) -> dict:
    if len(source_key) != 32 or len(ack_key) != 32 or source_key == ack_key:
        raise ValueError("invalid keys")
    with psycopg.connect(
        "",
        options=STARTUP_OPTIONS,
        connect_timeout=10,
        client_encoding="UTF8",
        application_name="calorie-ledger-configure",
    ) as connection:
        verify_session(connection)
        installation, stream, anchor, receiver, stored_issuer, same_keys, ready = (
            connection.execute(
                """
                SELECT s.installation_id, s.stream_id, s.anchor_id, s.receiver_id, s.issuer,
                       s.source_key = %s AND s.ack_key = %s,
                       s.enabled AND s.epoch = i.sync_epoch
                  FROM app.deletion_ledger_source s CROSS JOIN app.installation_state i
                 WHERE s.id = 1 AND i.id = 1 FOR UPDATE OF s
                """,
                (source_key, ack_key),
            ).fetchone()
        )
        if receiver is None:
            connection.execute(
                "SELECT app.ledger_configure(%s,%s,%s,%s)",
                (issuer, receiver_id, source_key, ack_key),
            )
        elif not (ready and same_keys and receiver == receiver_id and stored_issuer == issuer):
            raise ValueError("stream pin mismatch or source fenced")
        pin = {
            "installation_id": str(installation),
            "stream_id": str(stream),
            "anchor_id": str(anchor),
            "receiver_id": str(receiver_id),
            "issuer": issuer,
        }
    return pin


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--issuer", required=True)
    parser.add_argument("--receiver-id", type=UUID, required=True)
    parser.add_argument("--source-key-file", type=Path, required=True)
    parser.add_argument("--ack-key-file", type=Path, required=True)
    parser.add_argument("--allow-local-http", action="store_true")
    args = parser.parse_args()
    try:
        url = urlsplit(args.issuer)
        if (
            not url.hostname
            or url.username is not None
            or url.query
            or url.fragment
            or not url.path.startswith("/realms/")
            or url.path.count("/") != 2
            or args.issuer.endswith("/")
            or "\\" in args.issuer
            or any(char.isspace() for char in args.issuer)
            or url.scheme != "https"
            and not (args.allow_local_http and url.scheme == "http" and url.hostname == "127.0.0.1")
        ):
            raise ValueError("invalid issuer")
        pin = configure(
            args.issuer,
            args.receiver_id,
            args.source_key_file.read_bytes(),
            args.ack_key_file.read_bytes(),
        )
    except Exception:
        # Libpq/SQL errors can contain private connection or query details.
        print("ledger_configuration_failed", file=sys.stderr)
        return 2
    print(json.dumps(pin))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
