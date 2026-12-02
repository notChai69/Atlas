import re
import sqlite3
import time
from contextlib import closing


NAME = re.compile(r"[A-Za-z0-9_]{1,16}")
SCHEMA = """
CREATE TABLE IF NOT EXISTS members (
    profile TEXT PRIMARY KEY, name TEXT NOT NULL, state TEXT NOT NULL,
    created BIGINT NOT NULL, changed BIGINT NOT NULL, notified INTEGER NOT NULL DEFAULT 0
) WITHOUT ROWID;
CREATE INDEX IF NOT EXISTS members_normalized_name ON members (lower(name));
"""
FIELDS = ("profile", "name", "state", "created", "changed")


class Membership:
    def __init__(self, path, database=None):
        self.path = path
        self.database = database
        with closing(self.connect()) as db:
            if database is None:
                db.execute("PRAGMA journal_mode=WAL")
            db.executescript(SCHEMA)

    def connect(self):
        if self.database:
            return self.database.connect("access")
        return sqlite3.connect(self.path, timeout=5)

    def lookup(self, profile, defaults):
        with closing(self.connect()) as db:
            row = db.execute("SELECT name,state FROM members WHERE profile=?", (profile,)).fetchone()
        if row:
            return row
        name = defaults.get(profile)
        return (name, "approved") if name else (None, None)

    def legacy_allowed(self, name):
        with closing(self.connect()) as db:
            row = db.execute("SELECT state FROM members WHERE lower(name)=lower(?) ORDER BY changed DESC LIMIT 1",
                             (name,)).fetchone()
        return not row or row[0] == "approved"

    def register(self, profile, name, defaults):
        if not NAME.fullmatch(name):
            return False
        now = int(time.time())
        with closing(self.connect()) as db, db:
            db.execute("BEGIN IMMEDIATE")
            if self.database:
                db.execute("SELECT pg_advisory_xact_lock(hashtext(?))", (profile,))
            row = db.execute("SELECT state FROM members WHERE profile=?", (profile,)).fetchone()
            if row:
                return row[0] in ("pending", "approved")
            if profile in defaults:
                return True
            db.execute("INSERT INTO members(profile,name,state,created,changed) VALUES (?,?,'pending',?,?)",
                       (profile, name, now, now))
            return True

    def list(self, defaults, notices=False):
        with closing(self.connect()) as db:
            if notices:
                return [dict(zip(FIELDS, row)) for row in db.execute("""SELECT profile,name,state,created,changed FROM members
                                                                       WHERE state='pending' AND notified=0
                                                                       ORDER BY created,profile LIMIT 10""")]
            rows = {row[0]: dict(zip(FIELDS, row)) for row in db.execute(
                "SELECT profile,name,state,created,changed FROM members ORDER BY changed DESC,profile")}
        for profile, name in defaults.items():
            rows.setdefault(profile, {"profile": profile, "name": name, "state": "approved",
                                      "created": 0, "changed": 0})
        return list(rows.values())

    def decide(self, action, profile, defaults):
        now = int(time.time())
        with closing(self.connect()) as db, db:
            db.execute("BEGIN IMMEDIATE")
            if self.database:
                db.execute("SELECT pg_advisory_xact_lock(hashtext(?))", (profile,))
            row = db.execute("SELECT name,state FROM members WHERE profile=?", (profile,)).fetchone()
            if action == "notified":
                db.execute("UPDATE members SET notified=1 WHERE profile=? AND state='pending'", (profile,))
                return True
            name, state = row or (defaults.get(profile), "approved")
            target, sources = {
                "approve": ("approved", {"pending", "denied", "revoked"}),
                "deny": ("denied", {"pending"}),
                "revoke": ("revoked", {"approved"}),
            }[action]
            if not name or state not in sources:
                return False
            db.execute("""INSERT INTO members(profile,name,state,created,changed) VALUES (?,?,?,?,?)
                          ON CONFLICT(profile) DO UPDATE SET state=excluded.state,changed=excluded.changed""",
                       (profile, name, target, 0, now))
            return True
