"""Privileged, fail-closed restore entry point; never opens traffic or purges data."""

import argparse
import json
import os
import sys
from pathlib import Path
from uuid import UUID

from sqlalchemy import create_engine, text

from calorie_app.modules.identity.ledger_contract import (
    ACK_DOMAIN,
    FencePin,
    Trust,
    digest,
    require,
    validate_restore,
    verify_ack,
)


def snapshot_ack(connection, trust):
    row = connection.execute(
        text(
            "SELECT s.installation_id,s.stream_id,s.anchor_id,s.receiver_id,s.issuer,"
            " r.sequence,r.chain_hash,r.mac FROM app.deletion_ledger_source s "
            "JOIN app.deletion_ledger_receipts r ON r.sequence=s.next_sequence-1 "
            "AND r.sequence=s.ack_sequence AND r.chain_hash=s.head_hash "
            "AND r.chain_hash=s.ack_hash AND r.receiver_id=s.receiver_id WHERE s.id=1"
        )
    ).one()
    identity = dict(zip(trust.identity(), (str(value) for value in row[:4]), strict=True))
    require(identity == trust.identity() and row[4] == trust.issuer, "restored_source_mismatch")
    ack = identity | dict(domain=ACK_DOMAIN, sequence=row[5], chain_hash=row[6], mac=row[7])
    verify_ack(trust, ack)
    return ack


def reconcile_restore(engine, trust, envelopes, *, backup_point, cutoff, fence_pin=None):
    result = validate_restore(
        trust, envelopes, backup_point=backup_point, cutoff=cutoff, fence_pin=fence_pin
    )
    with engine.begin() as connection:
        # Keep account locks before the source mutex, matching live producers.
        # O3 still must physically fence processes/provider credentials first.
        owners = sorted({entry["account_id"] for entry in result["targets"]})
        connection.execute(
            text("SELECT id FROM app.user_accounts WHERE id=ANY(:owners) ORDER BY id FOR UPDATE"),
            {"owners": [UUID(owner) for owner in owners]},
        )
        # Only the trusted restore controller/migrator can access these tables.
        pin = connection.execute(
            text(
                "SELECT installation_id,stream_id,anchor_id,receiver_id,issuer,"
                "next_sequence-1,head_hash "
                "FROM app.deletion_ledger_source WHERE id=1 FOR UPDATE"
            )
        ).one()
        require(
            tuple(str(v) for v in pin[:4]) == tuple(trust.identity().values())
            and pin[4] == trust.issuer,
            "restored_source_mismatch",
        )
        require(
            (pin[5], pin[6]) == (backup_point["sequence"], backup_point["chain_hash"]),
            "backup_snapshot_prefix_conflict",
        )
        connection.execute(text("UPDATE app.deletion_ledger_source SET enabled=false WHERE id=1"))
        for entry in sorted(result["targets"], key=lambda e: e["account_id"]):
            values = {
                k: entry[k]
                for k in (
                    "operation_id",
                    "account_id",
                    "issuer",
                    "subject",
                    "expected_generation",
                    "deleting_generation",
                )
            }
            for key in ("operation_id", "account_id"):
                values[key] = UUID(values[key])
            account = (
                connection.execute(
                    text(
                        "SELECT issuer,subject,generation,state FROM app.user_accounts "
                        "WHERE id=:account_id FOR UPDATE"
                    ),
                    values,
                )
                .mappings()
                .one_or_none()
            )
            if account is not None:
                require(
                    (account["issuer"], account["subject"]) == (entry["issuer"], entry["subject"]),
                    "restore_account_identity_conflict",
                )
                require(
                    (account["generation"], account["state"])
                    in {
                        (entry["expected_generation"], "active"),
                        (entry["deleting_generation"], "deleting"),
                    },
                    "restore_generation_conflict",
                )
            job = (
                connection.execute(
                    text(
                        "SELECT account_id,issuer,subject,expected_generation,deleting_generation "
                        "FROM app.account_deletion_jobs WHERE operation_id=:operation_id FOR UPDATE"
                    ),
                    values,
                )
                .mappings()
                .one_or_none()
            )
            if job is not None:
                require(all(job[k] == values[k] for k in job), "restore_job_conflict")
            connection.execute(
                text(
                    "INSERT INTO app._ledger_account_context "
                    "VALUES(txid_current(),:account_id,:operation_id)"
                ),
                values,
            )
            if job is None:
                connection.execute(
                    text(
                        "INSERT INTO app.account_deletion_jobs(operation_id,account_id,issuer,"
                        "subject,expected_generation,deleting_generation) VALUES(:operation_id,"
                        ":account_id,:issuer,:subject,:expected_generation,:deleting_generation)"
                    ),
                    values,
                )
            connection.execute(
                text(
                    "INSERT INTO app.deleted_subjects(issuer,subject,operation_id) "
                    "VALUES(:issuer,:subject,:operation_id) ON CONFLICT(issuer,subject) DO NOTHING"
                ),
                values,
            )
            block = connection.scalar(
                text(
                    "SELECT operation_id FROM app.deleted_subjects "
                    "WHERE issuer=:issuer AND subject=:subject"
                ),
                values,
            )
            require(block == values["operation_id"], "restore_subject_fence_conflict")
            if account is not None and account["state"] == "active":
                connection.execute(
                    text(
                        "UPDATE app.user_accounts SET state='deleting',"
                        "generation=:deleting_generation "
                        "WHERE id=:account_id"
                    ),
                    values,
                )
            connection.execute(
                text("DELETE FROM app._ledger_account_context WHERE transaction_id=txid_current()")
            )
        receipt = json.dumps(
            {"backup_point": backup_point, "cutoff": cutoff, "fence_pin": fence_pin.fields()},
            sort_keys=True,
        )
        connection.execute(
            text(
                "INSERT INTO app.deletion_ledger_restore_receipts(receipt_hash,receipt) "
                "VALUES(:hash,CAST(:receipt AS jsonb)) ON CONFLICT(receipt_hash) DO NOTHING"
            ),
            {"hash": digest(receipt.encode()), "receipt": receipt},
        )
    return result


