"""Synthetic-only operator acceptance test for the Etap 1 loopback Docker lab."""

import argparse
import io
import ipaddress
import json
import os
import secrets
import socket
import ssl
import subprocess
import sys
import tarfile
import time
from contextlib import contextmanager
from datetime import UTC, datetime, timedelta
from pathlib import Path
from tempfile import TemporaryDirectory
from uuid import uuid4

import httpx
import psycopg
from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import rsa
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
from cryptography.x509.oid import NameOID
from fastapi.testclient import TestClient
from PIL import Image
from sqlalchemy import create_engine
from sqlalchemy.orm import sessionmaker

from calorie_app.core.config import Settings
from calorie_app.main import create_app
from calorie_app.modules.ai.cleanup import sweep
from calorie_app.modules.ai.storage import PhotoStorage, _Windows
from calorie_app.modules.identity.ledger_contract import digest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "infra/keycloak-native"))
from check_native_auth import Auth, claims, email_code  # noqa: E402

KC = "https://localhost:35474"
ISSUER = KC + "/realms/kalorie"
MAIL = "http://127.0.0.1:35476"
DB_HOST = "127.0.0.1:35473"
RECEIVER = ROOT / "infra/integration/ledger_receiver.py"
LOCAL = ROOT / "infra/local"
DELETION = ["-m", "calorie_app.modules.identity.deletion"]
RESTORE = ["-m", "calorie_app.modules.identity.ledger_restore"]
EXPORT = ["-m", "calorie_app.modules.identity.ledger_export"]
PG_CONTAINER = "calorie-etap1-deletion-lab-postgres-1"
RESTORED = "calorie_deletion_restore_old"
CLEAN_DB = "calorie_deletion_cutover_lab"
CLEAN_KC = "keycloak_deletion_cutover_lab"
CUTOVER = ["-m", "calorie_app.modules.identity.ledger_cutover"]


def command(*args, env, code=0, retry_provider=False):
    for _ in range(3 if retry_provider else 1):
        result = subprocess.run(
            [sys.executable, *args],
            env=env,
            capture_output=True,
            text=True,
            timeout=75,
            check=False,
        )
        if result.returncode == code:
            return result.stdout
        if result.returncode != 2 or result.stderr.strip() != "identity_provider_unavailable":
            break
    raise RuntimeError(f"{args[0]} returned {result.returncode}: {result.stderr.strip()}")


