#!/usr/bin/env python3
"""Compare logical payloads and inspect the baseline schema's indexed paging plan."""
import json
import sqlite3
import sys
from pathlib import Path

schema = Path(sys.argv[1]).read_text()
db = sqlite3.connect(":memory:")
# SQLDelight labels introduce application queries in the same file as its DDL.
start = schema.index("CREATE TABLE credentials (")
db.executescript(schema[start:schema.index(";", start) + 1])
rows = [("c%04d" % idx, "x" * 4096) for idx in range(512)]
db.executemany("INSERT INTO credentials(id, serialized_credential, added_at) VALUES(?,?,0)", rows)
value = dict(credentials=dict(rows), cursor="c0064")
blob = json.dumps(value, separators=(",", ":")).encode()
page = "SELECT id FROM credentials WHERE id > ? ORDER BY id LIMIT 64"
print(json.dumps({"sqliteVersion": sqlite3.sqlite_version, "rows": len(rows), "bytesPerCredential": 4096,
                  "serializedWholeObjectBytes": len(blob), "newCursorValueBytes": len(value["cursor"].encode()),
                  "selectedIds": len(db.execute(page, ("c0064",)).fetchall()),
                  "pagePlan": [r[3] for r in db.execute("EXPLAIN QUERY PLAN " + page, ("c0064",))]},
                 indent=2))
