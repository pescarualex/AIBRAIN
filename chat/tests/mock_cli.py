#!/usr/bin/env python3
"""Simulated `claude` and `codex` CLIs for the chat tests.

Usage: mock_cli.py claude|codex <the real CLI's arguments>

It speaks the same structured output as the real CLIs (Claude: one JSON result;
Codex: JSONL events plus -o FILE), keeps sessions in $MOCK_STATE, rejects unknown
resumed ids with the real error text, writes native transcripts under $HOME in the
format AIBRAIN's ingest reads, and logs every call to $MOCK_LOG.
Knobs: MOCK_FAIL_<AGENT>=1 fails the turn, MOCK_DELAY_<AGENT>=seconds delays it.
"""
import json
import os
import re
import sys
import time
import uuid
from pathlib import Path

agent = sys.argv[1]
args = sys.argv[2:]
prompt = sys.stdin.read()
cwd = os.getcwd()
started = time.time()
state = Path(os.environ["MOCK_STATE"]) / agent
state.mkdir(parents=True, exist_ok=True)
home = Path(os.environ["HOME"])
ts = "2026-12-01T10:00:00Z"


def log(**extra):
    with open(os.environ["MOCK_LOG"], "a", encoding="utf-8") as f:
        f.write(json.dumps(dict(agent=agent, argv=args, stdin=prompt, cwd=cwd, start=started,
                                end=time.time(), **extra), ensure_ascii=False) + "\n")


def new_message():
    m = re.search(r"New message #\d+ from user to [^\n]*:\n(.*)\Z", prompt, re.S)
    return m.group(1).strip() if m else prompt.strip()


def reply_text():
    msg = new_message()
    text = f"{agent} răspunde la: {msg}"
    if "propune" in msg:
        text += "\nSOLUȚIA-ALFA: folosește un cache LRU cu 128 de intrări."
    return text


time.sleep(float(os.environ.get(f"MOCK_DELAY_{agent.upper()}", "0")))
fail = os.environ.get(f"MOCK_FAIL_{agent.upper()}") == "1"

if agent == "claude":
    sid = None
    resume = "--resume" in args
    if "--session-id" in args:
        sid = args[args.index("--session-id") + 1]
    if resume:
        sid = args[args.index("--resume") + 1]
        if not (state / sid).exists():
            print(f"No conversation found with session ID: {sid}")
            log(session=sid, result="missing")
            sys.exit(1)
    (state / sid).touch()
    if fail:
        print(json.dumps({"type": "result", "subtype": "error_during_execution", "is_error": True,
                          "result": "simulated Claude failure", "session_id": sid}))
        log(session=sid, result="fail")
        sys.exit(1)
    text = reply_text()
    project = home / ".claude/projects" / cwd.replace("/", "-").replace(".", "-")
    project.mkdir(parents=True, exist_ok=True)
    with open(project / f"{sid}.jsonl", "a", encoding="utf-8") as f:
        f.write(json.dumps({"type": "user", "timestamp": ts, "message": {"role": "user", "content": prompt}}) + "\n")
        f.write(json.dumps({"type": "assistant", "timestamp": ts,
                            "message": {"role": "assistant", "content": [{"type": "text", "text": text}]}}) + "\n")
    print(json.dumps({"type": "result", "subtype": "success", "is_error": False, "result": text, "session_id": sid}))
    log(session=sid, result="ok")
else:
    assert args[0] == "exec", args
    rest = args[1:]
    resume = rest and rest[0] == "resume"
    out_file = rest[rest.index("-o") + 1]
    if resume:
        sid = rest[-2]
        if not (state / sid).exists():
            print(f"Error: thread/resume: thread/resume failed: no rollout found for thread id {sid} (code -32600)",
                  file=sys.stderr)
            log(session=sid, result="missing")
            sys.exit(1)
    else:
        sid = str(uuid.uuid4())
    (state / sid).touch()
    print(json.dumps({"type": "thread.started", "thread_id": sid}), flush=True)
    print(json.dumps({"type": "turn.started"}), flush=True)
    if fail:
        print(json.dumps({"type": "turn.failed", "error": {"message": "simulated Codex failure"}}))
        log(session=sid, result="fail")
        sys.exit(1)
    text = reply_text()
    sessions = home / ".codex/sessions"
    sessions.mkdir(parents=True, exist_ok=True)
    rollout = sessions / f"rollout-{sid}.jsonl"
    with open(rollout, "a", encoding="utf-8") as f:
        if not resume:
            f.write(json.dumps({"type": "session_meta", "timestamp": ts, "payload": {"id": sid, "cwd": cwd}}) + "\n")
        f.write(json.dumps({"type": "response_item", "timestamp": ts, "payload": {
            "type": "message", "role": "user", "content": [{"type": "input_text", "text": prompt}]}}) + "\n")
        f.write(json.dumps({"type": "response_item", "timestamp": ts, "payload": {
            "type": "message", "role": "assistant", "phase": "final_answer",
            "content": [{"type": "output_text", "text": text}]}}) + "\n")
    print(json.dumps({"type": "item.completed", "item": {"id": "item_0", "type": "agent_message", "text": text}}))
    print(json.dumps({"type": "turn.completed", "usage": {}}))
    Path(out_file).write_text(text, encoding="utf-8")
    log(session=sid, result="ok")
