import os
import re
import sqlite3
import tempfile
import unittest
from datetime import datetime, timedelta, timezone
from pathlib import Path
from unittest.mock import patch

from reset import reset

MONDAY = datetime(2026, 12, 21, 2, tzinfo=timezone.utc)
SCHEMA = (
    Path(__file__).resolve().parents[4]
    / "waltid-libraries/protocols/waltid-openid4vc-wallet-persistence-server"
    / "src/main/kotlin/id/walt/wallet2/persistence/Wallet2Tables.kt"
)
# Seed the API's table names independently of the cleanup allowlist.
TABLES = re.findall(r'Table\("(wallet2_\w+)"\)', SCHEMA.read_text())


class DemoResetTest(unittest.TestCase):
    def setUp(self):
        namespace = patch.dict(os.environ, POD_NAMESPACE="identity-main")
        namespace.start()
        self.addCleanup(namespace.stop)
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.path = Path(directory.name) / "wallet2.db"
        self.db = sqlite3.connect(self.path)
        self.addCleanup(self.db.close)
        self.db.execute("CREATE TABLE wallet2_wallets (id INTEGER PRIMARY KEY)")
        self.db.execute("CREATE TABLE wallet2_account_wallets (id REFERENCES wallet2_wallets(id))")
        for table in TABLES:
            self.db.execute(f"CREATE TABLE IF NOT EXISTS {table} (id INTEGER)")
            self.db.execute(f"INSERT INTO {table} VALUES (1)")
        self.db.commit()

    def test_reset_once_per_window(self):
        reset(self.path, MONDAY)
        for table in TABLES:
            self.assertIsNone(self.db.execute(f"SELECT 1 FROM {table}").fetchone(), table)
        self.db.execute("INSERT INTO wallet2_auth_identifiers VALUES (2)")
        self.db.commit()
        reset(self.path, MONDAY + timedelta(minutes=1))
        self.assertEqual(self.db.execute("SELECT * FROM wallet2_auth_identifiers").fetchall(), [(2,)])
        reset(self.path, MONDAY + timedelta(weeks=1))
        self.assertEqual(self.db.execute("SELECT * FROM wallet2_auth_identifiers").fetchall(), [])

    def test_incomplete_deletion_rolls_back_including_completion_marker(self):
        self.db.execute("CREATE TRIGGER keep_wallet BEFORE DELETE ON wallet2_wallets BEGIN SELECT RAISE(IGNORE); END")
        with self.assertRaisesRegex(RuntimeError, "incomplete deletion"):
            reset(self.path, MONDAY)
        self.assertEqual(self.db.execute("SELECT * FROM wallet2_account_wallets").fetchall(), [(1,)])
        self.db.execute("DROP TRIGGER keep_wallet")
        reset(self.path, MONDAY)
        self.assertEqual(self.db.execute("SELECT * FROM wallet2_account_wallets").fetchall(), [])

    def test_schema_drift_refuses_partial_reset(self):
        self.db.execute("CREATE TABLE wallet2_new_store (id INTEGER)")
        with self.assertRaisesRegex(RuntimeError, "schema"):
            reset(self.path, MONDAY)
        self.assertEqual(self.db.execute("SELECT * FROM wallet2_auth_identifiers").fetchall(), [(1,)])

    def test_missing_database_is_not_created(self):
        missing = self.path.with_name("missing.db")
        with self.assertRaises(sqlite3.OperationalError):
            reset(missing, MONDAY)
        self.assertFalse(missing.exists())

    def test_rejects_other_namespaces_and_late_runs(self):
        with patch.dict(os.environ, POD_NAMESPACE="test-identity-main"), self.assertRaisesRegex(RuntimeError, "namespace"):
            reset(self.path, MONDAY)
        with self.assertRaisesRegex(RuntimeError, "window"):
            reset(self.path, MONDAY + timedelta(minutes=20))
        self.assertEqual(self.db.execute("SELECT * FROM wallet2_auth_identifiers").fetchall(), [(1,)])
