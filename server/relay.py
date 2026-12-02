import gzip
import hashlib
import hmac
import io
import json
import math
import os
import re
import sqlite3
import struct
import threading
import time
import zlib
from contextlib import closing
from collections import deque
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlsplit
from atlas_access import Membership, NAME
from game_auth import CHALLENGE, GameAuth, PROFILE
from validate_map import validate_voxy, validate_xaero


HOST = "bolt.shoker.su"
MAX_CHUNKS = 48
MAX_SELECTION = 96
MAX_SCAN_CHUNKS = 192
MAX_TILE = 32768
MAX_BODY = 2 * 1024 * 1024
MAX_STORAGE = 2 * 1024**3
MAX_LOD_STORAGE = 6 * 1024**3
MAX_LOD_BUCKETS = 2048
LOD_CATALOG_PAGE = 128
MAX_COORD = 1_875_000
VOXY_REFRESH_AGE = 86_400
XAERO_REFRESH_AGE = 3600
UPLOADS_PER_MINUTE = 1800
PATH = re.compile(r"/v1/([a-z0-9.-]+)/([0-9a-f]{64})")
AUTH_SCOPE = "0" * 64
ADMIN_PATH = "/admin/atlas"
SCHEMA = """
CREATE TABLE IF NOT EXISTS counter (sequence BIGINT NOT NULL, bytes BIGINT NOT NULL);
INSERT INTO counter SELECT 0,0 WHERE NOT EXISTS (SELECT 1 FROM counter);
CREATE TABLE IF NOT EXISTS chunks (
    scope TEXT NOT NULL, x INTEGER NOT NULL, z INTEGER NOT NULL,
    sequence BIGINT NOT NULL, hash BYTEA NOT NULL, payload BYTEA NOT NULL, origin TEXT NOT NULL,
    PRIMARY KEY (scope,x,z)
) WITHOUT ROWID;
CREATE INDEX IF NOT EXISTS changes ON chunks (scope, sequence);
CREATE TABLE IF NOT EXISTS chunk_authors (
    scope TEXT NOT NULL, x INTEGER NOT NULL, z INTEGER NOT NULL,
    sequence BIGINT NOT NULL, name TEXT NOT NULL,
    PRIMARY KEY (scope,x,z)
) WITHOUT ROWID;
CREATE TABLE IF NOT EXISTS receipts (id TEXT PRIMARY KEY, expires BIGINT NOT NULL) WITHOUT ROWID;
CREATE INDEX IF NOT EXISTS receipt_expiry ON receipts (expires);
CREATE TABLE IF NOT EXISTS lod_buckets (
    world TEXT NOT NULL, x INTEGER NOT NULL, z INTEGER NOT NULL,
    PRIMARY KEY (world,x,z)
) WITHOUT ROWID;
CREATE TABLE IF NOT EXISTS lod_observations (
    scope TEXT NOT NULL, x INTEGER NOT NULL, z INTEGER NOT NULL, observed BIGINT NOT NULL,
    PRIMARY KEY (scope,x,z)
) WITHOUT ROWID;
CREATE TABLE IF NOT EXISTS lod_publications (
    scope TEXT NOT NULL, x INTEGER NOT NULL, z INTEGER NOT NULL, published BIGINT NOT NULL,
    PRIMARY KEY (scope,x,z)
) WITHOUT ROWID;
CREATE TABLE IF NOT EXISTS xaero_write_times (
    scope TEXT NOT NULL, x INTEGER NOT NULL, z INTEGER NOT NULL, updated BIGINT NOT NULL,
    PRIMARY KEY (scope,x,z)
) WITHOUT ROWID;
CREATE TABLE IF NOT EXISTS rolled_back_payloads (
    scope TEXT NOT NULL, x INTEGER NOT NULL, z INTEGER NOT NULL, hash BYTEA NOT NULL,
    PRIMARY KEY (scope,x,z,hash)
) WITHOUT ROWID;
"""


