"""Weekly reset of the hosted demo's Wallet API 2 SQLite database."""

import json
import os
import sqlite3
from contextlib import closing
from datetime import datetime, timezone
from pathlib import Path

# Wallet2Tables in child-before-parent order. Never delete from a discovered table.
TABLES = (
    "wallet2_issuance_sessions",
    "wallet2_account_auth_data",
    "wallet2_identifier_auth_data",
    "wallet2_auth_identifiers",
    "wallet2_account_wallets",
    "wallet2_dids",
    "wallet2_credentials",
    "wallet2_keys",
    "wallet2_wallet_did_stores",
    "wallet2_wallet_credential_stores",
    "wallet2_wallet_key_stores",
    "wallet2_did_stores",
    "wallet2_credential_stores",
    "wallet2_key_stores",
    "wallet2_wallets",
)


def reset(path, now):
    if os.environ.get("POD_NAMESPACE") != "identity-main":
        raise RuntimeError("wrong namespace")
    if now.weekday() != 0 or now.hour != 2 or now.minute >= 20:
        raise RuntimeError("outside reset window")

    with closing(sqlite3.connect(path.as_uri() + "?mode=rw", uri=True, timeout=60)) as db, db:
        db.execute("PRAGMA foreign_keys = ON")
        db.execute("PRAGMA secure_delete = ON")
        db.execute("BEGIN IMMEDIATE")
        tables = db.execute("SELECT name FROM sqlite_schema WHERE type='table' AND name GLOB 'wallet2_*'")
        if {name for name, in tables} != set(TABLES):
            raise RuntimeError("unexpected Wallet2 schema")

        # A duplicate Job must not delete accounts created after this week's commit.
        db.execute("CREATE TABLE IF NOT EXISTS demo_reset (id INTEGER PRIMARY KEY, day TEXT NOT NULL)")
        day = now.date().isoformat()
        if db.execute("SELECT 1 FROM demo_reset WHERE id=1 AND day>=?", (day,)).fetchone():
            return

        for table in TABLES:
            db.execute(f"DELETE FROM {table}")
        for table in TABLES:
            if db.execute(f"SELECT 1 FROM {table} LIMIT 1").fetchone():
                raise RuntimeError("incomplete deletion")
        db.execute("INSERT OR REPLACE INTO demo_reset VALUES (1, ?)", (day,))


if __name__ == "__main__":
    try:
        reset(Path("/data/wallet2.db"), datetime.now(timezone.utc))
    except Exception as error:
        reason = str(error) if isinstance(error, RuntimeError) else getattr(error, "sqlite_errorname", type(error).__name__)
        print(json.dumps({"log.level": "ERROR", "message": "wallet2 demo reset failed", "reason": reason}))
        raise SystemExit(1)
    print(json.dumps({"log.level": "INFO", "message": "wallet2 demo reset committed"}))
