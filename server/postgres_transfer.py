import os
import sqlite3
from contextlib import closing
from pathlib import Path


POSTGRES_ENV = Path("/etc/atlas-postgres.env")
FILES = {"xaero": "chunks.sqlite3", "voxy": "voxy.sqlite3", "access": "access.sqlite3"}
MAP_TABLES = (
    "counter", "chunks", "chunk_authors", "receipts", "lod_buckets", "lod_observations",
    "lod_publications", "xaero_write_times", "rolled_back_payloads",
)


def postgres_dsn():
    if "XAERO_SYNC_POSTGRES" in os.environ:
        return os.environ["XAERO_SYNC_POSTGRES"]
    try:
        values = dict(line.split("=", 1) for line in POSTGRES_ENV.read_text().splitlines() if "=" in line)
    except FileNotFoundError:
        return None
    return values["XAERO_SYNC_POSTGRES"]


def tables(schema):
    return ("members",) if schema == "access" else MAP_TABLES


def export_maps(dsn, destination):
    import psycopg
    from psycopg import sql
    from relay import SCHEMA

    with psycopg.connect(dsn, connect_timeout=5) as conn:
        conn.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY")
        for schema in ("xaero", "voxy"):
            path = destination / FILES[schema]
            with closing(sqlite3.connect(path)) as copy, copy:
                copy.executescript(SCHEMA)
                copy.execute("DELETE FROM counter")
                for table in MAP_TABLES:
                    with conn.cursor(name="atlas_snapshot") as cursor:
                        cursor.execute(sql.SQL("SELECT * FROM {}.{}").format(sql.Identifier(schema), sql.Identifier(table)))
                        while rows := cursor.fetchmany(512):
                            placeholders = ",".join("?" for _ in rows[0])
                            copy.executemany(f'INSERT INTO "{table}" VALUES ({placeholders})', rows)


def load(dsn, directory, schemas):
    import psycopg
    from psycopg import sql
    from atlas_access import SCHEMA as ACCESS_SCHEMA
    from postgres_store import postgres_sql
    from relay import SCHEMA

    counts = {}
    with psycopg.connect(dsn, connect_timeout=5) as conn:
        for schema in schemas:
            path = directory / FILES[schema]
            with closing(sqlite3.connect(path.as_uri() + "?mode=ro", uri=True)) as source:
                conn.execute(sql.SQL("CREATE SCHEMA IF NOT EXISTS {}").format(sql.Identifier(schema)))
                conn.execute(sql.SQL("SET LOCAL search_path TO {}, pg_catalog").format(sql.Identifier(schema)))
                conn.execute(postgres_sql(ACCESS_SCHEMA if schema == "access" else SCHEMA))
                for table in tables(schema):
                    target = sql.Identifier(schema, table)
                    conn.execute(sql.SQL("TRUNCATE {}").format(target))
                    if not source.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?", (table,)).fetchone():
                        continue
                    fields = conn.execute(sql.SQL("SELECT * FROM {} LIMIT 0").format(target)).description
                    with conn.cursor() as cursor, cursor.copy(
                        sql.SQL("COPY {} FROM STDIN WITH (FORMAT BINARY)").format(target)
                    ) as writer:
                        writer.set_types([column.type_code for column in fields])
                        transferred = 0
                        for row in source.execute(f'SELECT * FROM "{table}"'):
                            writer.write_row(row)
                            transferred += 1
                    imported, = conn.execute(sql.SQL("SELECT count(*) FROM {}").format(target)).fetchone()
                    if imported != transferred:
                        raise RuntimeError(f"data transfer count mismatch for {schema}.{table}")
                    if table in ("counter", "chunks"):
                        counts[f"{schema}.{table}"] = imported
                if schema != "access":
                    counter = conn.execute("SELECT sequence,bytes FROM counter").fetchall()
                    if counter != source.execute("SELECT sequence,bytes FROM counter").fetchall() or len(counter) != 1:
                        raise RuntimeError(f"revision counter mismatch for {schema}")
                    size = conn.execute("SELECT coalesce(sum(octet_length(payload)),0) FROM chunks").fetchone()
                    if size != source.execute("SELECT coalesce(sum(length(payload)),0) FROM chunks").fetchone() or size[0] != counter[0][1]:
                        raise RuntimeError(f"payload size mismatch for {schema}")
    return counts
