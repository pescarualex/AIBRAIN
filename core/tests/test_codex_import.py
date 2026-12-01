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
    def test_queue_search_and_sourced_memories(self):
        with tempfile.TemporaryDirectory() as tmp:
            home = Path(tmp)
            sessions = home / ".codex/sessions"
            sessions.mkdir(parents=True)
            db = home / "memory.db"
            env = dict(os.environ, AIBRAIN_DB=str(db))
            def line(kind, payload):
                return json.dumps({"type":kind,"timestamp":"2026-01-01T10:00:00Z","payload":payload}) + "\n"
            def message(text):
                return line("response_item",{"type":"message","role":"user","content":[{"type":"input_text","text":text}]})
            transcript = sessions / "one.jsonl"
            transcript.write_text(line("session_meta",{"id":"one","cwd":"/test"}) + message("original zebrafish preference"))
            def cmd(*args, input=None, check=True):
                return subprocess.run(["java","-Duser.home="+tmp,"-jar",str(JAR),*args],env=env,input=input,text=True,capture_output=True,check=check)
            cmd("ingest-codex")
            pending = cmd("pending").stdout.strip().split("\t")
            self.assertEqual(pending[-2:], ["0", "1"])
            segments = json.dumps([{"topic":"Fish topic","summary":"Test zebra memory","start_seq":0}])
            cmd("set-segments","codex:one","1",input=segments)
            self.assertIn("[topic] Fish topic",cmd("search","zebra").stdout)
            self.assertIn("zebrafish",cmd("search","zebrafish","--source","codex","--project","test").stdout)
            self.assertNotIn("zebrafish preference",cmd("search","zebrafish","--source","claude_code").stdout)
            self.assertIn("Partial match",cmd("search","zebrafish","unmatchedword").stdout)
            self.assertIn("No results",cmd("search","!!!").stdout)
            self.assertIn("original zebrafish preference",cmd("context","codex:one","0").stdout)
            memory = {"kind":"preference","content":"zebrafish","source_session":"codex:one","source_seq":0,"attribution":"user"}
            cmd("memory-add",input=json.dumps(memory))
            self.assertIn("source verified",cmd("memory-find","zebrafish").stdout)
            second = dict(memory, kind="project", content="research")
            cmd("memory-add",input=json.dumps(second))
            cmd("memory-link",input=json.dumps({"from_id":1,"to_id":2,"relation":"related_to","source_session":"codex:one","source_seq":0}))
            self.assertIn("1 --related_to--> 2",cmd("memory-links","1").stdout)
            cmd("memory-state","1","superseded","2")
            self.assertIn("superseded",cmd("memory-find","zebrafish").stdout)
            with transcript.open("a") as f: f.write(message("additional sentence"))
            cmd("ingest-codex")
            self.assertIn("updated: 1",cmd("queue-status").stdout)
            self.assertIn("needs refresh",cmd("recall").stdout)
            self.assertNotEqual(cmd("set-segments","codex:one","1",input=segments,check=False).returncode,0)
            revision = cmd("pending").stdout.strip().split("\t")[-1]
            cmd("set-segments","codex:one",revision,input=segments)
            self.assertIn("updated: 0",cmd("queue-status").stdout)
            transcript.write_text(line("session_meta",{"id":"one","cwd":"/test"}) + message("different content"))
            cmd("ingest-codex")
            self.assertIn("source changed or missing",cmd("memory-find","zebrafish").stdout)
            cmd("forget-session","codex:one")
            self.assertIn("+0 sessions",cmd("ingest-codex").stdout)
            with sqlite3.connect(db) as c:
                self.assertEqual(c.execute("select count(*) from sessions").fetchone()[0],0)
                self.assertEqual(c.execute("select count(*) from memories").fetchone()[0],0)
            self.assertTrue(transcript.exists())
            cmd("include","session","codex:one")
            self.assertIn("+1 sessions",cmd("ingest-codex").stdout)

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
