#!/usr/bin/env python3
"""Run the chat migration twice on a COPY of an existing AIBRAIN database and check that
the existing commands and the SessionStart hook give the same results as before.

    python3 chat/tests/test_real_db_copy.py            # copies ~/.aibrain/memory.db
    AIBRAIN_SOURCE_DB=/path/to/memory.db python3 ...    # another database

The source database is only read (sqlite backup API); everything runs on the copy.
Also exercises the installed plugin's memory.jar when one is found.
"""
from contextlib import closing
import glob
import json
import os
from pathlib import Path
import shutil
import sqlite3
import subprocess
import tempfile
import unittest

REPO = Path(__file__).resolve().parents[2]
CHAT_JAR = REPO / "chat/target/aibrain-chat.jar"
SOURCE = Path(os.environ.get("AIBRAIN_SOURCE_DB", Path.home() / ".aibrain/memory.db"))
SIMBO = str(Path.home() / "Documents/dev/simboNotes")
SIMBO_KEY = SIMBO.replace("/", "-").replace(".", "-")


def jars():
    found = [REPO / "claude-memory/bin/memory.jar"]
    found += [Path(p) for p in sorted(glob.glob(str(Path.home() / ".claude/plugins/cache/*/claude-memory/*/bin/memory.jar")))]
    return found


