"""Verify an exact clean restored checkpoint and apply a signed offline cutover."""

import argparse
import hashlib
import json
import os
import re
import ssl
import stat
import sys
from contextlib import contextmanager
from pathlib import Path
from urllib.parse import urlsplit

from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PublicKey
from sqlalchemy import create_engine, text

from calorie_app.modules.identity.deletion import configured_admin
from calorie_app.modules.identity.ledger_contract import (
    FencePin,
    Trust,
    digest,
    require,
    validate_restore,
    verify_ack,
)
from calorie_app.modules.identity.ledger_restore import read_json, snapshot_ack
from calorie_app.modules.identity.ledger_transport import HTTPSLedgerTransport


def canonical(proof):
    return (json.dumps(proof, sort_keys=True, separators=(",", ":")) + "\n").encode()


def photo_inventory(connection, root):
    require(root.is_dir() and not root.is_symlink(), "invalid_photo_root")
    require(
        not connection.scalar(text("SELECT EXISTS(SELECT FROM app.ai_cleanup_intents)")),
        "photo_cleanup_pending",
    )
    expected = {
        name: checksum
        for name, checksum in connection.execute(
            text(
                "SELECT a.storage_key || '.jpg', a.prepared_hash "
                "FROM app.ai_analyses a JOIN app.user_accounts u "
                "ON u.id=a.owner_id WHERE a.storage_key IS NOT NULL AND u.state='active'"
            )
        )
    }
    observed = {}
    for path in root.iterdir():
        mode = path.lstat()
        require(
            path.name in expected and stat.S_ISREG(mode.st_mode) and mode.st_nlink == 1,
            "unexpected_photo_object",
        )
        with path.open("rb") as photo:
            observed[path.name] = hashlib.file_digest(photo, "sha256").hexdigest()
        require(observed[path.name] == expected[path.name], "restored_photo_hash_mismatch")
    require(observed.keys() == expected.keys(), "missing_photo_object")
    return digest(canonical(observed))


def verify_accounts(connection, admin, targets):
    for target in targets:
        require(
            (target["stage"], target["outcome"]) == ("purge", "confirmed"),
            "unfinished_deletion",
        )
        result = connection.execute(
            text(
                "SELECT j.purged_at IS NOT NULL AND j.identity_confirmed_at IS NOT NULL "
                "AND j.account_id=CAST(:account_id AS uuid) AND j.issuer=:issuer "
                "AND j.subject=:subject AND j.expected_generation=:expected_generation "
                "AND j.deleting_generation=:deleting_generation "
                "AND d.operation_id=j.operation_id "
                "AND NOT EXISTS (SELECT FROM app.user_accounts a WHERE a.id=j.account_id "
                "OR (a.issuer=j.issuer AND a.subject=j.subject)) "
                "FROM app.account_deletion_jobs j JOIN app.deleted_subjects d "
                "ON (d.issuer,d.subject)=(j.issuer,j.subject) "
                "WHERE j.operation_id=CAST(:operation_id AS uuid)"
            ),
            target,
        ).scalar_one_or_none()
        require(result is True, "restored_account_not_purged")
        require(
            not admin.user_exists(target["issuer"], target["subject"]), "restored_identity_present"
        )


def verify_receiver(trust, envelopes, cutoff):
    url = os.environ["LEDGER_RECEIVER_URL"]
    transport = HTTPSLedgerTransport(
        url,
        bearer=os.environ["LEDGER_RECEIVER_TOKEN"],
        ssl_context=ssl.create_default_context(cafile=os.environ["LEDGER_RECEIVER_CA"]),
    )
    try:
        ack = transport.deliver(envelopes[-1])
        verify_ack(trust, ack)
        require(
            (ack["sequence"], ack["chain_hash"]) == (cutoff["sequence"], cutoff["chain_hash"]),
            "replacement_not_at_cutoff",
        )
    finally:
        transport.close()
    return url


@contextmanager
def locked_state(state):
    with (state / "deploy.lock").open("a+b") as lock:
        if os.name == "nt":
            import msvcrt

            lock.seek(0)
            msvcrt.locking(lock.fileno(), msvcrt.LK_NBLCK, 1)
        else:
            import fcntl

            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        yield


