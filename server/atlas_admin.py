import argparse
import datetime
import hashlib
import json
import os
import re
import secrets
import shutil
import sqlite3
import subprocess
import tarfile
import tempfile
import time
import urllib.request
from contextlib import closing, contextmanager
from pathlib import Path


POLICY = Path("/etc/atlas-writers.json")
BACKUPS = Path("/var/backups/atlas")
STATE = Path("/var/lib/xaero-map-sync")
DATABASES = ("chunks.sqlite3", "voxy.sqlite3")
ARCHIVE = re.compile(r"atlas-\d{8}T\d{6}Z\.tar\.gz")
ACCOUNT = re.compile(r"[A-Za-z0-9_]{1,16}")
SERVICE = "xaero-map-sync.service"
ROTATING = 5


def load_policy():
    try:
        policy = json.loads(POLICY.read_bytes())
    except FileNotFoundError:
        return {"paused": True, "writers": {}, "profiles": {}}
    if not isinstance(policy, dict) or not isinstance(policy.get("paused"), bool) or not isinstance(policy.get("writers"), dict):
        raise ValueError("invalid Atlas writer policy")
    if any(not re.fullmatch(r"[a-f0-9]{64}", digest) or not isinstance(name, str) or not ACCOUNT.fullmatch(name)
           for digest, name in policy["writers"].items()):
        raise ValueError("invalid Atlas writer registry")
    profiles = policy.setdefault("profiles", {})
    if not isinstance(profiles, dict) or any(
        not re.fullmatch(r"[a-f0-9]{32}", uuid) or not isinstance(name, str) or not ACCOUNT.fullmatch(name)
        for uuid, name in profiles.items()
    ):
        raise ValueError("invalid Atlas Minecraft profile registry")
    return policy


def save_policy(policy):
    with tempfile.NamedTemporaryFile(mode="w", dir=POLICY.parent, prefix=".atlas-writers-", delete=False) as out:
        staged = Path(out.name)
        try:
            json.dump(policy, out, sort_keys=True)
            out.write("\n")
            out.flush()
            os.fsync(out.fileno())
            staged.chmod(0o644)
            os.replace(staged, POLICY)
        finally:
            staged.unlink(missing_ok=True)