def read_json(path):
    def reject_duplicates(pairs):
        result = dict(pairs)
        require(len(result) == len(pairs), "duplicate_json_field")
        return result

    return json.loads(path.read_bytes(), object_pairs_hook=reject_duplicates)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="action", required=True)
    snapshot = commands.add_parser("backup-point", help="Read the exact head ACK from the snapshot")
    replay = commands.add_parser("replay", help="Fence revived accounts in the restored snapshot")
    for command in (snapshot, replay):
        command.add_argument("--trust", required=True, type=Path)
    for option in ("backup-point", "cutoff", "fence-pin", "envelopes"):
        replay.add_argument("--" + option, required=True, type=Path)
    replay.add_argument("--contract-test", action="store_true")
    args = parser.parse_args(argv)
    engine = None
    try:
        settings = read_json(args.trust)
        trust = Trust(
            **settings["identity"],
            source_key=Path(settings["source_key_file"]).read_bytes(),
            ack_key=Path(settings["ack_key_file"]).read_bytes(),
        )
        engine = create_engine(os.environ["LEDGER_RESTORE_DATABASE_URL"], hide_parameters=True)
        if args.action == "backup-point":
            with engine.connect() as connection:
                report = snapshot_ack(connection, trust)
        else:
            fence = FencePin(**read_json(args.fence_pin))
            require(
                fence.scope == ("contract-test" if args.contract_test else "production"),
                "unexpected_fence_scope",
            )
            result = reconcile_restore(
                engine,
                trust,
                read_json(args.envelopes),
                backup_point=read_json(args.backup_point),
                cutoff=read_json(args.cutoff),
                fence_pin=fence,
            )
            report = {
                "version": result["version"],
                "source_frozen": result["source_frozen"],
                "reopen_authorized": result["reopen_authorized"],
                "replayed_targets": len(result["targets"]),
                "cleanup_complete": False,
            }
    except Exception:
        print("ledger_restore_failed; keep recovery-pending", file=sys.stderr)
        return 2
    finally:
        if engine is not None:
            engine.dispose()
    print(json.dumps(report))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