def prepare(connection, admin, args):
    pending = args.state / "recovery-pending"
    require(pending.is_file() and not pending.is_symlink(), "recovery_marker_required")
    require(not (args.state / "gateway" / "ready").exists(), "public_gateway_open")
    marker = pending.read_bytes()
    revision, host, _, coverage, manifest = marker.decode().splitlines()
    require(re.fullmatch(r"[a-f0-9]{40}", revision) is not None, "invalid_release_revision")
    require(coverage == "acknowledged", "snapshot_not_acknowledged")
    manifest_hash = digest(args.manifest.read_bytes())
    require(manifest_hash == manifest.split()[0], "recovery_snapshot_mismatch")
    settings = read_json(args.trust)
    trust = Trust(
        **settings["identity"],
        source_key=Path(settings["source_key_file"]).read_bytes(),
        ack_key=Path(settings["ack_key_file"]).read_bytes(),
    )
    fence = FencePin(**read_json(args.fence_pin))
    require(
        digest(args.fence_evidence.read_bytes()) == fence.fence_sha256, "fence_evidence_mismatch"
    )
    issuer = urlsplit(trust.issuer)
    expected_scope = "contract-test" if args.contract_test else "production"
    require(fence.scope == expected_scope, "unexpected_fence_scope")
    require(issuer.scheme == "https" and issuer.hostname == host, "restored_issuer_mismatch")
    require(trust.issuer in admin.configurations, "restored_issuer_unconfigured")
    discovery = admin.client.get(trust.issuer + "/.well-known/openid-configuration")
    require(
        discovery.status_code == 200 and discovery.json().get("issuer") == trust.issuer,
        "restored_issuer_unreachable",
    )
    if args.contract_test:
        require(host in {"localhost", "127.0.0.1", "::1"}, "nonlocal_contract_test")
    backup_point = snapshot_ack(connection, trust)
    cutoff, envelopes = read_json(args.cutoff), read_json(args.envelopes)
    result = validate_restore(
        trust, envelopes, backup_point=backup_point, cutoff=cutoff, fence_pin=fence
    )
    require(backup_point["sequence"] == cutoff["sequence"], "snapshot_must_be_at_cutoff")
    row = connection.execute(
        text(
            "SELECT s.epoch, i.sync_epoch, s.enabled, "
            "s.source_key=:source AND s.ack_key=:ack "
            "FROM app.deletion_ledger_source s CROSS JOIN app.installation_state i "
            "WHERE s.id=1 AND i.id=1 FOR UPDATE OF s"
        ),
        {"source": trust.source_key, "ack": trust.ack_key},
    ).one()
    require(row[2] and row[3], "restored_ledger_keys_mismatch")
    require(
        not connection.scalar(text("SELECT EXISTS(SELECT FROM app.sync_sessions)")),
        "old_sync_sessions_present",
    )
    verify_accounts(connection, admin, result["targets"])
    proof = {
        "version": 1,
        "scope": fence.scope,
        "release_revision": revision,
        "backup_manifest_sha256": manifest_hash,
        "pending_marker_sha256": digest(marker),
        "cutoff_sha256": digest(canonical(cutoff)),
        "sync_epoch": str(row[1]),
        "stream": trust.identity(),
        "issuer": trust.issuer,
        "targets_verified_absent": len(result["targets"]),
        "photo_inventory_sha256": photo_inventory(connection, args.photo_root),
        "photo_root": str(args.photo_root.resolve()),
        "replacement_receiver": verify_receiver(trust, envelopes, cutoff),
    }
    return proof, row[0] == row[1]


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("prepare", "apply"))
    for option in (
        "state",
        "manifest",
        "trust",
        "cutoff",
        "fence-pin",
        "fence-evidence",
        "envelopes",
        "photo-root",
    ):
        parser.add_argument("--" + option, required=True, type=Path)
    parser.add_argument("--contract-test", action="store_true")
    parser.add_argument(
        "--approval", type=Path, help="Detached Ed25519 signature over prepare JSON"
    )
    args = parser.parse_args(argv)
    engine, admin = None, None
    try:
        engine = create_engine(os.environ["LEDGER_RESTORE_DATABASE_URL"], hide_parameters=True)
        admin = configured_admin()
        with locked_state(args.state):
            with engine.begin() as connection:
                proof, already_rebound = prepare(connection, admin, args)
                proof_bytes = canonical(proof)
                approval_hash = digest(proof_bytes)
                receipt = {"type": "clean-checkpoint-cutover", "proof": proof}
                if already_rebound:
                    prior = connection.scalar(
                        text(
                            "SELECT receipt FROM app.deletion_ledger_restore_receipts "
                            "WHERE receipt_hash=:hash"
                        ),
                        {"hash": approval_hash},
                    )
                    require(
                        args.action == "apply" and prior == receipt, "target_not_restore_fenced"
                    )
                if args.action == "apply":
                    approval_key = args.state / "recovery-approval.pub"
                    require(
                        approval_key.is_file() and not approval_key.is_symlink(),
                        "approval_key_not_pinned",
                    )
                    key = serialization.load_pem_public_key(approval_key.read_bytes())
                    require(isinstance(key, Ed25519PublicKey), "invalid_approval_key")
                    key.verify(args.approval.read_bytes(), proof_bytes)
                    connection.execute(
                        text(
                            "UPDATE app.deletion_ledger_source SET epoch=CAST(:epoch AS uuid) "
                            "WHERE id=1"
                        ),
                        {"epoch": proof["sync_epoch"]},
                    )
                    connection.execute(
                        text(
                            "INSERT INTO app.deletion_ledger_restore_receipts "
                            "(receipt_hash,receipt) VALUES(:hash,CAST(:receipt AS jsonb)) "
                            "ON CONFLICT(receipt_hash) DO NOTHING"
                        ),
                        {"hash": approval_hash, "receipt": json.dumps(receipt)},
                    )
            if args.action == "apply":
                pending = args.state / "recovery-pending"
                pending.rename(args.state / ("recovery-approved-" + approval_hash))
        sys.stdout.buffer.write(proof_bytes)
        return 0
    except Exception as error:
        # Fence/contract codes are fixed strings. Provider and file details remain private.
        from calorie_app.modules.identity.ledger_contract import LedgerInvalid

        code = str(error) if isinstance(error, LedgerInvalid) else "verification_or_approval_failed"
        print(f"ledger_cutover_failed ({code}); keep recovery-pending", file=sys.stderr)
        return 2
    finally:
        if admin is not None:
            admin.close()
        if engine is not None:
            engine.dispose()


if __name__ == "__main__":
    raise SystemExit(main())