@contextmanager
def locked():
    import fcntl

    BACKUPS.mkdir(mode=0o700, parents=True, exist_ok=True)
    with (BACKUPS / ".lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        yield


def update_writer(action, name):
    if not ACCOUNT.fullmatch(name):
        raise ValueError("invalid Minecraft account name")
    policy = load_policy()
    if action == "allow":
        url = "https://api.minecraftservices.com/minecraft/profile/lookup/name/" + name
        with urllib.request.urlopen(url, timeout=8) as response:
            profile = json.loads(response.read(4096))
        account_id, canonical = profile["id"], profile["name"]
        if not re.fullmatch(r"[a-f0-9]{32}", account_id) or not ACCOUNT.fullmatch(canonical) or canonical.lower() != name.lower():
            raise ValueError("Minecraft profile lookup returned a different account")
        policy["profiles"][account_id] = canonical
        save_policy(policy)
        print(f"Allowed Minecraft profile {canonical}")
        return
    policy["writers"] = {key: account for key, account in policy["writers"].items() if account.lower() != name.lower()}
    if action == "issue":
        token = secrets.token_hex(32)
        policy["writers"][hashlib.sha256(token.encode("ascii")).hexdigest()] = name
    else:
        revoke_postgres_member(name)
        policy["profiles"] = {key: account for key, account in policy["profiles"].items() if account.lower() != name.lower()}
    save_policy(policy)
    if action == "issue":
        print(token)


def revoke_postgres_member(name):
    from postgres_transfer import postgres_dsn

    dsn = postgres_dsn()
    if not dsn:
        return
    import psycopg

    with psycopg.connect(dsn, connect_timeout=5) as conn:
        conn.execute("""UPDATE access.members SET state=CASE WHEN state='pending' THEN 'denied' ELSE 'revoked' END,
                        changed=%s WHERE lower(name)=lower(%s) AND state IN ('pending','approved')""",
                     (int(time.time()), name))


def archives():
    return sorted(path for path in BACKUPS.iterdir() if ARCHIVE.fullmatch(path.name))


def check(db):
    if db.execute("PRAGMA quick_check").fetchall() != [("ok",)]:
        raise RuntimeError("SQLite integrity check failed")


def snapshot():
    from postgres_transfer import export_maps, postgres_dsn

    stamp = datetime.datetime.now(datetime.timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    target = BACKUPS / f"atlas-{stamp}.tar.gz"
    dsn = postgres_dsn()
    with tempfile.TemporaryDirectory(dir=BACKUPS, prefix=".snapshot-") as work:
        work = Path(work)
        staged = work / target.name
        if dsn:
            export_maps(dsn, work)
        with tarfile.open(staged, "w:gz", compresslevel=3) as bundle:
            for name in DATABASES:
                copy = work / name
                with closing(sqlite3.connect(copy)) as dest:
                    if not dsn:
                        with closing(sqlite3.connect((STATE / name).as_uri() + "?mode=ro", uri=True, timeout=30)) as source:
                            source.backup(dest, pages=512, sleep=0.1)
                        dest.execute("PRAGMA journal_mode=DELETE")
                    check(dest)
                bundle.add(copy, arcname=name)
                copy.unlink()
        with staged.open("rb+") as file:
            os.fsync(file.fileno())
        os.replace(staged, target)
        sync_directory(BACKUPS)
    for old in archives()[:-ROTATING]:
        old.unlink()
    sync_directory(BACKUPS)
    print(f"{target.name} {target.stat().st_size} bytes")


def sync_directory(path):
    descriptor = os.open(path, os.O_RDONLY | os.O_DIRECTORY)
    try:
        os.fsync(descriptor)
    finally:
        os.close(descriptor)


def select(name):
    if name != "protected.tar.gz" and not ARCHIVE.fullmatch(name):
        raise ValueError("invalid snapshot name")
    source = BACKUPS / name
    if not source.is_file():
        raise FileNotFoundError(name)
    return source


def pin(name):
    source = select(name)
    if source.name == "protected.tar.gz":
        return
    staged = BACKUPS / ".protected.pending"
    staged.unlink(missing_ok=True)
    os.link(source, staged)
    os.replace(staged, BACKUPS / "protected.tar.gz")
    sync_directory(BACKUPS)


def unpack(source, work):
    with tarfile.open(source, "r:gz") as bundle:
        members = bundle.getmembers()
        if sorted(member.name for member in members) != sorted(DATABASES):
            raise RuntimeError("unexpected snapshot contents")
        for member in members:
            if not member.isfile() or not 1 <= member.size <= 12 * 1024**3:
                raise RuntimeError("unexpected snapshot database size")
            with bundle.extractfile(member) as original, (work / member.name).open("wb") as copy:
                shutil.copyfileobj(original, copy, length=1024**2)
    for name in DATABASES:
        with closing(sqlite3.connect(work / name)) as db:
            check(db)


def prepare_database(snapshot_db, live_db, preserve_owner=True):
    from relay import SCHEMA

    with closing(sqlite3.connect(live_db, timeout=30)) as live:
        if live.execute("PRAGMA wal_checkpoint(TRUNCATE)").fetchone()[0]:
            raise RuntimeError("live database still has active writers")
    with closing(sqlite3.connect(snapshot_db, isolation_level=None, uri=True)) as db, db:
        db.executescript(SCHEMA)
        db.execute("ATTACH DATABASE ? AS live", (live_db.as_uri() + "?mode=ro",))
        db.execute("BEGIN")
        sequence = db.execute("SELECT max(sequence) FROM (SELECT sequence FROM counter UNION ALL SELECT sequence FROM live.counter)").fetchone()[0]
        db.execute("""
            CREATE TEMP TABLE repaired AS
            SELECT s.scope,s.x,s.z,? + row_number() OVER (ORDER BY s.sequence) AS sequence
            FROM chunks s LEFT JOIN live.chunks c USING (scope,x,z)
            LEFT JOIN chunk_authors a USING (scope,x,z)
            LEFT JOIN live.chunk_authors b USING (scope,x,z)
            WHERE c.sequence IS NULL OR c.hash<>s.hash OR a.name IS NOT b.name
        """, (sequence,))
        db.execute("CREATE UNIQUE INDEX repaired_key ON repaired(scope,x,z)")
        db.execute("""UPDATE chunk_authors AS a SET sequence=r.sequence
                      FROM repaired r WHERE (a.scope,a.x,a.z)=(r.scope,r.x,r.z)""")
        db.execute("""UPDATE chunks AS c SET sequence=r.sequence,origin='atlas-restore'
                      FROM repaired r WHERE (c.scope,c.x,c.z)=(r.scope,r.x,r.z)""")
        db.execute("UPDATE counter SET sequence=? + (SELECT count(*) FROM repaired)", (sequence,))
        db.execute("DELETE FROM receipts")
        if db.execute("SELECT 1 FROM live.sqlite_master WHERE name='rolled_back_payloads'").fetchone():
            db.execute("INSERT OR IGNORE INTO rolled_back_payloads SELECT * FROM live.rolled_back_payloads")
        db.execute("""INSERT OR IGNORE INTO rolled_back_payloads
                      SELECT c.scope,c.x,c.z,c.hash FROM live.chunks c LEFT JOIN chunks s USING (scope,x,z)
                      WHERE s.sequence IS NULL OR c.hash<>s.hash""")
        if snapshot_db.name == "voxy.sqlite3":
            db.execute("""INSERT INTO lod_publications
                          SELECT c.scope,c.x,c.z,coalesce(nullif(o.observed,0),?)
                          FROM chunks c LEFT JOIN lod_observations o USING (scope,x,z)
                          LEFT JOIN lod_publications p USING (scope,x,z) WHERE p.published IS NULL""", (int(time.time()),))
        check(db)
    stat = live_db.stat()
    if preserve_owner:
        os.chown(snapshot_db, stat.st_uid, stat.st_gid)
        snapshot_db.chmod(stat.st_mode & 0o777)


def start_relay():
    subprocess.run(["systemctl", "start", SERVICE], check=True)
    for _ in range(25):
        try:
            with urllib.request.urlopen("http://127.0.0.1:18127/health", timeout=1) as response:
                if response.status == 200:
                    return
        except OSError:
            time.sleep(0.2)
    raise RuntimeError("Atlas relay did not become healthy")


def restore(name):
    from postgres_transfer import export_maps, load, postgres_dsn

    dsn = postgres_dsn()
    state = STATE.resolve(strict=True)
    with tempfile.TemporaryDirectory(dir=state, prefix=".restore-") as temp:
        work = Path(temp)
        unpack(select(name), work)
        policy = load_policy()
        policy["paused"] = True
        save_policy(policy)
        replaced = []
        subprocess.run(["systemctl", "stop", SERVICE], check=True)
        try:
            if dsn:
                previous = work / "live"
                previous.mkdir()
                export_maps(dsn, previous)
                for db in DATABASES:
                    prepare_database(work / db, previous / db, preserve_owner=False)
                load(dsn, work, ("xaero", "voxy"))
                try:
                    start_relay()
                except Exception:
                    subprocess.run(["systemctl", "stop", SERVICE], check=True)
                    load(dsn, previous, ("xaero", "voxy"))
                    raise
                print("Snapshot restored. Uploads remain paused.")
                return
            for db in DATABASES:
                prepare_database(work / db, state / db)
            for db in DATABASES:
                live = state / db
                original = work / (db + ".original")
                os.link(live, original)
                for suffix in ("-wal", "-shm"):
                    live.with_name(db + suffix).unlink(missing_ok=True)
                os.replace(work / db, live)
                replaced.append((live, original))
            sync_directory(state)
            start_relay()
        except Exception:
            subprocess.run(["systemctl", "stop", SERVICE], check=True)
            for live, original in reversed(replaced):
                for suffix in ("-wal", "-shm"):
                    live.with_name(live.name + suffix).unlink(missing_ok=True)
                os.replace(original, live)
            start_relay()
            raise
    print("Snapshot restored. Uploads remain paused.")


def main():
    parser = argparse.ArgumentParser(description="Atlas relay maintenance")
    sub = parser.add_subparsers(dest="action", required=True)
    for action in ("allow", "issue", "revoke"):
        sub.add_parser(action).add_argument("account")
    for action in ("pause", "resume", "backup", "list", "writers"):
        sub.add_parser(action)
    for action in ("pin", "restore"):
        sub.add_parser(action).add_argument("snapshot")
    args = parser.parse_args()
    os.umask(0o077)
    with locked():
        if args.action in ("allow", "issue", "revoke"):
            update_writer(args.action, args.account)
        elif args.action in ("pause", "resume"):
            policy = load_policy()
            policy["paused"] = args.action == "pause"
            save_policy(policy)
        elif args.action == "backup":
            snapshot()
        elif args.action == "pin":
            pin(args.snapshot)
        elif args.action == "restore":
            restore(args.snapshot)
        elif args.action == "writers":
            policy = load_policy()
            print(*sorted(set(policy["writers"].values()) | set(policy["profiles"].values())), sep="\n")
        else:
            protected = BACKUPS / "protected.tar.gz"
            for path in [*archives(), *([protected] if protected.exists() else [])]:
                print(f"{path.name} {path.stat().st_size} bytes")


if __name__ == "__main__":
    main()
