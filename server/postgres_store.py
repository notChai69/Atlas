import sqlite3


MAP_SCHEMAS = ("xaero", "voxy")
SCHEMAS = (*MAP_SCHEMAS, "access")


def postgres_sql(query):
    if query == "BEGIN IMMEDIATE":
        return "BEGIN"
    return query.replace("?", "%s").replace(" WITHOUT ROWID", "").replace("ORDER BY max(abs(", "ORDER BY greatest(abs(")


class Connection:
    def __init__(self, database, schema):
        self.database = database
        self.raw = database.acquire()
        try:
            self.execute("SELECT set_config('search_path', ?, false)", (schema + ", pg_catalog",))
        except Exception:
            self.close()
            raise

    def execute(self, query, parameters=None):
        try:
            return self.raw.execute(postgres_sql(query), parameters)
        except self.database.driver.Error as error:
            raise sqlite3.OperationalError("PostgreSQL operation failed") from error

    def executescript(self, query):
        return self.execute(query)

    def __enter__(self):
        return self

    def __exit__(self, kind, value, traceback):
        if self.raw.info.transaction_status in (
            self.database.driver.pq.TransactionStatus.INTRANS, self.database.driver.pq.TransactionStatus.INERROR
        ):
            self.execute("ROLLBACK" if kind else "COMMIT")

    def close(self):
        self.database.pool.putconn(self.raw)


class PostgresDatabase:
    def __init__(self, dsn):
        import psycopg
        from psycopg_pool import ConnectionPool, PoolTimeout

        self.driver = psycopg
        self.pool_timeout = PoolTimeout
        self.pool = ConnectionPool(dsn, min_size=1, max_size=12, timeout=3,
                                   kwargs={"autocommit": True, "connect_timeout": 4})
        self.pool.wait(timeout=8)
        with self.pool.connection() as conn:
            for schema in SCHEMAS:
                conn.execute(f'CREATE SCHEMA IF NOT EXISTS "{schema}"')

    def acquire(self):
        try:
            return self.pool.getconn()
        except self.pool_timeout as error:
            raise sqlite3.OperationalError("PostgreSQL connections are busy") from error

    def connect(self, schema):
        if schema not in SCHEMAS:
            raise ValueError("invalid Atlas database schema")
        return Connection(self, schema)
