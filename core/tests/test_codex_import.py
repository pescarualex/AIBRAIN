#!/usr/bin/env python3
"""Integration test for the packaged importer; run after mvn package."""
import json
import os
from pathlib import Path
import sqlite3
import subprocess
import tempfile
import unittest

JAR = Path(__file__).resolve().parents[2] / "claude-memory/bin/memory.jar"


class CodexImportTest(unittest.TestCase):
    def test_import_incremental_and_subagent_isolation(self):
        with tempfile.TemporaryDirectory() as tmp:
            home = Path(tmp)
            sessions = home / ".codex/sessions/2026/01/01"
            sessions.mkdir(parents=True)
            db = home / "memory.db"
            env = dict(os.environ, AIBRAIN_DB=str(db))

            def record(kind, **payload):
                return json.dumps({"type": kind, "timestamp": "2026-01-01T10:00:00Z", "payload": payload}) + "\n"

            def message(role, text, **extra):
                return record("response_item", type="message", role=role,
                              content=[{"type": "input_text" if role == "user" else "output_text", "text": text}], **extra)

            main = sessions / "main.jsonl"
            main.write_text(record("session_meta", id="main", cwd="/project")
                + message("developer", "secret instruction") + message("user", "unique question")
                + message("assistant", "intermediate", phase="commentary")
                + message("assistant", "unique answer", phase="final_answer"))
            (sessions / "child.jsonl").write_text(record("session_meta", id="child", parent_thread_id="main")
                + record("session_meta", id="main") + message("user", "copied history"))

            def ingest():
                return subprocess.check_output(["java", "-Duser.home=" + tmp, "-jar", str(JAR), "ingest-codex"], env=env, text=True)

            self.assertIn("+1 sessions, +2 messages", ingest())
            self.assertIn("+0 sessions, +0 messages", ingest())
            with sqlite3.connect(db) as c:
                self.assertEqual(c.execute("select id,source from sessions").fetchall(), [("codex:main", "codex")])
                self.assertEqual(c.execute("select text from messages order by seq").fetchall(), [("unique question",), ("unique answer",)])
            # A partially written JSON line must not erase the previous snapshot.
            with main.open("a") as f:
                f.write('{"type":')
            self.assertIn("+0 sessions, +0 messages", ingest())
            with sqlite3.connect(db) as c:
                self.assertEqual(c.execute("select count(*) from messages").fetchone()[0], 2)


if __name__ == "__main__":
    unittest.main()