def receiver_files(folder, pin):
    key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "synthetic ledger")])
    now = datetime.now(UTC)
    cert = (
        x509.CertificateBuilder()
        .subject_name(name)
        .issuer_name(name)
        .public_key(key.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(now - timedelta(minutes=1))
        .not_valid_after(now + timedelta(hours=1))
        .add_extension(
            x509.SubjectAlternativeName([x509.IPAddress(ipaddress.ip_address("127.0.0.1"))]), False
        )
        .sign(key, hashes.SHA256())
    )
    certificate, private = folder / "cert.pem", folder / "tls.key"
    certificate.write_bytes(cert.public_bytes(serialization.Encoding.PEM))
    private.write_bytes(
        key.private_bytes(
            serialization.Encoding.PEM,
            serialization.PrivateFormat.PKCS8,
            serialization.NoEncryption(),
        )
    )
    bearer = secrets.token_urlsafe(32)
    (folder / "bearer").write_text(bearer, encoding="ascii")
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = sock.getsockname()[1]
    settings = folder / "receiver.json"
    settings.write_text(
        json.dumps(
            {
                "database": str(folder / "receiver.sqlite"),
                "identity": pin,
                "port": port,
                "source_key_file": str(folder / "source.key"),
                "ack_key_file": str(folder / "ack.key"),
                "bearer_file": str(folder / "bearer"),
                "tls_cert": str(certificate),
                "tls_key": str(private),
            }
        ),
        encoding="utf-8",
    )
    return settings, {
        "LEDGER_RECEIVER_CA": str(certificate),
        "LEDGER_RECEIVER_TOKEN": bearer,
        "LEDGER_RECEIVER_URL": f"https://127.0.0.1:{port}/v1/batches",
    }


def setup_keycloak(config, keycloak_tls):
    with httpx.Client(base_url=KC, verify=keycloak_tls, trust_env=False, timeout=30) as client:
        deadline = time.monotonic() + 180
        while time.monotonic() < deadline:
            try:
                metadata = client.get("/realms/kalorie/.well-known/openid-configuration", timeout=5)
                if metadata.status_code == 200 and metadata.json()["issuer"] == ISSUER:
                    break
            except httpx.TransportError:
                pass
            time.sleep(2)
        else:
            raise RuntimeError("synthetic Keycloak issuer did not become ready")
        token = (
            client.post(
                "/realms/master/protocol/openid-connect/token",
                data={
                    "username": "lab-admin",
                    "password": "synthetic-kc-admin",
                    "grant_type": "password",
                    "client_id": "admin-cli",
                },
            )
            .raise_for_status()
            .json()["access_token"]
        )
        client.headers["Authorization"] = "Bearer " + token
        path = "/admin/realms/kalorie"
        client.put(
            path,
            json={
                "smtpServer": {
                    "host": "mailpit",
                    "port": "1025",
                    "from": "lab@example.invalid",
                    "auth": "false",
                    "starttls": "false",
                    "ssl": "false",
                }
            },
        ).raise_for_status()
        client_id = "deletion-lab-" + secrets.token_hex(4)
        secret = secrets.token_urlsafe(32)
        response = client.post(
            path + "/clients",
            json={
                "clientId": client_id,
                "enabled": True,
                "secret": secret,
                "publicClient": False,
                "serviceAccountsEnabled": True,
                "standardFlowEnabled": False,
                "directAccessGrantsEnabled": False,
                "protocol": "openid-connect",
            },
        ).raise_for_status()
        client_uuid = response.headers["Location"].rsplit("/", 1)[1]
        scopes = client.get(path + "/client-scopes").raise_for_status().json()
        (admin_scope,) = (scope["id"] for scope in scopes if scope["name"] == "kc-admin-api")
        client.put(
            f"{path}/clients/{client_uuid}/default-client-scopes/{admin_scope}"
        ).raise_for_status()
        service = (
            client.get(f"{path}/clients/{client_uuid}/service-account-user")
            .raise_for_status()
            .json()
        )
        (management,) = (
            client.get(path + "/clients", params={"clientId": "realm-management"})
            .raise_for_status()
            .json()
        )
        management_id = management["id"]
        role = (
            client.get(f"{path}/clients/{management_id}/roles/manage-users")
            .raise_for_status()
            .json()
        )
        client.post(
            f"{path}/users/{service['id']}/role-mappings/clients/{management_id}", json=[role]
        ).raise_for_status()
    config.write_text(
        json.dumps(
            [
                {
                    "issuer": ISSUER,
                    "admin_base_url": KC,
                    "realm": "kalorie",
                    "client_id": client_id,
                    "client_secret": secret,
                }
            ]
        ),
        encoding="utf-8",
    )


def register(keycloak_tls):
    username = "deletion-lab-" + secrets.token_hex(5)
    address = username + "@example.test"
    auth = Auth(ISSUER, keycloak_tls)
    first = auth.start("registrations")
    assert first["step"] == "email"
    pending = auth.request(first["action"], {"email": address})
    assert pending["step"] == "email_code"
    form = auth.request(pending["action"], {"code": email_code(MAIL, address)})
    assert form["step"] == "register"
    password = secrets.token_urlsafe(32)
    callback = auth.request(
        form["action"],
        {
            "email": address,
            "username": username,
            "password": password,
            "password-confirm": password,
        },
    )
    code, tokens = auth.tokens(callback)
    assert code == 200 and claims(tokens["id_token"])["email_verified"] is True
    return tokens | {"lab_username": username, "lab_password": password}


def bootstrap(api, headers):
    return api.post("/api/v1/me/bootstrap", headers=headers | {"Idempotency-Key": str(uuid4())})


def write_diary(api, headers, account):
    snapshot = api.get("/api/v1/sync/pull", headers=headers).raise_for_status().json()
    epoch = account["sync_epoch"]
    response = api.post(
        "/api/v1/sync/push",
        headers=headers,
        json={
            "protocol_version": 1,
            "sync_epoch": epoch,
            "checkpoint": snapshot["checkpoint"],
            "operations": [
                {
                    "operation_id": str(uuid4()),
                    "entity_type": "weight",
                    "entity_id": str(uuid4()),
                    "action": "upsert",
                    "base_revision": None,
                    "sync_epoch": epoch,
                    "payload": {
                        "weight_kg": "80",
                        "occurred_at": "2026-10-10T10:00:00Z",
                        "local_date": "2026-10-10",
                        "time_zone": "Europe/Warsaw",
                    },
                }
            ],
        },
    ).raise_for_status()
    assert response.json()["results"][0]["status"] == "accepted"


def docker_pg(*args, data=None):
    return subprocess.run(
        ["docker", "exec", "-i", PG_CONTAINER, *args],
        input=data,
        stdout=subprocess.PIPE,
        check=True,
        timeout=180,
    ).stdout


def add_photo_fixture(db, owner, root):
    buffer = io.BytesIO()
    Image.new("RGB", (4, 4), "blue").save(buffer, "JPEG")
    image = buffer.getvalue()
    key = uuid4().hex
    PhotoStorage(root).activate(key, image)
    db.execute(
        """INSERT INTO app.ai_analyses(id,owner_id,generation,sync_epoch,profile,original_hash,
          prepared_hash,width,height,storage_key,accepted_at,photo_expires_at,state)
          SELECT gen_random_uuid(),%s,1,sync_epoch,'{}',%s,%s,4,4,%s,
                 statement_timestamp(),statement_timestamp()+interval '24 hours','queued'
          FROM app.installation_state WHERE id=1""",
        (owner, digest(image), digest(image), key),
    )
    return root / (key + ".jpg")


def exercise(env, receiver_options, keycloak_tls, photo_root):
    settings = Settings(
        _env_file=None,
        environment="test",
        db_connect_timeout=15,
        db_statement_timeout_ms=30000,
        oidc_jwks_timeout_seconds=10,
        catalog_page_token_secret=secrets.token_hex(32),
        oidc_issuer=ISSUER,
        oidc_jwks_url=ISSUER + "/protocol/openid-connect/certs",
        oidc_ca_bundle=Path(env["KEYCLOAK_ADMIN_CA"]),
        database_url=f"postgresql+psycopg://calorie_app_api:synthetic-api@{DB_HOST}/calorie_app",
    )
    with (
        TestClient(create_app(settings)) as api,
        psycopg.connect(
            "host=127.0.0.1 port=35473 user=postgres dbname=calorie_app password=synthetic-admin",
            autocommit=True,
        ) as db,
    ):
        api.get("/health/ready").raise_for_status()
        control = register(keycloak_tls)
        control_headers = {"Authorization": "Bearer " + control["access_token"]}
        bootstrap(api, control_headers).raise_for_status()
        targets = []
        for with_diary in (True, False):
            tokens = register(keycloak_tls)
            subject = claims(tokens["access_token"])["sub"]
            headers = {"Authorization": "Bearer " + tokens["access_token"]}
            assert (
                db.execute(
                    "SELECT id FROM app.user_accounts WHERE subject=%s", (subject,)
                ).fetchone()
                is None
            )
            operation = ("--operation-id", str(uuid4()))
            if with_diary:
                account = bootstrap(api, headers).raise_for_status().json()
                owner = account["account_id"]
                write_diary(api, headers, account)
                snapshot = api.get("/api/v1/sync/pull", headers=headers).raise_for_status().json()
                assert snapshot["entities"]
                photo = add_photo_fixture(db, owner, photo_root)
                assert photo.is_file()
                photo_before = photo.name, photo.read_bytes()
                # The exact snapshot head must already carry a durable receiver ACK.
                command(*EXPORT, env=env | receiver_options)
                archive = docker_pg("pg_dump", "-U", "postgres", "-Fc", "calorie_app")
                restored_target = owner, subject, headers
                command(
                    *DELETION,
                    "begin",
                    *operation,
                    "--account-id",
                    owner,
                    "--expected-generation",
                    str(account["account_generation"]),
                    env=env,
                )
            else:
                intake = json.loads(
                    command(
                        *DELETION,
                        "begin-identity",
                        *operation,
                        "--issuer",
                        ISSUER,
                        "--subject",
                        subject,
                        env=env,
                    )
                )
                owner = intake["account_id"]
                assert db.execute(
                    "SELECT count(*) FROM app.online_receipts WHERE owner_id=%s", (owner,)
                ).fetchone() == (0,)
            targets.append((subject, tokens))
            # The receiver has no ACK for begin. A fresh bootstrap is blocked.
            command(*DELETION, "resume", *operation, env=env, code=2)
            pending = json.loads(command(*DELETION, "status", *operation, env=env))
            assert pending["provider_result"] is None and not pending["ledger_complete"]
            assert bootstrap(api, headers).status_code == 403
            with httpx.Client(verify=keycloak_tls, trust_env=False) as http:
                userinfo = http.get(ISSUER + "/protocol/openid-connect/userinfo", headers=headers)
                assert userinfo.status_code == 200 and userinfo.json()["sub"] == subject
            result = json.loads(
                command(
                    *DELETION,
                    "resume",
                    *operation,
                    "--deliver",
                    env=env | receiver_options,
                    retry_provider=True,
                )
            )
            assert result["ledger_complete"] and result["purged_at"]
            assert result == json.loads(
                command(*DELETION, "resume", *operation, "--deliver", env=env | receiver_options)
            )
            assert (
                db.execute("SELECT id FROM app.user_accounts WHERE id=%s", (owner,)).fetchone()
                is None
            )
            assert db.execute(
                "SELECT count(*) FROM app.weights WHERE owner_id=%s", (owner,)
            ).fetchone() == (0,)
            assert db.execute(
                "SELECT 1 FROM app.deleted_subjects WHERE issuer=%s AND subject=%s",
                (ISSUER, subject),
            ).fetchone()
            assert api.get("/api/v1/sync/pull", headers=headers).status_code == 403
            assert bootstrap(api, headers).status_code == 403
            with httpx.Client(verify=keycloak_tls, trust_env=False) as http:
                refresh = http.post(
                    ISSUER + "/protocol/openid-connect/token",
                    data={
                        "grant_type": "refresh_token",
                        "client_id": "calorie-android",
                        "refresh_token": tokens["refresh_token"],
                    },
                )
                assert refresh.status_code == 400
            print(
                f"PASS deletion, ACK, replay and access revocation with_diary={with_diary}",
                flush=True,
            )
        assert api.get("/api/v1/sync/pull", headers=control_headers).status_code == 200
        ack, next_sequence = db.execute(
            "SELECT ack_sequence,next_sequence FROM app.deletion_ledger_source"
        ).fetchone()
        assert ack == next_sequence - 1 and ack >= 13
        print(
            f"PASS isolated control identity and {ack} durable events including anchor", flush=True
        )
    engine = create_engine(env["DELETION_INTAKE_DATABASE_URL"], hide_parameters=True)
    try:
        result = sweep(engine, sessionmaker(engine), photo_root)
    finally:
        engine.dispose()
    assert result["storage_available"] and result["removed"] == 1 and not photo.exists()
    print("PASS application purge queued photo cleanup and the worker removed the file", flush=True)
    return archive, restored_target, settings, control, targets, photo_before


def exercise_restore(folder, receiver, env, snapshot, fence, cutoff, envelopes):
    archive, (owner, subject, headers), settings, _, _, photo_before = snapshot
    docker_pg("createdb", "-U", "postgres", "-O", "calorie_app_migrator", RESTORED)
    docker_pg("pg_restore", "-U", "postgres", "--exit-on-error", "-d", RESTORED, data=archive)
    old_photos = folder / "old-photos"
    old_photos.mkdir()
    (old_photos / photo_before[0]).write_bytes(photo_before[1])
    restored_env = env | {
        "LEDGER_RESTORE_DATABASE_URL": f"postgresql+psycopg://calorie_app_migrator:synthetic-migrator@{DB_HOST}/{RESTORED}",
    }
    backup_point = folder / "backup-point.json"
    backup_point.write_text(
        command(*RESTORE, "backup-point", "--trust", receiver, env=restored_env), encoding="utf-8"
    )
    replay_args = (
        *RESTORE,
        "replay",
        "--trust",
        receiver,
        "--backup-point",
        backup_point,
        "--cutoff",
        cutoff,
        "--fence-pin",
        fence,
        "--envelopes",
        envelopes,
    )
    command(*replay_args, env=restored_env, code=2)  # test-only fence is refused by default
    dsn = f"host=127.0.0.1 port=35473 user=postgres dbname={RESTORED} password=synthetic-admin"
    with psycopg.connect(dsn, autocommit=True) as db:
        assert db.execute(
            "SELECT state FROM app.user_accounts WHERE id=%s", (owner,)
        ).fetchone() == ("active",)
        expected = {
            "version": 1,
            "source_frozen": True,
            "reopen_authorized": False,
            "replayed_targets": 2,
            "cleanup_complete": False,
        }
        for _ in range(2):
            replay = json.loads(command(*replay_args, "--contract-test", env=restored_env))
            assert replay == expected
        assert db.execute(
            "SELECT state FROM app.user_accounts WHERE id=%s", (owner,)
        ).fetchone() == ("deleting",)
        assert db.execute("SELECT app.subject_blocked(%s,%s)", (ISSUER, subject)).fetchone() == (
            True,
        )
        assert db.execute("SELECT enabled FROM app.deletion_ledger_source").fetchone() == (False,)
        assert db.execute(
            "SELECT count(*) FROM app.deletion_ledger_restore_receipts"
        ).fetchone() == (1,)
    settings = settings.model_copy(
        update={
            "database_url": type(settings.database_url)(
                f"postgresql+psycopg://calorie_app_api:synthetic-api@{DB_HOST}/{RESTORED}"
            )
        }
    )
    with TestClient(create_app(settings)) as restored_api:
        assert restored_api.get("/api/v1/sync/pull", headers=headers).status_code == 403
        assert bootstrap(restored_api, headers).status_code == 403
    print(
        "PASS pre-deletion pg_dump replay blocked erased identity; recovery remains pending",
        flush=True,
    )


def lab_compose(*args, env=None):
    subprocess.run(
        [
            "docker",
            "compose",
            "-f",
            ROOT / "infra/integration/compose.operator-deletion-lab.yaml",
            *args,
        ],
        env=env,
        check=True,
        timeout=180,
    )


def dump_and_fence(folder, receiver, pin, env, photo_root):
    lab_compose("stop", "-t", "40", "keycloak")
    keycloak = "calorie-etap1-deletion-lab-keycloak-1"
    state = subprocess.check_output(
        ["docker", "inspect", "-f", "{{.State.Running}}", keycloak], text=True, timeout=20
    ).strip()
    assert state == "false"
    for db in ("calorie_app", "keycloak"):
        (folder / (db + ".dump")).write_bytes(docker_pg("pg_dump", "-U", "postgres", "-Fc", db))
    with tarfile.open(folder / "photo.tar.gz", "w:gz") as archive:
        archive.add(photo_root, arcname=".")
    manifest = folder / "SHA256SUMS"
    manifest.write_text(
        "".join(
            f"{digest((folder / item).read_bytes())}  {item}\n"
            for item in ("calorie_app.dump", "keycloak.dump", "photo.tar.gz")
        ),
        encoding="ascii",
    )
    for db in ("calorie_app", "keycloak"):
        docker_pg(
            "psql",
            "-U",
            "postgres",
            "-d",
            "postgres",
            "-v",
            "ON_ERROR_STOP=1",
            "-c",
            f"ALTER DATABASE {db} ALLOW_CONNECTIONS false",
        )
    source = docker_pg(
        "psql",
        "-U",
        "postgres",
        "-d",
        "postgres",
        "-Atc",
        "SELECT count(*) FROM pg_database WHERE datname IN ('calorie_app','keycloak') "
        "AND NOT datallowconn",
    )
    assert source.strip() == b"2"
    proof, fence = folder / "fence-evidence.json", folder / "test-fence.json"
    proof.write_bytes(
        json.dumps(
            {
                "original_keycloak_stopped": state == "false",
                "source_db_connections_disabled": 2,
                "application_processes": "source ASGI test client and exporter closed",
            },
            sort_keys=True,
        ).encode()
    )
    fence.write_text(
        json.dumps(
            {
                **{
                    key: pin[key]
                    for key in ("installation_id", "stream_id", "anchor_id", "receiver_id")
                },
                "fence_id": str(uuid4()),
                "fence_sha256": digest(proof.read_bytes()),
                "scope": "contract-test",
            }
        ),
        encoding="utf-8",
    )
    cutoff, envelopes = folder / "cutoff.json", folder / "envelopes.json"
    command(
        RECEIVER,
        "freeze",
        "--settings",
        receiver,
        "--fence-pin",
        fence,
        "--output",
        cutoff,
        env=env,
    )
    command(RECEIVER, "export", "--settings", receiver, "--output", envelopes, env=env)
    return manifest, proof, fence, cutoff, envelopes


def restored_api_settings(settings, database):
    url = f"postgresql+psycopg://calorie_app_api:synthetic-api@{DB_HOST}/{database}"
    return settings.model_copy(update={"database_url": type(settings.database_url)(url)})


def wait_keycloak(keycloak_tls):
    with httpx.Client(verify=keycloak_tls, trust_env=False, timeout=5) as client:
        deadline = time.monotonic() + 240
        while time.monotonic() < deadline:
            try:
                ready = client.get(ISSUER + "/.well-known/openid-configuration")
                if ready.status_code == 200 and ready.json()["issuer"] == ISSUER:
                    return
            except httpx.TransportError:
                pass
            time.sleep(2)
    raise RuntimeError("restored synthetic Keycloak did not become ready")


def restore_pair(folder, env, keycloak_tls):
    for name, owner, filename in (
        (CLEAN_DB, "calorie_app_migrator", "calorie_app.dump"),
        (CLEAN_KC, "keycloak", "keycloak.dump"),
    ):
        docker_pg("createdb", "-U", "postgres", "-O", owner, name)
        docker_pg(
            "pg_restore",
            "-U",
            "postgres",
            "--exit-on-error",
            "-d",
            name,
            data=(folder / filename).read_bytes(),
        )
    docker_pg(
        "psql",
        "-U",
        "postgres",
        "-d",
        CLEAN_DB,
        "-v",
        "ON_ERROR_STOP=1",
        "-c",
        "BEGIN; UPDATE app.nemesis_control SET enabled=false; "
        "UPDATE app.installation_state SET sync_epoch=gen_random_uuid() WHERE id=1; "
        "DELETE FROM app.sync_sessions; UPDATE app.ai_controls SET dispatch_open=false, "
        "closed_at=coalesce(closed_at,clock_timestamp()) WHERE id=1; COMMIT",
    )
    root = folder / "restored-photos"
    root.mkdir(mode=0o700)
    with tarfile.open(folder / "photo.tar.gz") as archive:
        archive.extractall(root, filter="data")
    lab_compose(
        "up",
        "-d",
        "--no-deps",
        "--force-recreate",
        "keycloak",
        env=env | {"DELETION_LAB_KEYCLOAK_DATABASE": CLEAN_KC},
    )
    wait_keycloak(keycloak_tls)
    return root


def exercise_cutover(folder, receiver, pin, env, photo_root, keycloak_tls, snapshot):
    manifest, evidence, fence, cutoff, envelopes = dump_and_fence(
        folder, receiver, pin, env, photo_root
    )
    restored_photos = restore_pair(folder, env, keycloak_tls)
    exercise_restore(folder, receiver, env, snapshot, fence, cutoff, envelopes)

    replacement_dir = folder / "replacement"
    replacement_dir.mkdir(mode=0o700)
    for name in ("source.key", "ack.key"):
        (replacement_dir / name).write_bytes((folder / name).read_bytes())
    replacement, options = receiver_files(replacement_dir, pin)
    replacement_db = replacement_dir / "receiver.sqlite"
    command(
        RECEIVER,
        "seed-replacement",
        "--settings",
        receiver,
        "--fence-pin",
        fence,
        "--output",
        replacement_db,
        env=env,
    )
    runtime = folder / "recovery-state"
    runtime.mkdir()
    pending = runtime / "recovery-pending"
    pending.write_text(
        f"{'a' * 40}\nlocalhost\nsynthetic\nacknowledged\n"
        f"{digest(manifest.read_bytes())}  SHA256SUMS\n",
        encoding="utf-8",
    )
    dsn = f"postgresql+psycopg://calorie_app_migrator:synthetic-migrator@{DB_HOST}/{CLEAN_DB}"
    cutover_env = env | options | {"LEDGER_RESTORE_DATABASE_URL": dsn}
    args = (
        "--state",
        runtime,
        "--manifest",
        manifest,
        "--trust",
        receiver,
        "--cutoff",
        cutoff,
        "--fence-pin",
        fence,
        "--fence-evidence",
        evidence,
        "--envelopes",
        envelopes,
        "--photo-root",
        restored_photos,
    )
    with running_receiver(replacement, options, cutover_env):
        command(*CUTOVER, "prepare", *args, env=cutover_env, code=2)
        wrong_db = cutover_env | {"LEDGER_RESTORE_DATABASE_URL": dsn.replace(CLEAN_DB, RESTORED)}
        command(*CUTOVER, "prepare", *args, "--contract-test", env=wrong_db, code=2)
        # A resurrected/untracked photo object blocks the clean-pair candidate.
        bad_photo = restored_photos / snapshot[5][0]
        bad_photo.write_bytes(snapshot[5][1])
        command(*CUTOVER, "prepare", *args, "--contract-test", env=cutover_env, code=2)
        bad_photo.unlink()
        proof = command(*CUTOVER, "prepare", *args, "--contract-test", env=cutover_env).encode()
        assert json.loads(proof)["targets_verified_absent"] == 2 and pending.exists()
        key = Ed25519PrivateKey.generate()
        signature, pub = folder / "lab-approval.sig", runtime / "recovery-approval.pub"
        approval = ("--approval", signature)
        pub.write_bytes(
            key.public_key().public_bytes(
                serialization.Encoding.PEM, serialization.PublicFormat.SubjectPublicKeyInfo
            )
        )
        signature.write_bytes(key.sign(b"wrong candidate"))
        command(*CUTOVER, "apply", *args, "--contract-test", *approval, env=cutover_env, code=2)
        assert pending.is_file()
        signature.write_bytes(key.sign(proof))
        assert (
            command(
                *CUTOVER, "apply", *args, "--contract-test", *approval, env=cutover_env
            ).encode()
            == proof
        )
        assert not pending.exists() and len(list(runtime.glob("recovery-approved-*"))) == 1
        assert not (runtime / "gateway" / "ready").exists()
        export_db = env["LEDGER_EXPORT_DATABASE_URL"].replace("/calorie_app", "/" + CLEAN_DB)
        command(*EXPORT, env=cutover_env | {"LEDGER_EXPORT_DATABASE_URL": export_db})

        _, _, settings, control, targets, _ = snapshot
        # Return through fresh login and the ordinary API, after the signed synthetic handoff.
        auth = Auth(ISSUER, keycloak_tls)
        login = auth.start("auth")
        callback = auth.request(
            login["action"],
            {"username": control["lab_username"], "password": control["lab_password"]},
        )
        code, tokens = auth.tokens(callback)
        assert code == 200
        headers = {"Authorization": "Bearer " + tokens["access_token"]}
        with TestClient(create_app(restored_api_settings(settings, CLEAN_DB))) as api:
            account = bootstrap(api, headers).raise_for_status().json()
            write_diary(api, headers, account)
            assert (
                api.get("/api/v1/sync/pull", headers=headers).raise_for_status().json()["entities"]
            )
            for _, deleted in targets:
                old_header = {"Authorization": "Bearer " + deleted["access_token"]}
                assert bootstrap(api, old_header).status_code in (401, 403)
                revoked = Auth(ISSUER, keycloak_tls)
                form = revoked.start("auth")
                denied = revoked.request(
                    form["action"],
                    {
                        "username": deleted["lab_username"],
                        "password": deleted["lab_password"],
                    },
                )
                assert isinstance(denied, dict) and denied["step"] == "login"
    print(
        "PASS clean pair and signed cutover; deleted identities denied; control writes and reads",
        flush=True,
    )


@contextmanager
def running_receiver(receiver, options, env):
    with subprocess.Popen(
        [sys.executable, RECEIVER, "serve", "--settings", receiver], env=env
    ) as server:
        try:
            with httpx.Client(
                verify=ssl.create_default_context(cafile=options["LEDGER_RECEIVER_CA"]),
                trust_env=False,
                timeout=3,
            ) as client:
                for _ in range(50):
                    try:
                        assert client.post(options["LEDGER_RECEIVER_URL"]).status_code == 401
                        break
                    except httpx.TransportError:
                        time.sleep(0.2)
                else:
                    raise RuntimeError("receiver did not start")
            yield
        finally:
            server.terminate()
            server.wait(timeout=10)


def main(folder):
    for service, port in (("postgres", 35473), ("proxy", 35474), ("mailpit", 35476)):
        container = f"calorie-etap1-deletion-lab-{service}-1"
        inspected = subprocess.check_output(["docker", "inspect", container], timeout=30)
        (info,) = json.loads(inspected)
        assert (
            info["Config"]["Labels"]["com.docker.compose.project"] == "calorie-etap1-deletion-lab"
        )
        assert any(
            rule["HostIp"] == "127.0.0.1" and rule["HostPort"] == str(port)
            for bindings in info["NetworkSettings"]["Ports"].values()
            for rule in bindings or ()
        ), "expected isolated lab port binding"
    env = os.environ | {
        "PGHOST": "127.0.0.1",
        "PGPORT": "35473",
        "PGDATABASE": "calorie_app",
        "PGUSER": "postgres",
        "PGPASSWORD": "synthetic-admin",
        "DELETION_INTAKE_DATABASE_URL": f"postgresql+psycopg://calorie_app_migrator:synthetic-migrator@{DB_HOST}/calorie_app",
    }
    for role in ("operator", "exporter"):
        password = secrets.token_hex(24)
        prefix = f"DELETION_{role.upper()}"
        print(
            command(
                LOCAL / f"provision_deletion_{role}.py",
                env=env
                | {
                    f"{prefix}_LOGIN": f"deletion_lab_{role}",
                    f"{prefix}_PASSWORD": password,
                },
            ).strip(),
            flush=True,
        )
        dsn = f"postgresql+psycopg://deletion_lab_{role}:{password}@{DB_HOST}/calorie_app"
        env["DELETION_DATABASE_URL" if role == "operator" else "LEDGER_EXPORT_DATABASE_URL"] = dsn
    ca = folder / "keycloak-ca.crt"
    ca.write_bytes(
        subprocess.check_output(
            [
                "docker",
                "exec",
                "calorie-etap1-deletion-lab-proxy-1",
                "cat",
                "/data/caddy/pki/authorities/local/root.crt",
            ],
            timeout=30,
        )
    )
    keycloak_tls = ssl.create_default_context(cafile=str(ca))
    env["KEYCLOAK_ADMIN_CA"] = str(ca)
    config = folder / "keycloak.json"
    setup_keycloak(config, keycloak_tls)
    env["KEYCLOAK_ADMIN_CONFIG"] = str(config)
    source_key, ack_key = folder / "source.key", folder / "ack.key"
    for key in (source_key, ack_key):
        key.write_bytes(secrets.token_bytes(32))
    init_args = (
        LOCAL / "configure_deletion_ledger.py",
        "--issuer",
        ISSUER,
        "--receiver-id",
        str(uuid4()),
        "--source-key-file",
        source_key,
        "--ack-key-file",
        ack_key,
    )
    pin = json.loads(command(*init_args, env=env))
    assert pin == json.loads(command(*init_args, env=env))
    command(*init_args, "--ack-key-file", source_key, env=env, code=2)
    receiver, options = receiver_files(folder, pin)
    command(RECEIVER, "init", "--settings", receiver, env=env)
    photos = folder / "photos"
    photos.mkdir(mode=0o700)
    if os.name == "nt":
        subprocess.run(
            [
                "icacls",
                photos,
                "/inheritance:r",
                "/grant:r",
                f"*{_Windows().sid}:(OI)(CI)F",
                "*S-1-5-18:(OI)(CI)F",
                "*S-1-5-32-544:(OI)(CI)F",
            ],
            check=True,
            capture_output=True,
        )
        subprocess.run(["icacls", photos, "/remove", "*S-1-3-4"], check=True, capture_output=True)
    with running_receiver(receiver, options, env):
        snapshot = exercise(env, options, keycloak_tls, photos)
    exercise_cutover(folder, receiver, pin, env, photos, keycloak_tls, snapshot)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--synthetic-docker-lab", action="store_true", required=True)
    parser.add_argument(
        "--state-dir", type=Path, help="New private directory for synthetic receiver data"
    )
    args = parser.parse_args()
    if args.state_dir:
        folder = args.state_dir.resolve()
        folder.mkdir(mode=0o700)
        main(folder)
    else:
        with TemporaryDirectory(prefix="calorie-deletion-") as directory:
            main(Path(directory))
