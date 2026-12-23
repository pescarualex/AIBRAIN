#!/usr/bin/env python3
"""Integration tests for aibrain-chat with simulated CLIs; run after `mvn package` in chat/.

    python3 chat/tests/test_chat.py
"""
from contextlib import closing
import json
import os
from pathlib import Path
import shutil
import sqlite3
import subprocess
import sys
import tempfile
import time
import unittest

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[1]
CHAT_JAR = REPO / "chat/target/aibrain-chat.jar"
MEMORY_JAR = REPO / "claude-memory/bin/memory.jar"
MOCK = HERE / "mock_cli.py"


def project_key(path):
    return str(path).replace("/", "-").replace(".", "-")


class ChatTest(unittest.TestCase):
    def setUp(self):
        self.tmp = Path(tempfile.mkdtemp(prefix="aibrain-chat-test-"))
        self.home = self.tmp / "home"
        self.home.mkdir()
        self.proj = (self.tmp / "Simbo").resolve()
        (self.proj / ".git").mkdir(parents=True)
        (self.proj / "src").mkdir()
        self.db = self.tmp / "memory.db"
        self.log = self.tmp / "calls.jsonl"
        bins = self.tmp / "bin"
        bins.mkdir()
        for agent in ("claude", "codex"):
            w = bins / agent
            w.write_text(f'#!/bin/sh\nexec "{sys.executable}" "{MOCK}" {agent} "$@"\n')
            w.chmod(0o755)
        self.env = dict(os.environ, AIBRAIN_CHAT_ROUTER="off", HOME=str(self.home), AIBRAIN_DB=str(self.db), MOCK_LOG=str(self.log),
                        MOCK_STATE=str(self.tmp / "state"),
                        AIBRAIN_CHAT_CLAUDE_BIN=str(bins / "claude"), AIBRAIN_CHAT_CODEX_BIN=str(bins / "codex"))
        for k in ("MOCK_FAIL_CLAUDE", "MOCK_FAIL_CODEX", "MOCK_DELAY_CLAUDE", "MOCK_DELAY_CODEX",
                  "MOCK_EMPTY_CLAUDE", "MOCK_EMPTY_CODEX", "MOCK_EDIT_CLAUDE", "MOCK_EDIT_CODEX"):
            self.env.pop(k, None)

    def tearDown(self):
        shutil.rmtree(self.tmp, ignore_errors=True)

    def chat(self, *lines, cwd=None, cmd=None, **env):
        r = subprocess.run(cmd or ["java", "-jar", str(CHAT_JAR)], cwd=cwd or self.proj, input="\n".join(lines) + "\n",
                           text=True, capture_output=True, env=dict(self.env, **env), timeout=120)
        self.assertEqual(r.returncode, 0, r.stderr)
        return r.stdout

    def calls(self):
        if not self.log.exists():
            return []
        return [json.loads(l) for l in self.log.read_text(encoding="utf-8").splitlines()]

    def sql(self, query, *params):
        with closing(sqlite3.connect(self.db)) as c:
            return c.execute(query, params).fetchall()

    def state(self, agent):
        rows = self.sql("SELECT session_id,delivered_seq FROM chat_agent_state WHERE agent=?", agent)
        return rows[0] if rows else None

    # Acceptance 1: Codex finds Claude's proposal without the user pasting it.
    def test_codex_reviews_claude_solution_from_thread(self):
        out = self.chat("@claude propune o soluție pentru cache", "@codex verifică soluția lui Claude")
        calls = self.calls()
        self.assertEqual([c["agent"] for c in calls], ["claude", "codex"])
        self.assertIn("Claude · răspuns la #1", out)
        self.assertIn("Codex · răspuns la #3", out)
        codex_in = calls[1]["stdin"]
        self.assertIn("SOLUȚIA-ALFA", codex_in)
        self.assertIn("#2 claude (answer to #1)", codex_in)
        self.assertIn("#1 user → claude", codex_in)
        self.assertTrue(codex_in.rstrip().endswith("verifică soluția lui Claude"))
        rows = self.sql("SELECT seq,author,recipients,reply_to,status FROM chat_messages ORDER BY seq")
        self.assertEqual(rows, [(1, "user", "claude", None, "ok"), (2, "claude", "user", 1, "ok"),
                                (3, "user", "codex", None, "ok"), (4, "codex", "user", 3, "ok")])
        self.assertEqual(self.state("claude")[1], 1)
        self.assertEqual(self.state("codex")[1], 3)

    # Acceptance 2: @both gives two distinct answers tied to the same message, in parallel.
    def test_both_parallel_same_message(self):
        self.chat("@claude propune o soluție")
        out = self.chat("@both compară variantele", MOCK_DELAY_CLAUDE="1.5", MOCK_DELAY_CODEX="1.5")
        claude, codex = [c for c in self.calls()[1:]]
        by = {c["agent"]: c for c in (claude, codex)}
        # Overlapping runs: both started before either finished.
        self.assertLess(max(c["start"] for c in by.values()), min(c["end"] for c in by.values()))
        rows = self.sql("SELECT author,reply_to,text FROM chat_messages WHERE reply_to=3 ORDER BY author")
        self.assertEqual([r[0] for r in rows], ["claude", "codex"])
        self.assertNotEqual(rows[0][2], rows[1][2])
        self.assertIn("Claude · răspuns la #3", out)
        self.assertIn("Codex · răspuns la #3", out)
        # Claude resumes its session (it already holds #1-#2); Codex is new and gets them as history.
        self.assertIn("--resume", by["claude"]["argv"])
        self.assertIn("No new thread messages since your last turn", by["claude"]["stdin"])
        self.assertIn("SOLUȚIA-ALFA", by["codex"]["stdin"])
        for c in by.values():
            self.assertIn("sent to claude and codex in parallel", c["stdin"])
            self.assertIn("New message #3 from user to claude, codex:\ncompară variantele", c["stdin"])

    # Acceptance 3: after a restart the thread is shown and continues with only the new messages.
    def test_restart_continues_with_delta(self):
        self.chat("@claude propune o soluție pentru cache", "@codex verifică soluția lui Claude")
        sid = self.state("claude")[0]
        out = self.chat("/history 10", "@claude ia în calcul observațiile lui Codex")
        self.assertIn("[#1] tu → @claude: propune o soluție pentru cache", out)
        self.assertIn("Codex · răspuns la #3", out)
        call = self.calls()[-1]
        self.assertEqual(call["argv"][-2:], ["--resume", sid])
        self.assertIn("#3 user → codex", call["stdin"])
        self.assertIn("#4 codex (answer to #3)", call["stdin"])
        self.assertNotIn("#1 user", call["stdin"])        # already in Claude's session
        self.assertNotIn("#2 claude", call["stdin"])      # its own answer
        self.assertEqual(self.state("claude"), (sid, 5))

    def test_project_thread_from_subdirectory(self):
        self.chat("@claude salut")
        out = self.chat("/history", cwd=self.proj / "src")
        self.assertIn("[#1] tu → @claude: salut", out)

    def test_project_option_from_outside_repo(self):
        self.chat("@claude salut")
        outside = self.tmp / "elsewhere"
        outside.mkdir()
        out = self.chat("/history", cwd=outside, cmd=["java", "-jar", str(CHAT_JAR), "--project", str(self.proj / "src")])
        self.assertIn(f"({project_key(self.proj)})", out)
        self.assertIn("[#1] tu → @claude: salut", out)
        self.assertEqual(self.sql("SELECT count(*) FROM chat_threads"), [(1,)])
        self.assertEqual(self.calls()[0]["cwd"], str(self.proj))

    def test_project_option_rejects_missing_dir(self):
        r = subprocess.run(["java", "-jar", str(CHAT_JAR), "--project", str(self.tmp / "nope")], env=self.env,
                           capture_output=True, text=True, timeout=60)
        self.assertEqual(r.returncode, 2)
        self.assertIn("Nu există directorul proiectului", r.stderr)

    def test_redirected_output_is_plain(self):
        # Verificăm alegerea automată a formatului când ieșirea este redirecționată.
        self.env.pop("AIBRAIN_CHAT_COLOR", None)
        self.env.pop("NO_COLOR", None)
        self.env["TERM"] = "xterm"
        out = self.chat("@both analizează", MOCK_FAIL_CODEX="1")
        self.assertNotRegex(out, r"[\x00-\x08\x0b-\x1f\x7f-\x9f]")

        # Numerele provin din ordinea salvării. Afișarea celor două blocuri poate fi inversă.
        rows = self.sql("SELECT seq, author, reply_to, status, text FROM chat_messages ORDER BY seq")
        self.assertEqual([r[0] for r in rows], [1, 2, 3])
        self.assertEqual(rows[0], (1, "user", None, "ok", "analizează"))
        self.assertCountEqual([r[1:] for r in rows[1:]], [
            ("claude", 1, "ok", "claude răspunde la: analizează"),
            ("codex", 1, "error", "simulated Codex failure"),
        ])
        ids = {author: seq for seq, author, *_ in rows[1:]}
        rule = "─" * 40 + "\n"
        claude = (f"─── [#{ids['claude']}] Claude · răspuns la #1 ───\n"
                  "claude răspunde la: analizează\n" + rule)
        codex = (f"─── [#{ids['codex']}] Codex · EȘUAT la #1 ───\n"
                 "Eroare: simulated Codex failure\n" + rule)
        self.assertEqual(out.count("─── [#"), 2)
        self.assertTrue(claude + codex in out or codex + claude in out, out)

    def test_colors_and_whole_blocks(self):
        out = self.chat("@both analizează", AIBRAIN_CHAT_COLOR="always", MOCK_FAIL_CODEX="1",
                        MOCK_DELAY_CLAUDE="0.5", MOCK_DELAY_CODEX="0.5")
        reset = "\x1b[0m"
        # The two answers of an @both come in the order they finish (equal delays: either may be #2).
        self.assertRegex(out, r"\x1b\[1;97;48;5;52m \[#[23]\] Claude · răspuns la #1 \x1b\[0m\n")
        self.assertRegex(out, r"\x1b\[1;97;48;5;17m \[#\d\] Codex · EȘUAT la #1 \x1b\[0m\n")
        self.assertIn("\x1b[1;31mEroare: simulated Codex failure" + reset + "\n", out)
        self.assertEqual(out.count("\x1b[1;31m"), 1)
        self.assertNotIn(reset + reset, out)
        # Each @both answer is one contiguous block: header, text, rule.
        for name in ("Claude", "Codex"):
            start = out.index(f"] {name} · ")
            block = out[start:out.index("────────", start + 1)]
            other = "Codex" if name == "Claude" else "Claude"
            self.assertNotIn(f"] {other} · ", block)

    def test_installed_launcher_root_subdir_and_project(self):
        bindir = self.tmp / "localbin"
        r = subprocess.run(["sh", str(REPO / "chat/install.sh"), "--bin-dir", str(bindir), "--checkout", str(REPO)],
                           capture_output=True, text=True, env=self.env, timeout=60)
        self.assertEqual(r.returncode, 0, r.stderr)
        launcher = bindir / "dual-cli"
        self.assertTrue(launcher.is_symlink())
        self.assertEqual(Path(os.readlink(launcher)), REPO / "chat/aibrain-chat")
        self.chat("@claude din rădăcină", cmd=[str(launcher)])
        self.chat("@codex din subdirector", cwd=self.proj / "src", cmd=[str(launcher)])
        outside = self.tmp / "elsewhere"
        outside.mkdir()
        out = self.chat("/history", cwd=outside, cmd=[str(launcher), "--project", str(self.proj)])
        self.assertIn("[#1] tu → @claude: din rădăcină", out)
        self.assertIn("[#3] tu → @codex: din subdirector", out)
        self.assertEqual(self.sql("SELECT project FROM chat_threads"), [(project_key(self.proj),)])
        self.assertEqual({c["cwd"] for c in self.calls()}, {str(self.proj)})

    def test_new_command_starts_fresh_sessions_with_recent_exchanges_and_memory(self):
        self.chat("@claude propune o soluție pentru cache", "@codex verifică soluția lui Claude")
        old_claude, old_codex = self.state("claude")[0], self.state("codex")[0]
        thread = self.sql("SELECT id FROM chat_threads")[0][0]
        with closing(sqlite3.connect(self.db)) as c:
            for seq in range(5, 25):
                c.execute("INSERT INTO chat_messages(thread_id,seq,author,recipients,status,text,created_at) "
                          "VALUES(?,?,?,?,?,?,?)", (thread, seq, "user", "claude", "ok", f"umplutură {seq}", "2026-12-01"))
            c.execute("INSERT INTO sessions(id,source,project,title,ended_at,msg_count) VALUES(?,?,?,?,?,1)",
                      ("old-session", "claude_code", project_key(self.proj), "Sesiune veche", "2026-11-01"))
            c.execute("INSERT INTO messages(session_id,seq,role,ts,text) VALUES(?,?,?,?,?)",
                      ("old-session", 0, "user", "2026-11-01", "cache LRU ales anterior pentru proiect"))
            c.commit()
        out = self.chat("/new", "/status", "@claude continuă cu cache-ul", "/history 3")
        self.assertIn("[#25] — sesiune nouă —", out)
        self.assertIn("claude: sesiune nouă la următorul mesaj (după #25)", out)
        call = self.calls()[-1]
        self.assertIn("--session-id", call["argv"])
        self.assertNotIn(old_claude, call["argv"])
        prompt = call["stdin"]
        self.assertIn("The user started a new session for you (/new) after #25", prompt)
        self.assertIn("older message(s) omitted for length", prompt)
        self.assertEqual(prompt.count("umplutură"), 10)          # last exchanges only
        self.assertNotIn("sesiune nouă —", prompt.split("<history>")[1])  # marker is not history
        self.assertIn("<memory>", prompt)                       # AIBRAIN project memory
        self.assertIn("old-session", prompt)
        self.assertIn("<older-thread>", prompt)                 # matching older thread messages
        self.assertIn("SOLUȚIA-ALFA", prompt)
        self.assertNotEqual(self.state("claude")[0], old_claude)
        self.assertEqual(self.state("claude")[1], 26)
        self.assertEqual(self.state("codex"), (None, 25))        # Codex resets at its next turn
        self.assertNotEqual(old_codex, None)
        # After the fresh turn Claude resumes its new session with deltas again.
        self.chat("@claude și acum?")
        self.assertIn("--resume", self.calls()[-1]["argv"])

    def test_new_flag_at_startup(self):
        self.chat("@both salut")
        self.chat("@codex din nou", cmd=["java", "-jar", str(CHAT_JAR), "--new"])
        call = self.calls()[-1]
        self.assertEqual(call["argv"][:2], ["exec", "--json"])   # fresh, not `exec resume`
        self.assertIn("started a new session for you (/new) after #4", call["stdin"])
        self.assertIn("#1 user → claude,codex", call["stdin"])

    def test_invalid_session_starts_fresh_with_recent_history(self):
        self.chat("@claude propune o soluție")
        old = self.state("claude")[0]
        shutil.rmtree(self.tmp / "state/claude")
        out = self.chat("@claude continuă")
        resumed, fresh = self.calls()[-2:]
        self.assertEqual(resumed["result"], "missing")
        self.assertIn("--session-id", fresh["argv"])
        self.assertIn("#1 user → claude", fresh["stdin"])
        self.assertIn("SOLUȚIA-ALFA", fresh["stdin"])
        self.assertIn("sesiune nouă", out)
        new, delivered = self.state("claude")
        self.assertNotEqual(new, old)
        self.assertEqual(delivered, 3)

    def test_both_keeps_success_when_other_fails(self):
        out = self.chat("@both analizează modulul", MOCK_FAIL_CODEX="1")
        self.assertIn("Claude · răspuns la #1", out)
        self.assertIn("Codex · EȘUAT la #1", out)
        self.assertIn("simulated Codex failure", out)
        self.assertEqual(self.sql("SELECT author,status FROM chat_messages WHERE reply_to=1 ORDER BY author"),
                         [("claude", "ok"), ("codex", "error")])
        self.assertEqual(self.state("claude")[1], 1)
        self.assertIsNone(self.state("codex"))            # not advanced
        self.chat("@codex încearcă din nou")
        retry = self.calls()[-1]
        self.assertIn("#1 user → claude,codex", retry["stdin"])
        self.assertIn("claude (answer to #1)", retry["stdin"])
        self.assertNotIn("simulated Codex failure", retry["stdin"])  # failures are not history

    def test_timeout_stops_a_cli_that_is_still_running(self):
        import time
        start = time.monotonic()
        out = self.chat("@both salut", AIBRAIN_CHAT_TIMEOUT_SEC="1", MOCK_DELAY_CLAUDE="30")
        self.assertLess(time.monotonic() - start, 20, "the 1 s limit must stop the 30 s CLI")
        self.assertIn("Claude · EȘUAT la #1", out)
        self.assertIn("timeout după 1 s", out)
        self.assertIn("Codex · răspuns la #1", out)
        self.assertIsNone(self.state("claude"), "a stopped turn does not advance the agent")

    def test_oversized_message_is_shortened_in_history(self):
        huge = "ÎNCEPUT " + "x" * 60000 + " SFÂRȘIT"
        self.chat("@claude " + huge, "@codex ce zici?")
        codex_in = self.calls()[1]["stdin"]
        self.assertIn("caractere omise din mijloc", codex_in)
        self.assertIn("ÎNCEPUT", codex_in)
        self.assertIn("SFÂRȘIT", codex_in)
        self.assertLess(len(codex_in), 20000, "the 16000-char window must hold even for one huge message")

    def test_status_shows_usage_per_agent(self):
        out = self.chat("@claude unu", "@claude doi", "@codex trei", "/status")
        self.assertRegex(out, r"Claude · claude-mock-5 · context [\d,]+k / 1M \(\d+%\) · sesiune: 2 tururi")
        self.assertIn("≈\u00a0$0.10", out)
        self.assertRegex(out, r"Claude · .* · limite plan: 5 ore 42% \(resetare [^)]+\), săptămânal 23%")
        self.assertRegex(out, r"Codex · gpt-mock · context 30,3k / 400k \(8%\) · sesiune: 1 tur · 30k in / 300 out")
        self.assertIn("limite plan: 5 ore 12%", out)
        self.assertIn("săptămânal 80%", out)
        # A new session starts its totals again.
        out = self.chat("/new", "@claude patru", "/status")
        self.assertRegex(out, r"Claude · claude-mock-5 · context [\d,]+k / 1M \(\d+%\) · sesiune: 1 tur")
        self.assertEqual(self.sql("SELECT count(*) FROM chat_agent_usage")[0][0], 2)

    def test_empty_answer_is_a_turn_not_a_failure(self):
        out = self.chat("@both nu răspundeți nimic", MOCK_EMPTY_CLAUDE="1", MOCK_EMPTY_CODEX="1")
        self.assertIn("Claude · răspuns la #1", out)
        self.assertIn("Codex · răspuns la #1", out)
        self.assertNotIn("EȘUAT", out)
        self.assertIn("(răspuns gol)", out)
        self.assertEqual(self.state("claude")[1], 1)
        self.assertEqual(self.state("codex")[1], 1)

    def test_bad_command_does_not_end_the_chat(self):
        out = self.chat("/history abc", "@claude încă aici?")
        self.assertIn("Claude · răspuns la #1", out)

    def test_missing_route_is_not_sent(self):
        out = self.chat("salut fără destinatar")
        self.assertIn("@claude, @codex sau @both", out)
        self.assertEqual(self.calls(), [])
        self.assertEqual(self.sql("SELECT count(*) FROM chat_messages"), [(0,)])

    def test_fresh_session_gets_window_older_hits_and_memory(self):
        self.chat("@claude pornire")  # creates schema, thread and Claude state
        thread = self.sql("SELECT id FROM chat_threads")[0][0]
        with sqlite3.connect(self.db) as c:
            for seq in range(3, 50):
                text = "decizia ZEBRA-VECHE: păstrăm SQLite" if seq == 5 else f"mesaj de umplutură {seq}"
                c.execute("INSERT INTO chat_messages(thread_id,seq,author,recipients,status,text,created_at) "
                          "VALUES(?,?,?,?,?,?,?)", (thread, seq, "user", "claude", "ok", text, "2026-12-01"))
            c.execute("INSERT INTO sessions(id,source,project,title,ended_at,msg_count) VALUES(?,?,?,?,?,1)",
                      ("old-session", "claude_code", project_key(self.proj), "Sesiune veche", "2026-11-01"))
            c.execute("INSERT INTO messages(session_id,seq,role,ts,text) VALUES(?,?,?,?,?)",
                      ("old-session", 0, "user", "2026-11-01", "zebra-veche a fost aleasă pentru stocare"))
        self.chat("@codex ce am decis despre zebra-veche?")
        prompt = self.calls()[-1]["stdin"]
        self.assertIn("older message(s) omitted for length", prompt)
        self.assertIn("<older-thread>", prompt)
        self.assertIn("decizia ZEBRA-VECHE", prompt)
        self.assertIn("<memory>", prompt)
        self.assertIn("old-session", prompt)
        self.assertLessEqual(prompt.count("mesaj de umplutură"), 30)

    # Native transcripts hold the injected history; ingest must not import them.
    def test_ingest_skips_chat_transcripts(self):
        self.chat("@both propune o structură")
        claude_sid, codex_sid = self.state("claude")[0], self.state("codex")[0]
        self.assertTrue((self.home / ".claude/projects" / project_key(self.proj) / f"{claude_sid}.jsonl").exists())
        excl = set(self.sql("SELECT value FROM import_exclusions WHERE kind='session'"))
        self.assertEqual(excl, {(claude_sid,), ("codex:" + codex_sid,)})

        # Reproduce the problem without the exclusions, on a copy.
        copy = self.tmp / "copy.db"
        shutil.copy(self.db, copy)
        with sqlite3.connect(copy) as c:
            c.execute("DELETE FROM import_exclusions")
        self.ingest(copy)
        with sqlite3.connect(copy) as c:
            imported = {r[0] for r in c.execute("SELECT DISTINCT session_id FROM messages WHERE text LIKE '%<aibrain-chat>%'")}
        self.assertEqual(imported, {claude_sid, "codex:" + codex_sid})

        # With the exclusions written by the chat, the native transcripts stay out; only the
        # thread itself is imported, once, without the injected history or memory.
        self.ingest(self.db)
        self.assertEqual(self.sql("SELECT source, count(*) FROM sessions GROUP BY source"), [("aibrain_chat", 1)])
        self.assertEqual(self.sql("SELECT count(*) FROM messages WHERE text LIKE '%<aibrain-chat>%'"), [(0,)])

    def test_ingest_imports_the_thread_per_new_session(self):
        self.chat("@claude propune o soluție pentru cache", "@codex verifică soluția lui Claude")
        self.chat("@both ceva", MOCK_FAIL_CODEX="1")       # the failed Codex answer is not imported
        self.chat("/new", "@claude continuăm după /new")
        out = self.ingest(self.db)
        self.assertIn("aibrain-chat: +2 sessions, +8 messages", out)
        rows = self.sql("SELECT s.id, s.source, s.project, s.title, m.seq, m.role, m.text FROM sessions s "
                        "JOIN messages m ON m.session_id=s.id ORDER BY s.id, m.seq")
        first = [r for r in rows if r[0] == rows[0][0]]
        self.assertEqual([r[5] for r in first], ["user", "assistant", "user", "assistant", "user", "assistant"])
        self.assertEqual(first[0][6], "@claude propune o soluție pentru cache")
        self.assertTrue(first[1][6].startswith("[claude] claude răspunde la"))
        self.assertTrue(first[3][6].startswith("[codex] "))
        self.assertEqual(first[4][6], "@both ceva")
        self.assertEqual({r[1] for r in rows}, {"aibrain_chat"})
        self.assertEqual({r[2] for r in rows}, {project_key(self.proj)})
        self.assertEqual(first[0][3], "propune o soluție pentru cache")
        second = [r for r in rows if r[0] != rows[0][0]]
        self.assertEqual([r[6][:9] for r in second], ["@claude c", "[claude] "])
        # Nothing new: nothing re-imported. A new turn updates only the last stretch.
        self.assertIn("aibrain-chat: +0 sessions, +0 messages", self.ingest(self.db))
        self.chat("@codex și încă unul")
        self.assertIn("aibrain-chat: +1 sessions, +4 messages", self.ingest(self.db))
        queued = {r[0] for r in self.sql("SELECT session_id FROM index_queue")}
        self.assertIn(second[0][0], queued)
        # The usual exclusion works for a chat stretch too.
        subprocess.run(["java", "-jar", str(MEMORY_JAR), "exclude", "session", second[0][0]],
                       env=dict(self.env, AIBRAIN_DB=str(self.db)), check=True, capture_output=True)
        self.assertEqual(self.sql("SELECT count(*) FROM sessions WHERE id=?", second[0][0]), [(1,)])

    def ingest(self, db):
        r = subprocess.run(["java", f"-Duser.home={self.home}", "-jar", str(MEMORY_JAR), "ingest"],
                           env=dict(self.env, AIBRAIN_DB=str(db)), capture_output=True, text=True, timeout=120)
        self.assertEqual(r.returncode, 0, r.stderr)
        return r.stdout

    def test_steps_are_stored_with_each_answer(self):
        """What each agent did (from the CLI's event stream) is kept with its answer, paths relative."""
        # "propune" makes a two-line answer: the final text step must still be recognized and dropped.
        self.chat("@both propune ceva pentru cache")
        rows = dict(self.sql("SELECT m.author, s.json FROM chat_steps s JOIN chat_messages m "
                             "ON m.thread_id=s.thread_id AND m.seq=s.seq"))
        claude = [(x["k"], x["t"]) for x in json.loads(rows["claude"])]
        codex = [(x["k"], x["t"]) for x in json.loads(rows["codex"])]
        # Claude: its thinking, the file it read and the command, not its subagent's read; the final
        # text is the answer itself, so it is not repeated as a step.
        self.assertEqual(claude, [("think", "Citesc întâi README-ul proiectului."), ("read", "README.md"),
                                  ("run", "mvn -q test")])
        # Codex: the reasoning title, the command without its shell wrapper (once), the edited file.
        self.assertEqual(codex, [("think", "Verific structura proiectului"), ("run", "rg -n cache src"),
                                 ("edit", "src/Cache.java")])

    def git(self, *args):
        r = subprocess.run(["git", *args], cwd=self.proj, capture_output=True, text=True, timeout=60)
        self.assertEqual(r.returncode, 0, r.stderr)
        return r.stdout

    def git_repo(self):
        """A real repository (setUp only makes an empty .git directory)."""
        shutil.rmtree(self.proj / ".git")
        self.git("init", "-q")
        self.git("config", "user.email", "t@example.com")
        self.git("config", "user.name", "t")
        (self.proj / "src/A.txt").write_text("unu\n")
        self.git("add", "-A")
        self.git("commit", "-qm", "start")

    def test_plan_mode(self):
        """/plan @agent: the agent only proposes (read-only CLI mode, told so); its answer can be approved."""
        self.chat("/plan @claude cum facem cache-ul?")
        c = self.calls()[-1]
        self.assertEqual(c["argv"][c["argv"].index("--permission-mode") + 1], "plan")
        self.assertIn("[PLAN MODE] Do not change any file", c["stdin"])
        self.assertIn("cum facem cache-ul?", c["stdin"])
        self.assertEqual(self.sql("SELECT text FROM chat_messages WHERE author='user'"), [("cum facem cache-ul?",)])
        self.assertEqual(self.sql("SELECT seq FROM chat_plans"), [(1,)])
        # The plan from the ExitPlanMode call is the answer, before the final text.
        self.assertEqual(self.sql("SELECT text FROM chat_messages WHERE author='claude'"),
                         [("PLANUL: 1. citesc 2. schimb\n\nPlanul e gata pentru aprobare.",)])
        # Codex: a read-only sandbox, for a new session and a resumed one.
        self.chat("/plan @codex și tu", "/plan @codex încă o dată")
        for c in self.calls()[-2:]:
            self.assertIn('sandbox_mode="read-only"', c["argv"])
            self.assertEqual(c["argv"][c["argv"].index("-c") + 1], 'sandbox_mode="read-only"')
        self.assertIn("resume", self.calls()[-1]["argv"])
        # A message without /plan: the usual mode.
        self.chat("@claude implementează")
        self.assertNotIn("--permission-mode", self.calls()[-1]["argv"])
        self.assertNotIn("[PLAN MODE]", self.calls()[-1]["stdin"].split("New message #")[-1])
        self.assertNotIn('sandbox_mode="read-only"', self.calls()[-1]["argv"])
        self.assertEqual(len(self.sql("SELECT seq FROM chat_plans")), 3)

    def checks(self):
        return [t for (t,) in self.sql("SELECT text FROM chat_messages WHERE recipients='check' ORDER BY seq")]

    def test_check_runs_after_a_turn_that_changed_files(self):
        """/check sets the project's command; it runs after each turn with changes, in the thread's folder."""
        self.git_repo()
        out = self.chat("/check grep -q claude src/A.txt && echo verificat")
        self.assertIn("Verificarea după tururi: grep -q claude src/A.txt && echo verificat", out)
        # A turn without changes: no check.
        self.chat("@codex doar întreb")
        self.assertEqual(self.checks(), [])
        # A turn that changed files: the check passes, in one line.
        out = self.chat("@claude scrie", MOCK_EDIT_CLAUDE="src/A.txt")
        reply = self.sql("SELECT max(seq) FROM chat_messages WHERE author='claude'")[0][0]
        self.assertEqual(len(self.checks()), 1)
        self.assertTrue(self.checks()[0].startswith(f"Verificare după #{reply}: ✅ trece · grep -q claude"), self.checks())
        self.assertNotIn("\n", self.checks()[0])
        self.assertIn("✅ trece", out)                                              # the terminal shows it too
        saved = Path(self.checks()[0].split(" · ieșirea: ")[1])
        self.assertEqual(saved.read_text(), "verificat\n")
        self.assertEqual(saved, self.home / ".aibrain/turns" / str(self.sql("SELECT id FROM chat_threads")[0][0]) / f"{reply}.check")
        # A failing check: its code and last lines; the next prompt carries them to the agents.
        self.chat("/check echo boom; echo 'linia a doua' >&2; exit 3")
        self.chat("@claude iar", MOCK_EDIT_CLAUDE="src/A.txt")
        failed = self.checks()[-1]
        self.assertIn("❌ pică (cod 3)", failed)
        self.assertTrue(failed.endswith("\nboom\nlinia a doua"), failed)
        self.chat("@codex vezi ce a picat")
        self.assertIn("❌ pică (cod 3)", self.calls()[-1]["stdin"])
        self.assertIn("linia a doua", self.calls()[-1]["stdin"])
        # Too long: stopped at the timeout.
        self.chat("/check sleep 20")
        self.chat("@claude încă", MOCK_EDIT_CLAUDE="src/A.txt", AIBRAIN_CHECK_TIMEOUT="1")
        self.assertIn("⏱ neconcludentă (timeout după 1 s", self.checks()[-1])
        # Off: no more checks.
        self.assertIn("e oprită", self.chat("/check off"))
        n = len(self.checks())
        self.chat("@claude gata", MOCK_EDIT_CLAUDE="src/A.txt")
        self.assertEqual(len(self.checks()), n)
        self.assertEqual(self.sql("SELECT value FROM chat_settings WHERE key='check'"), [("off",)])

    def test_command_by_hand_runs_in_the_threads_folder(self):
        """!cmd runs now, in the thread's folder (a topic thread's worktree); its output goes in the thread."""
        self.git_repo()
        out = self.chat("!pwd; echo salut")
        self.assertIn("Comanda pwd; echo salut: ✅ cod 0", out)
        self.assertTrue(self.checks()[-1].endswith(f"\n{self.proj.resolve()}\nsalut"), self.checks()[-1])
        self.chat("@claude pe subiect", cmd=["java", "-jar", str(CHAT_JAR), "--thread", "ui"])
        self.chat("!pwd", cmd=["java", "-jar", str(CHAT_JAR), "--thread", "ui"])
        workdir = self.sql("SELECT workdir FROM chat_threads WHERE topic='ui'")[0][0]
        self.assertTrue(self.checks()[-1].endswith("\n" + str(Path(workdir).resolve())), self.checks()[-1])
        self.assertIn("❌ eșuată (cod 1)", self.chat("!false"))
        self.assertIn("Scrie comanda după !", self.chat("!"))

    def test_turn_changes_are_recorded_without_touching_git_state(self):
        self.git_repo()
        (self.proj / "src/A.txt").write_text("unu\nschimbat de mine\n")   # the user's own pending edit
        self.git("add", "src/A.txt")                                      # ... staged
        index_before = self.git("diff", "--cached")
        self.chat("@claude adaugă ceva", MOCK_EDIT_CLAUDE="src/B.txt")
        self.chat("@codex doar citește")
        rows = self.sql("SELECT m.author, c.files, c.added, c.removed, c.overlap FROM chat_changes c "
                        "JOIN chat_messages m ON m.thread_id=c.thread_id AND m.seq=c.seq")
        # Only Claude's turn changed something (one new file, one line); the user's edit is not counted.
        self.assertEqual(rows, [("claude", 1, 1, 0, 0)])
        before, after = self.sql("SELECT before_tree, after_tree FROM chat_changes")[0]
        # The trees live in the snapshot store (which reads the project's objects as an alternate).
        diff = subprocess.run(["git", "diff", before, after], cwd=self.proj, capture_output=True, text=True, check=True,
                              env=dict(os.environ, GIT_OBJECT_DIRECTORY=str(self.proj / ".git/aibrain-objects"),
                                       GIT_ALTERNATE_OBJECT_DIRECTORIES=str(self.proj / ".git/objects"))).stdout
        self.assertIn("+++ b/src/B.txt", diff)
        self.assertIn("+claude: adaugă ceva", diff)
        self.assertNotIn("A.txt", diff)
        # Saved with the answer, and the snapshots' objects are not in the project's own store.
        thread, seq = self.sql("SELECT thread_id, seq FROM chat_changes")[0]
        saved = (self.home / ".aibrain/turns" / str(thread) / f"{seq}.diff").read_text()
        self.assertIn("+claude: adaugă ceva", saved)
        blob = self.git("hash-object", "src/B.txt").strip()
        self.assertNotEqual(subprocess.run(["git", "cat-file", "-e", blob], cwd=self.proj).returncode, 0)
        self.assertEqual(subprocess.run(["git", "cat-file", "-e", blob], cwd=self.proj,
                                        env=dict(os.environ, GIT_OBJECT_DIRECTORY=str(self.proj / ".git/aibrain-objects"))).returncode, 0)
        # The user's index (staged edit) and branch are as they were; B.txt is just a new file.
        self.assertEqual(self.git("diff", "--cached"), index_before)
        self.assertEqual(self.git("log", "--oneline").count("\n"), 1)
        self.assertIn("?? src/B.txt", self.git("status", "--porcelain"))

    def test_an_answer_appears_with_its_steps_and_changes(self):
        """Another screen reading the thread never sees an answer before its steps, changes and saved diff."""
        import threading
        self.git_repo()
        seen, stop = [], threading.Event()

        def watch():
            c = sqlite3.connect(self.db, timeout=30)
            known = set()
            while not stop.is_set():
                try:
                    rows = c.execute("SELECT m.thread_id, m.seq, "
                                     "(SELECT count(*) FROM chat_steps s WHERE s.thread_id=m.thread_id AND s.seq=m.seq), "
                                     "(SELECT count(*) FROM chat_changes x WHERE x.thread_id=m.thread_id AND x.seq=m.seq) "
                                     "FROM chat_messages m WHERE m.author='claude'").fetchall()
                except sqlite3.OperationalError:
                    continue
                for t, seq, steps, changes in rows:
                    if seq in known:
                        continue
                    known.add(seq)
                    saved = (self.home / ".aibrain/turns" / str(t) / f"{seq}.diff").exists()
                    seen.append((seq, steps, changes, saved))
            c.close()

        w = threading.Thread(target=watch)
        w.start()
        try:
            self.chat(*[f"@claude pasul {i}" for i in range(12)], MOCK_EDIT_CLAUDE="src/D.txt")
        finally:
            stop.set()
            w.join()
        self.assertEqual(len(seen), 12)
        self.assertEqual([x for x in seen if not (x[1] and x[2] and x[3])], [])

    def test_big_untracked_files_are_left_out(self):
        """Untracked files over the limit are not snapshotted; the ones a turn makes big are listed."""
        self.git_repo()
        (self.proj / "date.bin").write_bytes(b"x" * 100)          # big before the turn: not the turn's
        self.chat("@claude mic", MOCK_EDIT_CLAUDE="src/C.txt", AIBRAIN_TURN_MAX_FILE="30")
        self.chat("@claude scrie un rând destul de lung", MOCK_EDIT_CLAUDE="src/mare.txt", AIBRAIN_TURN_MAX_FILE="30")
        rows = self.sql("SELECT seq, files, added FROM chat_changes ORDER BY seq")
        self.assertEqual(rows, [(2, 1, 1), (4, 0, 0)])
        thread = self.sql("SELECT id FROM chat_threads")[0][0]
        turns = self.home / ".aibrain/turns" / str(thread)
        self.assertIn("src/C.txt", (turns / "2.diff").read_text())
        self.assertNotIn("date.bin", (turns / "2.diff").read_text())
        self.assertFalse((turns / "2.big").exists())
        self.assertEqual((turns / "4.big").read_text(), "src/mare.txt\n")
        store = self.proj / ".git/aibrain-objects"
        big = self.git("hash-object", "date.bin").strip()
        self.assertFalse((store / big[:2] / big[2:]).exists())
        # A big file the turn changes is listed too (it was left out before and after).
        self.chat("@claude schimbă datele", MOCK_EDIT_CLAUDE="date.bin", AIBRAIN_TURN_MAX_FILE="30")
        self.assertEqual(self.sql("SELECT files FROM chat_changes WHERE seq=6"), [(0,)])
        self.assertEqual((turns / "6.big").read_text(), "date.bin\n")

    def test_files_left_from_an_older_database_are_replaced(self):
        """Thread ids restart with a new database: a turn never shows another one's saved files."""
        self.git_repo()
        self.chat("@claude unu", MOCK_EDIT_CLAUDE="src/E.txt")
        turns = self.home / ".aibrain/turns" / str(self.sql("SELECT id FROM chat_threads")[0][0])
        (turns / "4.diff").write_text("diff vechi\n")
        (turns / "4.big").write_text("vechi.bin\n")
        self.chat("@claude doi", MOCK_EDIT_CLAUDE="src/E.txt")
        self.assertIn("+claude: doi", (turns / "4.diff").read_text())
        self.assertFalse((turns / "4.big").exists())

    def test_both_turn_changes_are_marked_as_overlapping(self):
        self.git_repo()
        self.chat("@both lucrați", MOCK_EDIT_CLAUDE="src/C.txt", MOCK_EDIT_CODEX="src/X.txt",
                  MOCK_DELAY_CLAUDE="1", MOCK_DELAY_CODEX="1")
        rows = dict(self.sql("SELECT m.author, c.overlap FROM chat_changes c "
                             "JOIN chat_messages m ON m.thread_id=c.thread_id AND m.seq=c.seq"))
        self.assertEqual(rows, {"claude": 1, "codex": 1})

    def test_threads_by_topic_have_their_own_sessions(self):
        """--thread: another thread of the same project, with its own agent sessions and history."""
        self.chat("@claude propune o soluție pentru cache")
        out = self.chat("@claude ce știi până acum?", cmd=["java", "-jar", str(CHAT_JAR), "--thread", "  ui   nou "])
        self.assertIn("fir „ui nou”", out)
        threads = self.sql("SELECT id, topic FROM chat_threads ORDER BY id")
        self.assertEqual([t for _, t in threads], ["", "ui nou"])
        main, ui = (i for i, _ in threads)
        self.assertEqual(self.sql("SELECT thread_id, seq, author FROM chat_messages ORDER BY thread_id, seq"),
                         [(main, 1, "user"), (main, 2, "claude"), (ui, 1, "user"), (ui, 2, "claude")])
        # A fresh Claude session, without the main thread's messages as history.
        last = self.calls()[-1]
        self.assertNotIn("--resume", last["argv"])
        self.assertNotIn("propune o soluție pentru cache", last["stdin"])
        # Each thread keeps its own session: back on the main one, Claude resumes the first.
        sessions = dict(self.sql("SELECT thread_id, session_id FROM chat_agent_state WHERE agent='claude'"))
        self.assertNotEqual(sessions[main], sessions[ui])
        self.chat("@claude și pe firul principal")
        self.assertEqual(self.calls()[-1]["argv"][-2:], ["--resume", sessions[main]])
        self.assertEqual(self.sql("SELECT count(*) FROM chat_messages WHERE thread_id=?", ui), [(2,)])

    def test_topic_thread_works_in_its_own_worktree(self):
        """A topic thread gets a git worktree and branch: the agents work there, the project stays as it was."""
        self.git_repo()
        self.chat("@claude scrie", cmd=["java", "-jar", str(CHAT_JAR), "--thread", "Cache nou"], MOCK_EDIT_CLAUDE="src/F.txt")
        thread, workdir, branch = self.sql("SELECT id, workdir, branch FROM chat_threads WHERE topic='Cache nou'")[0]
        self.assertEqual(branch, f"aibrain/cache-nou-{thread}")
        self.assertEqual(Path(workdir), self.home / ".aibrain/worktrees" / f"{self.proj.name}-{thread}")
        self.assertEqual(Path(self.calls()[-1]["cwd"]).resolve(), Path(workdir).resolve())
        self.assertIn("own git worktree", self.calls()[-1]["stdin"])
        self.assertTrue((Path(workdir) / "src/F.txt").exists())
        self.assertFalse((self.proj / "src/F.txt").exists())
        self.assertIn(branch, self.git("branch", "--list", "aibrain/*"))
        self.assertEqual(self.sql("SELECT files FROM chat_changes"), [(1,)])
        # The main thread keeps the project's own checkout.
        self.chat("@claude pe principal")
        self.assertEqual(Path(self.calls()[-1]["cwd"]).resolve(), self.proj.resolve())
        self.assertNotIn("own git worktree", self.calls()[-1]["stdin"])
        # Opening the thread again reuses its worktree; a deleted one is made again on its branch.
        shutil.rmtree(workdir)
        self.chat("@claude din nou", cmd=["java", "-jar", str(CHAT_JAR), "--thread", "Cache nou"])
        self.assertTrue((Path(workdir) / ".git").exists())
        self.assertEqual(Path(self.calls()[-1]["cwd"]).resolve(), Path(workdir).resolve())

    def test_old_thread_table_gets_topics_keeping_ids(self):
        """A v4 database (one thread per project, project UNIQUE): rebuilt in place, ids and messages kept."""
        self.chat("@claude salut")
        with closing(sqlite3.connect(self.db)) as c:
            c.executescript("""
                ALTER TABLE chat_threads RENAME TO t_old;
                CREATE TABLE chat_threads(id INTEGER PRIMARY KEY, project TEXT NOT NULL UNIQUE, root TEXT NOT NULL,
                  created_at TEXT NOT NULL, updated_at TEXT NOT NULL);
                INSERT INTO chat_threads SELECT id, project, root, created_at, updated_at FROM t_old;
                DROP TABLE t_old;
                INSERT INTO chat_threads(id, project, root, created_at, updated_at) VALUES(7, 'altul', '/x', 'a', 'b');
                UPDATE meta SET value='4' WHERE key='chat_schema_version';""")
        before = self.sql("SELECT id, project, root, created_at, updated_at FROM chat_threads ORDER BY id")
        messages = self.sql("SELECT * FROM chat_messages ORDER BY id")
        r = subprocess.run(["java", "-jar", str(CHAT_JAR), "--migrate"], env=self.env, capture_output=True, text=True, timeout=60)
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertEqual(self.sql("SELECT id, project, root, created_at, updated_at FROM chat_threads ORDER BY id"), before)
        self.assertEqual({t for (t,) in self.sql("SELECT topic FROM chat_threads")}, {""})
        self.assertEqual(self.sql("SELECT * FROM chat_messages ORDER BY id"), messages)
        self.chat("@claude din nou")   # the same thread goes on
        self.assertEqual(self.sql("SELECT count(*), max(thread_id) FROM chat_messages"), [(4, before[0][0])])
        self.chat("@claude alt fir", cmd=["java", "-jar", str(CHAT_JAR), "--thread", "cache"])
        self.assertEqual(self.sql("SELECT count(*) FROM chat_threads"), [(3,)])

    # BUG-1435: two AIBRAIN processes (desktop and terminal) in one folder.
    def together(self, *runs):
        """Each run (folder, message, knobs) in a process of its own, all at once; the CLI's turns by agent."""
        ps = []
        for cwd, message, knobs in runs:
            p = subprocess.Popen(["java", "-jar", str(CHAT_JAR)], cwd=cwd, env=dict(self.env, AIBRAIN_AUTO_INDEX="off", **knobs), text=True,
                                 stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
            p.stdin.write(message + "\n")
            p.stdin.close()
            ps.append(p)
        for p in ps:
            self.assertEqual(p.wait(90), 0, p.stderr.read())
            p.stdout.close()
            p.stderr.close()
        return {a: [c for c in self.calls() if c["agent"] == a] for a in ("claude", "codex")}

    def unfinished(self, agent, delay):
        self.env["MOCK_LOT"] = '{"kind":"STANDARD","risk":"MEDIUM","unfinished":true,"why":"x"}'
        up = agent.upper()
        return {f"MOCK_SAY_{up}": 'Încă nu.\\nAIBRAIN-STATUS: {"status":"PARTIAL","remaining":"testele"}||Gata.\\nAIBRAIN-STATUS: {"status":"COMPLETED"}',
                f"MOCK_DELAY_{up}": str(delay)}

    @staticmethod
    def overlap(a, b):
        return min(a["end"], b["end"]) - max(a["start"], b["start"])

    def test_two_processes_never_go_on_by_themselves_together(self):
        self.chat("/router adaptive", "/check true")
        link = self.tmp / "link"
        link.symlink_to(self.proj)
        by = self.together((self.proj, "@claude repară parserul", self.unfinished("claude", 1)),
                           (link, "@codex repară exportul", self.unfinished("codex", 1)))
        self.assertEqual([len(c) for c in by.values()], [2, 2])
        first, second = [c[0] for c in by.values()], [c[1] for c in by.values()]
        self.assertGreater(self.overlap(*first), 0)     # what the user asked for runs together, as before
        self.assertTrue(all("it approves nothing" in c["stdin"] for c in second))
        self.assertLessEqual(self.overlap(*second), 0)
        for auto in second:                              # nor beside the turn a user asked for in the other process
            for asked in first:
                self.assertLessEqual(self.overlap(auto, asked), 0)

    def left_working(self, dead, other):
        """Only the JVM of {dead}'s turn dies; its agent goes on until told to end."""
        state, slow = Path(self.env["MOCK_STATE"]), self.tmp / "slow.py"
        slow.write_text(MOCK.read_text().replace("started = time.time()", f"""started = time.time()
if agent == '{dead}' and 'it approves nothing' in prompt:
    state = Path(os.environ['MOCK_STATE'])
    (state / 'working').write_text(str(os.getpid()))
    while not (state / 'end').exists():
        time.sleep(.02)
    (state / 'ended').write_text(str(time.time()))
""", 1))
        cli = Path(self.env[f"AIBRAIN_CHAT_{dead.upper()}_BIN"])
        cli.write_text(cli.read_text().replace(str(MOCK), str(slow)))

        def until(what, true):
            for _ in range(2400):
                if true():
                    return
                time.sleep(.025)
            self.fail(what)

        def start(agent, message):
            p = subprocess.Popen(["java", "-jar", str(CHAT_JAR)], cwd=self.proj, stdin=subprocess.PIPE, stdout=subprocess.DEVNULL,
                                 stderr=subprocess.DEVNULL, env=dict(self.env, AIBRAIN_AUTO_INDEX="off", **self.unfinished(agent, 0)))
            p.stdin.write(f"@{agent} {message}\n".encode())
            p.stdin.close()
            return p
        self.chat("/router adaptive", "/check true")
        first = start(dead, "repară parserul")
        try:
            until("the agent goes on by itself", lambda: (state / "working").exists() and (state / "working").stat().st_size)
            first.kill()
            first.wait()
            second = start(other, "repară exportul")
            asked = lambda: [c for c in self.calls() if c["agent"] == other]
            until("the user's own message goes", asked)
            time.sleep(2)
            os.kill(int((state / "working").read_text()), 0)      # still at work
            waited = len(asked())
        finally:
            (state / "end").touch()
        self.assertEqual(second.wait(90), 0)
        self.assertEqual(waited, 1)
        self.assertEqual(len(asked()), 2)
        self.assertIn("it approves nothing", asked()[1]["stdin"])
        self.assertGreaterEqual(asked()[1]["start"], float((state / "ended").read_text()))

    def test_claude_left_working_by_a_killed_process_keeps_the_folder(self):
        self.left_working("claude", "codex")

    def test_codex_left_working_by_a_killed_process_keeps_the_folder(self):
        self.left_working("codex", "claude")

    def test_other_folders_go_on_at_the_same_time(self):
        other = (self.tmp / "Altul").resolve()
        (other / ".git").mkdir(parents=True)
        for cwd in (self.proj, other):
            self.chat("/router adaptive", "/check true", cwd=cwd)
        by = self.together((self.proj, "@claude repară parserul", self.unfinished("claude", 3)), (other, "@codex repară exportul", self.unfinished("codex", 3)))
        self.assertGreater(self.overlap(by["claude"][1], by["codex"][1]), 0)

    def test_migration_is_repeatable(self):
        for _ in range(2):
            r = subprocess.run(["java", "-jar", str(CHAT_JAR), "--migrate"], env=self.env,
                               capture_output=True, text=True, timeout=60)
            self.assertEqual(r.returncode, 0, r.stderr)
            self.assertIn("chat schema v14 ok", r.stdout)
        tables = {r[0] for r in self.sql("SELECT name FROM sqlite_master WHERE type='table'")}
        self.assertTrue({"chat_threads", "chat_messages", "chat_agent_state", "chat_agent_usage", "chat_steps", "chat_changes", "chat_running", "chat_routes", "chat_turn_metrics", "chat_task_events", "sessions", "messages"} <= tables)
        self.assertEqual(self.sql("SELECT value FROM meta WHERE key='chat_schema_version'"), [("14",)])


if __name__ == "__main__":
    unittest.main(verbosity=2)