def parse_upload(body, validator):
    with gzip.GzipFile(fileobj=io.BytesIO(body), mode="rb") as source:
        raw = source.read(MAX_BODY + 1)
    if len(raw) > MAX_BODY:
        raise ValueError("uncompressed upload too large")
    with io.BytesIO(raw) as stream:
        count, = struct.unpack(">H", stream.read(2))
        if not 1 <= count <= MAX_CHUNKS:
            raise ValueError("bad count")
        seen = set()
        for _ in range(count):
            mode, x, z, size = struct.unpack(">BiiI", stream.read(13))
            if mode not in (0, 1, 2) or max(abs(x), abs(z)) > MAX_COORD or not 1 <= size <= MAX_TILE:
                raise ValueError("bad tile header")
            observed = struct.unpack(">I", stream.read(4))[0] if mode == 2 else 0
            data = stream.read(size)
            if len(data) != size:
                raise ValueError("truncated tile")
            if (x, z) in seen:
                raise ValueError("duplicate tile")
            seen.add((x, z))
            validator(data)
            yield mode, x, z, hashlib.sha256(data).digest(), gzip.compress(data, compresslevel=3, mtime=0), observed
        if stream.read(1):
            raise ValueError("trailing data")


class StorageFull(Exception):
    pass


class UploadRate:
    def __init__(self):
        self.lock = threading.Lock()
        self.accounts = {}
        self.cleanup_after = 0

    def wait(self, name):
        now = time.monotonic()
        cutoff = now - 60
        with self.lock:
            if now >= self.cleanup_after:
                self.accounts = {account: times for account, times in self.accounts.items() if times[-1] > cutoff}
                self.cleanup_after = now + 60
            times = self.accounts.setdefault(name, deque())
            while times and times[0] <= cutoff:
                times.popleft()
            if len(times) >= UPLOADS_PER_MINUTE:
                return max(1, math.ceil(times[0] - cutoff))
            times.append(now)
            return 0