@unittest.skipUnless(SOURCE.exists(), f"no database at {SOURCE}")
class RealDatabaseCopyTest(unittest.TestCase):
    def setUp(self):
        self.tmp = Path(tempfile.mkdtemp(prefix="aibrain-dbcopy-"))
        self.db = self.tmp / "memory.db"
        with closing(sqlite3.connect(f"file:{SOURCE}?mode=ro", uri=True)) as src, closing(sqlite3.connect(self.db)) as dst:
            src.backup(dst)
        self.env = dict(os.environ, AIBRAIN_DB=str(self.db), AIBRAIN_EMBED_MODEL="none-for-test")

    def tearDown(self):
        shutil.rmtree(self.tmp, ignore_errors=True)

    def run_jar(self, jar, *args, stdin=""):
        r = subprocess.run(["java", "-jar", str(jar), *args], env=self.env, input=stdin,
                           capture_output=True, text=True, timeout=300)
        self.assertEqual(r.returncode, 0, f"{jar} {args}: {r.stderr}")
        self.assertNotIn("Exception", r.stderr, f"{jar} {args}")
        return r.stdout

    def snapshot(self, jar):
        hook = json.loads(self.run_jar(jar, "hook", stdin=json.dumps({"cwd": SIMBO})))
        return {
            "stats": self.run_jar(jar, "stats"),
            "recall": self.run_jar(jar, "recall", "8"),
            "search": self.run_jar(jar, "search", "SQLite"),
            "search-filtered": self.run_jar(jar, "search", "grafice", "--project", "simboNotes"),
            "relevant": self.run_jar(jar, "relevant-context", "grafice", "--project", SIMBO_KEY, "--lexical-only"),
            "profile": self.run_jar(jar, "project-profile", SIMBO_KEY),
            "exclusions": self.run_jar(jar, "exclusions"),
            "queue": self.run_jar(jar, "queue-status"),
            "hook": hook["hookSpecificOutput"]["additionalContext"],
        }

    def strip_chat(self):
        """Turn the copy back into a pre-chat database (the source may already have been migrated)."""
        with closing(sqlite3.connect(self.db)) as c:
            for t in ("chat_turn_metrics", "chat_task_context", "chat_route_sessions", "chat_task_events", "chat_routes",
                      "chat_running", "chat_settings", "chat_plans", "chat_changes", "chat_steps", "chat_agent_usage", "chat_agent_state", "chat_messages", "chat_threads"):
                c.execute(f"DROP TABLE IF EXISTS {t}")
            c.execute("DELETE FROM meta WHERE key='chat_schema_version'")
            c.commit()

    def chat_rows(self):
        with closing(sqlite3.connect(self.db)) as c:
            return [c.execute(f"SELECT * FROM {t} ORDER BY 1,2").fetchall()
                    for t in ("chat_threads", "chat_messages", "chat_agent_state", "chat_agent_usage")]

    def test_thread_topics_migration_keeps_real_threads(self):
        """The real threads (one per project until v5) keep their ids and messages; topic ''."""
        with closing(sqlite3.connect(self.db)) as c:
            if not c.execute("SELECT 1 FROM sqlite_master WHERE name='chat_threads'").fetchone():
                self.skipTest("no chat in this database")
            threads = c.execute("SELECT id, project, root, created_at FROM chat_threads ORDER BY id").fetchall()
            messages = c.execute("SELECT thread_id, count(*), max(seq) FROM chat_messages GROUP BY thread_id ORDER BY 1").fetchall()
            has_topics = any(r[1] == "topic" for r in c.execute("PRAGMA table_info(chat_threads)"))
            topics = dict(c.execute(f"SELECT id, {'topic' if has_topics else repr('')} FROM chat_threads"))
        self.run_jar(CHAT_JAR, "--migrate")
        with closing(sqlite3.connect(self.db)) as c:
            self.assertEqual(c.execute("SELECT id, project, root, created_at FROM chat_threads ORDER BY id").fetchall(), threads)
            self.assertEqual(dict(c.execute("SELECT id, topic FROM chat_threads")), topics)
            self.assertEqual(c.execute("SELECT thread_id, count(*), max(seq) FROM chat_messages GROUP BY thread_id ORDER BY 1").fetchall(),
                             messages)
        print(f"\nthreads kept through v5: {len(threads)}")

    def test_migration_on_already_migrated_db_keeps_chat_data(self):
        self.run_jar(CHAT_JAR, "--migrate")
        before = self.chat_rows()
        hook = self.snapshot(jars()[0])
        for _ in range(2):
            self.run_jar(CHAT_JAR, "--migrate")
        self.assertEqual(self.chat_rows(), before)
        self.assertEqual(self.snapshot(jars()[0]), hook)
        print(f"\nchat data kept: {len(before[0])} thread(s), {len(before[1])} message(s)")

    def test_migration_twice_keeps_commands_and_hook(self):
        self.strip_chat()
        all_jars = jars()
        before = {str(j): self.snapshot(j) for j in all_jars if j.exists()}
        with closing(sqlite3.connect(self.db)) as c:
            core_tables = {r[0] for r in c.execute("SELECT name FROM sqlite_master")}
            counts = {t: c.execute(f"SELECT count(*) FROM {t}").fetchone()[0] for t in ("sessions", "messages", "segments", "memories")}
        for _ in range(2):
            self.assertRegex(self.run_jar(CHAT_JAR, "--migrate"), r"chat schema v\d+ ok")
        with closing(sqlite3.connect(self.db)) as c:
            names = {r[0] for r in c.execute("SELECT name FROM sqlite_master")}
            added = names - core_tables
            self.assertTrue({"chat_threads", "chat_messages", "chat_agent_state", "chat_agent_usage", "chat_steps", "chat_changes", "idx_chat_messages_thread"} <= added)
            self.assertTrue(all("chat" in n for n in added), added)   # nothing else is created
            self.assertTrue(core_tables <= names)                       # nothing is dropped
            self.assertEqual({t: c.execute(f"SELECT count(*) FROM {t}").fetchone()[0] for t in counts}, counts)
            self.assertEqual(c.execute("PRAGMA integrity_check").fetchone()[0], "ok")
        for jar, snap in before.items():
            after = self.snapshot(jar)
            for key in snap:
                self.assertEqual(after[key], snap[key], f"{jar}: {key} changed after the migration")
            self.assertIn("AIBRAIN memory:", after["hook"])
        print("\nchecked jars:", ", ".join(before))
        print("hook context (Simbo):", before[str(all_jars[0])]["hook"].splitlines()[0])


if __name__ == "__main__":
    unittest.main(verbosity=2)