class Storage:
    def __init__(self, path, limit=MAX_STORAGE, database=None, schema="xaero"):
        self.path = path
        self.limit = limit
        self.database = database
        self.schema = schema
        with closing(self.connect()) as db:
            if database is None:
                db.execute("PRAGMA journal_mode=WAL")
            db.executescript(SCHEMA)

    def connect(self):
        if self.database:
            return self.database.connect(self.schema)
        return sqlite3.connect(self.path, timeout=8, isolation_level=None)

    def write(self, scope, request_id, origin, chunks, bucket=None, author=None, writer=None):
        now = int(time.time())
        with closing(self.connect()) as db, db:
            db.execute("BEGIN IMMEDIATE")
            counter = "SELECT sequence,bytes FROM counter" + (" FOR UPDATE" if self.database else "")
            revision, used = db.execute(counter).fetchone()
            if db.execute("SELECT 1 FROM receipts WHERE id=?", (request_id,)).fetchone():
                return
            db.execute("DELETE FROM receipts WHERE expires<?", (now,))
            for entry in chunks:
                mode, x, z, digest, payload, *extra = entry
                if writer and db.execute("SELECT 1 FROM rolled_back_payloads WHERE scope=? AND x=? AND z=? AND hash=?",
                                         (scope, x, z, digest)).fetchone():
                    continue
                current = db.execute("SELECT hash,length(payload),sequence FROM chunks WHERE scope=? AND x=? AND z=?",
                                     (scope, x, z)).fetchone()
                observed = (min(extra[0], now) if mode == 2 else now if mode == 1 else 0) if bucket else 0
                if current is not None:
                    if mode == 0:
                        continue
                    if bucket:
                        previous, published = db.execute("""
                            SELECT coalesce(o.observed,0),coalesce(p.published,o.observed,0)
                            FROM chunks c LEFT JOIN lod_observations o USING (scope,x,z)
                            LEFT JOIN lod_publications p USING (scope,x,z) WHERE c.scope=? AND c.x=? AND c.z=?
                        """, (scope, x, z)).fetchone()
                        if observed <= previous or published and now - published < VOXY_REFRESH_AGE:
                            continue
                        if current[0] == digest:
                            self.observe(db, scope, x, z, observed, now)
                            continue
                    elif current[0] == digest:
                        if author:
                            db.execute("""INSERT INTO chunk_authors VALUES (?,?,?,?,?)
                                          ON CONFLICT(scope,x,z) DO UPDATE SET sequence=excluded.sequence,name=excluded.name
                                          WHERE chunk_authors.sequence<>excluded.sequence""",
                                       (scope, x, z, current[2], author))
                        continue
                    elif writer:
                        previous = db.execute("SELECT updated FROM xaero_write_times WHERE scope=? AND x=? AND z=?",
                                              (scope, x, z)).fetchone()
                        if previous and now - previous[0] < XAERO_REFRESH_AGE:
                            continue
                used += len(payload) - (current[1] if current else 0)
                if used > self.limit:
                    raise StorageFull()
                revision += 1
                db.execute("""
                    INSERT INTO chunks VALUES (?,?,?,?,?,?,?)
                    ON CONFLICT(scope,x,z) DO UPDATE SET sequence=excluded.sequence,hash=excluded.hash,
                                                       payload=excluded.payload,origin=excluded.origin
                """, (scope, x, z, revision, digest, payload, origin))
                if bucket:
                    self.observe(db, scope, x, z, observed, now)
                elif writer:
                    db.execute("""INSERT INTO xaero_write_times VALUES (?,?,?,?)
                                  ON CONFLICT(scope,x,z) DO UPDATE SET updated=excluded.updated""", (scope, x, z, now))
                if author is not None:
                    db.execute("""
                        INSERT INTO chunk_authors VALUES (?,?,?,?,?)
                        ON CONFLICT(scope,x,z) DO UPDATE SET sequence=excluded.sequence,name=excluded.name
                    """, (scope, x, z, revision, author))
                elif bucket is None and current is not None:
                    db.execute("DELETE FROM chunk_authors WHERE scope=? AND x=? AND z=?", (scope, x, z))
            db.execute("UPDATE counter SET sequence=?,bytes=?", (revision, used))
            if bucket:
                db.execute("INSERT INTO lod_buckets VALUES (?,?,?) ON CONFLICT DO NOTHING", bucket)
            db.execute("INSERT INTO receipts VALUES (?,?)", (request_id, now + 86_400))

    @staticmethod
    def observe(db, scope, x, z, observed, published):
        db.execute("""INSERT INTO lod_observations VALUES (?,?,?,?)
                      ON CONFLICT(scope,x,z) DO UPDATE SET observed=excluded.observed""", (scope, x, z, observed))
        db.execute("""INSERT INTO lod_publications VALUES (?,?,?,?)
                      ON CONFLICT(scope,x,z) DO UPDATE SET published=excluded.published""", (scope, x, z, published))

    def feed(self, scope, after, origin, scan=False, wanted=(), until=None, metadata=False):
        with closing(self.connect()) as db:
            if wanted:
                placeholders = ",".join("?" for _ in wanted)
                rows = db.execute(
                    f"SELECT sequence,x,z,payload FROM chunks WHERE scope=? AND sequence IN ({placeholders}) ORDER BY sequence",
                    (scope, *wanted)).fetchall()
            elif scan:
                rows = db.execute("""
                    SELECT sequence,x,z,NULL FROM chunks WHERE scope=? AND sequence>? AND sequence<=?
                    ORDER BY sequence LIMIT ?
                """, (scope, after, until if until is not None else 2**63 - 1,
                      MAX_SCAN_CHUNKS if until is not None else MAX_CHUNKS)).fetchall()
            elif metadata:
                rows = db.execute("""
                    SELECT sequence,x,z,CASE WHEN origin=? THEN NULL ELSE hash END FROM chunks
                    WHERE scope=? AND sequence>? ORDER BY sequence LIMIT ?
                """, (origin, scope, after, MAX_SCAN_CHUNKS)).fetchall()
            else:
                rows = db.execute("""
                    SELECT sequence,x,z,CASE WHEN origin=? THEN NULL ELSE payload END FROM chunks
                    WHERE scope=? AND sequence>? ORDER BY sequence LIMIT ?
                """, (origin, scope, after, MAX_CHUNKS)).fetchall()
        buffer = io.BytesIO()
        with gzip.GzipFile(fileobj=buffer, mode="wb", compresslevel=3, mtime=0) as out:
            out.write(struct.pack(">H", len(rows)))
            for revision, x, z, compressed in rows:
                data = (compressed if metadata else gzip.decompress(compressed)) if compressed is not None else b""
                out.write(struct.pack(">qiiI", revision, x, z, len(data)))
                out.write(data)
        return buffer.getvalue()

    def stats(self, scope):
        with closing(self.connect()) as db:
            count, latest = db.execute("SELECT count(*),coalesce(max(sequence),0) FROM chunks WHERE scope=?",
                                       (scope,)).fetchone()
        return struct.pack(">qq", count, latest)

    def author(self, scope, x, z):
        with closing(self.connect()) as db:
            row = db.execute("""
                SELECT a.name FROM chunks c LEFT JOIN chunk_authors a
                ON a.scope=c.scope AND a.x=c.x AND a.z=c.z AND a.sequence=c.sequence
                WHERE c.scope=? AND c.x=? AND c.z=?
            """, (scope, x, z)).fetchone()
        return None if row is None else (row[0] or "").encode("ascii")

    def catalog(self, world, x, z, radius):
        with closing(self.connect()) as db:
            rows = db.execute("""
                SELECT x,z FROM lod_buckets WHERE world=? AND x>=? AND x<=? AND z>=? AND z<=?
                ORDER BY max(abs(x-?),abs(z-?)), x, z LIMIT ?
            """, (world, x-radius, x+radius, z-radius, z+radius, x, z, MAX_LOD_BUCKETS)).fetchall()
        return struct.pack(">H", len(rows)) + b"".join(struct.pack(">ii", rx, rz) for rx, rz in rows)

    def world_catalog(self, world, after):
        with closing(self.connect()) as db:
            if after is None:
                rows = db.execute("SELECT x,z FROM lod_buckets WHERE world=? ORDER BY x,z LIMIT ?",
                                  (world, LOD_CATALOG_PAGE)).fetchall()
            else:
                rows = db.execute("""SELECT x,z FROM lod_buckets WHERE world=? AND (x,z)>(?,?)
                                     ORDER BY x,z LIMIT ?""", (world, *after, LOD_CATALOG_PAGE)).fetchall()
        return struct.pack(">H", len(rows)) + b"".join(struct.pack(">ii", x, z) for x, z in rows)

    def region_coverage(self, scope, rx, rz):
        x0, z0 = rx * 32, rz * 32
        covered = bytearray(128)
        with closing(self.connect()) as db:
            for x, z in db.execute(
                "SELECT x,z FROM chunks WHERE scope=? AND x>=? AND x<? AND z>=? AND z<?",
                (scope, x0, x0 + 32, z0, z0 + 32)
            ):
                index = (x - x0) + (z - z0) * 32
                covered[index // 8] |= 1 << (index % 8)
        return covered

    def voxy_coverage(self, scope):
        covered = bytearray(32 * 16384 // 8)
        with closing(self.connect()) as db:
            for x, z in db.execute("SELECT x,z FROM chunks WHERE scope=?", (scope,)):
                index = (z + 8192) * 32 + x
                covered[index // 8] |= 1 << (index % 8)
        return gzip.compress(covered, compresslevel=3, mtime=0)

    def voxy_inventory(self, scope, version=1):
        with closing(self.connect()) as db:
            rows = db.execute("""SELECT c.x,c.z,coalesce(o.observed,0),coalesce(p.published,o.observed,0) FROM chunks c
                                 LEFT JOIN lod_observations o USING (scope,x,z)
                                 LEFT JOIN lod_publications p USING (scope,x,z) WHERE c.scope=?""", (scope,)).fetchall()
        data = bytearray(struct.pack(">III", int(time.time()), VOXY_REFRESH_AGE, len(rows)))
        for x, z, observed, published in rows:
            index = (z + 8192) * 32 + x
            data.extend(struct.pack(">III", index, observed, published) if version == 2
                        else struct.pack(">II", index, published))
        return gzip.compress(data, compresslevel=3, mtime=0)


class Handler(BaseHTTPRequestHandler):
    server_version = "XaeroMapSync"

    def reply(self, status, body=b"", retry_after=0):
        self.send_response(status)
        self.send_header("Cache-Control", "private, no-store")
        self.send_header("Content-Type", "application/octet-stream")
        self.send_header("Content-Length", str(len(body)))
        if retry_after:
            self.send_header("Retry-After", str(retry_after))
        self.end_headers()
        self.wfile.write(body)

    def scope(self):
        url = urlsplit(self.path)
        match = PATH.fullmatch(url.path)
        if match is None or match[1] != HOST:
            self.reply(404)
            return None
        authorization = self.headers.get("Authorization", "").encode("utf-8")
        public = not authorization
        shared = hmac.compare_digest(authorization, self.server.authorization)
        reader = public or shared
        principal = None
        pending = False
        session = self.headers.get("X-Atlas-Session", "")
        account_session = self.command == "POST" and reader and bool(session)
        if account_session or (not reader and re.fullmatch(rb"Bearer [a-f0-9]{64}", authorization)):
            try:
                policy = self.server.writer_policy()
                if account_session:
                    profile = self.server.game_auth.profile(session)
                    account, state = self.server.members.lookup(profile, policy["profiles"]) if profile else (None, None)
                    pending = not policy["paused"] and state == "pending"
                    if state != "approved":
                        account = None
                else:
                    digest = hashlib.sha256(authorization[7:]).hexdigest()
                    account = policy["writers"].get(digest)
                    if account and not self.server.members.legacy_allowed(account):
                        account = None
            except (OSError, ValueError, sqlite3.Error):
                self.reply(503)
                return None
            if account is not None:
                reader = True
                if not policy["paused"]:
                    principal = account
        if not reader:
            self.reply(401)
            return None
        kind = self.headers.get("X-Map-Kind", "xaero")
        if kind not in ("xaero", "voxy"):
            self.reply(400)
            return None
        return match[2], url.query, self.server.lod_storage if kind == "voxy" else self.server.storage, principal, public or shared, pending

    def manage_access(self, query):
        secret = self.server.admin_token
        supplied = self.headers.get("X-Atlas-Admin", "").encode("utf-8")
        if not secret or not hmac.compare_digest(supplied, secret):
            self.reply(403)
            return
        try:
            defaults = self.server.writer_policy()["profiles"]
            if self.command == "GET":
                if query not in ("", "view=notify"):
                    self.reply(400)
                    return
                self.reply(200, json.dumps(self.server.members.list(defaults, notices=bool(query))).encode("utf-8"))
                return
            length = int(self.headers.get("Content-Length", "0"))
            if not 1 <= length <= 256:
                raise ValueError("invalid management request size")
            data = json.loads(self.rfile.read(length))
            action, profile = data.get("action"), data.get("profile")
            if action not in ("approve", "deny", "revoke", "notified") or not isinstance(profile, str) or not PROFILE.fullmatch(profile):
                raise ValueError("invalid membership decision")
            self.reply(204 if self.server.members.decide(action, profile, defaults) else 409)
        except (ValueError, AttributeError):
            self.reply(400)
        except (OSError, sqlite3.Error):
            self.reply(503)

    def do_GET(self):
        url = urlsplit(self.path)
        if url.path == ADMIN_PATH:
            self.manage_access(url.query)
            return
        if self.path == "/health":
            self.reply(200, b"ok\n")
            return
        scope = self.scope()
        if scope is None:
            return
        storage = scope[2]
        try:
            params = parse_qs(scope[1], max_num_fields=2)
            if scope[0] == AUTH_SCOPE:
                if not scope[4] or params.keys() != {"auth", "profile"}:
                    self.reply(403)
                    return
                action = params["auth"][0]
                if action != "challenge" and not CHALLENGE.fullmatch(action):
                    raise ValueError("invalid Minecraft authentication action")
                try:
                    policy = self.server.writer_policy()
                except (OSError, ValueError):
                    self.reply(503)
                    return
                profile = params["profile"][0]
                member, state = self.server.members.lookup(profile, policy["profiles"])
                name = member or self.headers.get("X-Atlas-Player", "")
                if policy["paused"] or state in ("denied", "revoked") or not NAME.fullmatch(name):
                    self.reply(403)
                    return
                status, result = self.server.game_auth.exchange(profile, action, self.headers.get("X-Atlas-Proof", ""),
                        name, lambda verified, canonical: self.server.members.register(verified, canonical, policy["profiles"]))
                self.reply(status, result)
                return
            elif params == {"lod_coverage": ["1"]} and storage is self.server.lod_storage:
                self.client_id()
                data = storage.voxy_coverage(scope[0])
            elif params.keys() == {"lod_inventory"} and params["lod_inventory"][0] in ("1", "2") and storage is self.server.lod_storage:
                self.client_id()
                data = storage.voxy_inventory(scope[0], int(params["lod_inventory"][0]))
            elif params.keys() == {"author"} and storage is self.server.storage:
                self.client_id()
                coordinate = params["author"][0]
                if not re.fullmatch(r"-?\d{1,7},-?\d{1,7}", coordinate):
                    raise ValueError("invalid chunk coordinates")
                x, z = map(int, coordinate.split(","))
                if max(abs(x), abs(z)) > MAX_COORD:
                    raise ValueError("chunk outside map")
                name = storage.author(scope[0], x, z)
                self.reply(204 if name is None else 200, name or b"")
                return
            elif params.keys() == {"catalog"} and storage is self.server.lod_storage:
                self.client_id()
                x, z, radius = parse_bucket(params["catalog"][0], include_radius=True)
                data = storage.catalog(scope[0], x, z, radius)
            elif params.keys() == {"catalog_all"} and storage is self.server.lod_storage:
                self.client_id()
                cursor = params["catalog_all"][0]
                data = storage.world_catalog(scope[0], None if cursor == "start" else parse_bucket(cursor))
            elif params.keys() == {"stats"} and params["stats"] == ["1"]:
                self.client_id()
                data = storage.stats(scope[0])
            elif "region" in params:
                region = params["region"][0]
                if not re.fullmatch(r"-?[0-9]{1,5},-?[0-9]{1,5}", region):
                    raise ValueError("bad region")
                rx, rz = map(int, region.split(","))
                if max(abs(rx), abs(rz)) > MAX_COORD // 32 + 1:
                    raise ValueError("region outside map")
                self.client_id()
                data = storage.region_coverage(scope[0], rx, rz)
            elif "want" in params:
                revisions = params["want"][0].split(",")
                if len(revisions) > MAX_SELECTION:
                    raise ValueError("too many revisions")
                data = storage.feed(scope[0], 0, self.client_id(),
                                                wanted=tuple(map(parse_revision, revisions)))
            else:
                cursor = params.get("changes", params.get("scan", params.get("after", ["0"])))[0]
                until = parse_revision(params["until"][0]) if "scan" in params and "until" in params else None
                data = storage.feed(scope[0], parse_revision(cursor), self.client_id(), scan="scan" in params,
                                                until=until, metadata="changes" in params)
            self.reply(200, data)
        except ValueError:
            self.reply(400)
        except sqlite3.Error:
            self.reply(503)

    def do_POST(self):
        if self.path == ADMIN_PATH:
            self.manage_access("")
            return
        scope = self.scope()
        if scope is None:
            return
        author = scope[3]
        if scope[5] and scope[0] != AUTH_SCOPE:
            self.reply(425)
            return
        if author is None or scope[0] == AUTH_SCOPE:
            self.reply(403)
            return
        retry = self.server.upload_rate.wait(author.lower())
        if retry:
            self.reply(429, retry_after=retry)
            return
        try:
            origin = self.client_id()
            request_id = self.headers.get("X-Map-Batch", "")
            length = int(self.headers.get("Content-Length", "0"))
            if not re.fullmatch(r"[a-f0-9-]{36}", request_id) or not 1 <= length <= MAX_BODY:
                raise ValueError("bad upload headers")
            voxy = scope[2] is self.server.lod_storage
            chunks = list(parse_upload(self.rfile.read(length), validate_voxy if voxy else validate_xaero))
            bucket = None
            if voxy:
                world = self.headers.get("X-Map-World", "")
                x, z = parse_bucket(self.headers.get("X-Map-Bucket", ""))
                expected = hashlib.sha256(f"{world}\n{x}\n{z}".encode("ascii")).hexdigest()
                if not re.fullmatch(r"[a-f0-9]{64}", world) or expected != scope[0]:
                    raise ValueError("invalid Voxy bucket")
                if any(not (0 <= wx < 32 and -8192 <= wz < 8192) for _, wx, wz, *_ in chunks):
                    raise ValueError("invalid Voxy section")
                bucket = (world, x, z)
            elif any(row[0] == 2 for row in chunks):
                raise ValueError("Voxy observation on Xaero map")
            receipt = f"{scope[0]}:{author.lower()}:{request_id}"
            scope[2].write(scope[0], receipt, origin, chunks, bucket, author, author.lower())
            self.reply(204)
        except (ValueError, EOFError, OSError, struct.error, zlib.error):
            self.reply(400)
        except StorageFull:
            self.reply(507)
        except sqlite3.Error:
            self.reply(503)

    def log_request(self, code="-", size="-"):
        if str(code) in {"400", "500", "503", "507"}:
            super().log_request(code, size)

    def client_id(self):
        origin = self.headers.get("X-Map-Client", "")
        if not re.fullmatch(r"[a-f0-9-]{36}", origin):
            raise ValueError("invalid client id")
        return origin


def parse_revision(text):
    if not re.fullmatch(r"[0-9]{1,19}", text) or int(text) > 2**63 - 1:
        raise ValueError("bad revision")
    return int(text)


def parse_bucket(text, include_radius=False):
    pattern = r"-?[0-9]{1,5},-?[0-9]{1,5}" + (r",[0-9]{1,3}" if include_radius else "")
    if not re.fullmatch(pattern, text):
        raise ValueError("invalid LOD area")
    values = tuple(map(int, text.split(",")))
    if max(abs(values[0]), abs(values[1])) > MAX_COORD // 32 + 1 or include_radius and not 1 <= values[2] <= 128:
        raise ValueError("LOD area outside bounds")
    return values


if __name__ == "__main__":
    token = os.environ["XAERO_SYNC_TOKEN"]
    if not re.fullmatch(r"[a-f0-9]{64}", token):
        raise SystemExit("XAERO_SYNC_TOKEN requires 64 lowercase hex characters")
    server = ThreadingHTTPServer(("127.0.0.1", 18127), Handler)
    server.authorization = ("Bearer " + token).encode("ascii")
    from atlas_admin import load_policy
    server.writer_policy = load_policy
    path = Path(os.environ["XAERO_SYNC_DB"])
    database = None
    if dsn := os.environ.get("XAERO_SYNC_POSTGRES"):
        from postgres_store import PostgresDatabase
        database = PostgresDatabase(dsn)
    admin = os.environ.get("XAERO_SYNC_ADMIN", "")
    if admin and not re.fullmatch(r"[a-f0-9]{64}", admin):
        raise SystemExit("XAERO_SYNC_ADMIN requires 64 lowercase hex characters")
    server.admin_token = admin.encode("ascii")
    server.game_auth = GameAuth(secret=hmac.digest(server.admin_token, b"atlas game session v1", hashlib.sha256)
                                if admin else None)
    server.upload_rate = UploadRate()
    server.members = Membership(path.with_name("access.sqlite3"), database)
    server.storage = Storage(path, database=database)
    server.lod_storage = Storage(path.with_name("voxy.sqlite3"), MAX_LOD_STORAGE, database=database, schema="voxy")
    server.serve_forever()
