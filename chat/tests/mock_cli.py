#!/usr/bin/env python3
"""Simulated `claude` and `codex` CLIs for the chat tests.

Usage: mock_cli.py claude|codex <the real CLI's arguments>

It speaks the same structured output as the real CLIs (Claude: one JSON result;
Codex: JSONL events plus -o FILE), keeps sessions in $MOCK_STATE, rejects unknown
resumed ids with the real error text, writes native transcripts under $HOME in the
format AIBRAIN's ingest reads, and logs every call to $MOCK_LOG.
Knobs: MOCK_FAIL_<AGENT>=1 fails the turn, MOCK_DELAY_<AGENT>=seconds delays it,
MOCK_EMPTY_<AGENT>=1 ends the turn normally with an empty answer, MOCK_SILENT_<AGENT>=1 leaves its
answer out of the session file (written late, or never), MOCK_TOTALS=1 makes Claude's modelUsage the running
totals of the session by the model that really ran, as Claude Code reports them (else a fixed one), MOCK_LOOK_<AGENT>="command => output"
makes the turn run one more command, "||" between the turns as for MOCK_SAY_, MOCK_WRITE_<AGENT>="path => content" write a file,
MOCK_RATES_<AGENT>=JSON the plan limits it reports ("late:" before it, for Codex: in an event of its own after the tokens), MOCK_EDIT_<AGENT>=path
appends a line to that project file midway, MOCK_STEPS_<AGENT>=N streams N extra tool steps
(Claude). While it "works" it streams
tool events as the real CLIs do (Claude: tool_use/thinking blocks; Codex: command, reasoning and
file_change items), half of them at the start and half midway through the delay.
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
    m = re.search(r"New message #\d+ from (?:user|AIBRAIN[^\n]*?) to [^\n]*:\n(.*)\Z", prompt, re.S)
    return m.group(1).strip() if m else prompt.strip()


def reply_text():
    if os.environ.get(f"MOCK_EMPTY_{agent.upper()}") == "1":
        return ""
    msg = new_message()
    # MOCK_SAY_<AGENT>: the answers of the next turns, "||" between them; the last one repeats.
    said = os.environ.get(f"MOCK_SAY_{agent.upper()}")
    if said:
        answers, count = said.split("||"), state / ("said-" + re.sub(r"\W", "-", cwd)[-80:])
        n = int(count.read_text()) if count.exists() else 0
        count.write_text(str(n + 1))
        return answers[min(n, len(answers) - 1)].replace("\\n", "\n")
    text = f"{agent} răspunde la: {msg}"
    if "propune" in msg:
        text += "\nSOLUȚIA-ALFA: folosește un cache LRU cu 128 de intrări."
    return text


delay = float(os.environ.get(f"MOCK_DELAY_{agent.upper()}", "0"))
fail = os.environ.get(f"MOCK_FAIL_{agent.upper()}") == "1"
silent = os.environ.get(f"MOCK_SILENT_{agent.upper()}") == "1"

def edit():
    """MOCK_EDIT_<AGENT>=relative/path: the turn appends a line to that file (created if missing)."""
    rel = os.environ.get(f"MOCK_EDIT_{agent.upper()}")
    if rel:
        target = Path(cwd) / rel
        target.parent.mkdir(parents=True, exist_ok=True)
        with open(target, "a", encoding="utf-8") as f:
            f.write(f"{agent}: {new_message()}\n")


def emit(obj):
    print(json.dumps(obj, ensure_ascii=False), flush=True)

def turn_of(knob):
    """The knob's part for this turn of the folder, split at " => "; the last one repeats."""
    v = os.environ.get(f"{knob}_{agent.upper()}")
    if not v:
        return None
    parts, count = v.split("||"), state / (knob + "-" + re.sub(r"\W", "-", cwd)[-80:])
    n = int(count.read_text()) if count.exists() else 0
    count.write_text(str(n + 1))
    p = parts[min(n, len(parts) - 1)].replace("\\n", "\n").split(" => ")
    return p if len(p) == 2 else None


def look():
    w = turn_of("MOCK_WRITE")
    if w:
        (Path(cwd) / w[0]).write_text(w[1], encoding="utf-8")
    p = turn_of("MOCK_LOOK")
    if not p:
        return
    if agent == "claude":
        emit({"type": "assistant", "parent_tool_use_id": None, "message": {"role": "assistant", "content": [
            {"type": "tool_use", "id": "look", "name": "Bash", "input": {"command": p[0]}}]}})
        emit({"type": "user", "parent_tool_use_id": None, "message": {"role": "user", "content": [
            {"type": "tool_result", "tool_use_id": "look", "content": [{"type": "text", "text": p[1]}]}]}})
    else:
        item = {"id": "item_look", "type": "command_execution", "command": f"bash -lc '{p[0]}'"}
        emit({"type": "item.started", "item": dict(item, status="in_progress")})
        emit({"type": "item.completed", "item": dict(item, status="completed", exit_code=0, aggregated_output=p[1])})


if agent == "codex" and "mcp" in args:
    # `codex [flags] mcp list --json`: the servers left after the -c overrides.
    off = {a.split(".")[1] for a in args if a.startswith("mcp_servers.")}
    names = [n for n in os.environ.get("MOCK_MCP", "devtrack atlassian").split() if n not in off]
    print(json.dumps([{"name": n, "enabled": True} for n in names]))
    sys.exit(0)

if prompt.startswith("You sort one chat message for a model router."):
    # The router reading a message: logged apart, so the turns' calls stay as they are.
    # MOCK_LOT: its answer; without it the call fails and the router keeps the user's model.
    agent = "router"
    time.sleep(float(os.environ.get("MOCK_DELAY_ROUTER", "0")))
    log(result="lot")
    lot = os.environ.get("MOCK_LOT")
    if not lot:
        sys.exit(1)
    emit({"type": "result", "result": lot} if sys.argv[1] == "claude"
         else {"type": "item.completed", "item": {"type": "agent_message", "text": lot}})
    sys.exit(0)

if prompt.startswith("You split one conversation into topics"):
    # The memory's indexer: logged apart. MOCK_TOPICS: its answer ("fail" = the call fails); without it, a topic
    # per user message of the window, so a test sees where each window starts and ends.
    agent = "topics"
    time.sleep(float(os.environ.get("MOCK_DELAY_TOPICS", "0")))
    log(result="topics")
    said = os.environ.get("MOCK_TOPICS")
    if said == "fail":
        sys.exit(1)
    if not said:
        import re
        seqs = re.findall(r"^\[(\d+)\] ", prompt, re.M)
        said = json.dumps([{"topic": f"T{n}", "summary": f"S{n}", "start_seq": int(n)} for n in seqs])
    emit({"type": "item.completed", "item": {"type": "agent_message", "text": said}})
    sys.exit(0)

if prompt.startswith("You keep the journal of a work thread"):
    # The thread's journal, kept in the background: logged apart too. MOCK_JOURNAL: its answer; "fail" = the call fails.
    agent = "journal"
    time.sleep(float(os.environ.get("MOCK_DELAY_JOURNAL", "0")))
    log(result="journal")
    lines = os.environ.get("MOCK_JOURNAL", '{"close":[],"add":[]}')
    if lines == "fail":
        sys.exit(1)
    emit({"type": "result", "result": lines} if sys.argv[1] == "claude"
         else {"type": "item.completed", "item": {"type": "agent_message", "text": lines}})
    sys.exit(0)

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
    emit({"type": "system", "subtype": "init", "session_id": sid,
          "mcp_servers": [{"name": n} for n in os.environ.get("MOCK_INIT_MCP", "").split()]})
    emit({"type": "assistant", "session_id": sid, "parent_tool_use_id": None, "message": {"role": "assistant", "content": [
        {"type": "thinking", "thinking": "Citesc întâi README-ul proiectului."},
        {"type": "tool_use", "id": "t1", "name": "Read", "input": {"file_path": os.path.join(cwd, "README.md")}}]}})
    for i in range(int(os.environ.get(f"MOCK_STEPS_{agent.upper()}", "0"))):
        emit({"type": "assistant", "session_id": sid, "parent_tool_use_id": None, "message": {"role": "assistant", "content": [
            {"type": "tool_use", "id": f"x{i}", "name": "Read", "input": {"file_path": f"/extra/{i}.txt"}}]}})
    time.sleep(delay / 2)
    edit()
    look()
    emit({"type": "assistant", "session_id": sid, "parent_tool_use_id": None, "message": {"role": "assistant", "content": [
        {"type": "tool_use", "id": "t2", "name": "Bash", "input": {"command": "mvn -q test", "description": "teste"}}]}})
    emit({"type": "assistant", "session_id": sid, "parent_tool_use_id": "t9", "message": {"role": "assistant", "content": [
        {"type": "tool_use", "id": "t3", "name": "Read", "input": {"file_path": "/subagent/only.txt"}}]}})
    time.sleep(delay / 2)
    if fail:
        print(json.dumps({"type": "result", "subtype": "error_during_execution", "is_error": True,
                          "result": "simulated Claude failure", "session_id": sid}))
        log(session=sid, result="fail")
        sys.exit(1)
    text = reply_text()
    project = home / ".claude/projects" / cwd.replace("/", "-").replace(".", "-")
    project.mkdir(parents=True, exist_ok=True)
    with open(os.devnull if silent else project / f"{sid}.jsonl", "a", encoding="utf-8") as f:
        f.write(json.dumps({"type": "user", "timestamp": ts, "message": {"role": "user", "content": prompt}}) + "\n")
        # The model and effort of the session, on every answer line, as Claude Code writes them; MOCK_RAN_CLAUDE="model effort" as for Codex.
        kept = state / (sid + ".ran")
        was = kept.read_text().split() if resume and kept.exists() else ["claude-mock-5", "medium"]
        ids = {"haiku": "claude-haiku-5-5", "sonnet": "claude-sonnet-5-5", "opus": "claude-opus-5-5", "fable": "claude-fable-5-2"}
        ran = [ids.get(args[args.index("--model") + 1], args[args.index("--model") + 1]) if "--model" in args else was[0],
               args[args.index("--effort") + 1] if "--effort" in args else was[1]]
        ran = os.environ.get("MOCK_RAN_CLAUDE", " ".join(ran)).split()
        kept.write_text(" ".join(ran))
        f.write(json.dumps({"type": "assistant", "timestamp": ts, "effort": ran[1],
                            "message": {"role": "assistant", "model": ran[0], "content": [{"type": "text", "text": text}]}}) + "\n")
    # Usage as Claude Code reports it: the context grows with each resumed turn.
    turns = (state / sid).read_text().count("x") + 1
    (state / sid).write_text("x" * turns)
    ctx_in = 9000 * turns + len(prompt)
    usage = {"input_tokens": 3, "cache_read_input_tokens": ctx_in - 3, "cache_creation_input_tokens": 0,
             "output_tokens": 40, "iterations": [{"input_tokens": 3, "cache_read_input_tokens": ctx_in - 3,
                                                  "cache_creation_input_tokens": 0, "output_tokens": 40}]}
    model_usage = {"claude-haiku-mock": {"outputTokens": 5, "contextWindow": 200000, "costUSD": 0.001},
                   "claude-mock-5": {"outputTokens": 40, "contextWindow": 1000000, "costUSD": 0.05}}
    if os.environ.get("MOCK_TOTALS") == "1":
        kept_usage = state / (sid + ".usage")
        model_usage = json.loads(kept_usage.read_text()) if kept_usage.exists() else {}
        for m, i, r, o in ((ran[0], 3, ctx_in - 3, 40), ("claude-haiku-5-5", 10, 0, 5)):
            u = model_usage.setdefault(m, {"inputTokens": 0, "cacheReadInputTokens": 0, "cacheCreationInputTokens": 0, "outputTokens": 0,
                                           "contextWindow": 1000000 if "opus" in m else 200000})
            u["inputTokens"] += i
            u["cacheReadInputTokens"] += r
            u["outputTokens"] += o
        kept_usage.write_text(json.dumps(model_usage))
        emit({"type": "assistant", "session_id": sid, "parent_tool_use_id": None, "message": {"role": "assistant", "model": ran[0], "content": []}})
    # Plan mode: as Claude Code does, the plan goes in an ExitPlanMode call; the final text only says so.
    if "--permission-mode" in args and args[args.index("--permission-mode") + 1] == "plan":
        print(json.dumps({"type": "assistant", "session_id": sid, "message": {"role": "assistant", "content": [
            {"type": "tool_use", "id": "p1", "name": "ExitPlanMode", "input": {"plan": "PLANUL: 1. citesc 2. schimb"}}]}}))
        text = "Planul e gata pentru aprobare."
    # stream-json --verbose, as Claude Code writes it: the final message, the plan limits, the result.
    print(json.dumps({"type": "assistant", "session_id": sid,
                      "message": {"role": "assistant", "content": [{"type": "text", "text": text}]}}))
    print(json.dumps({"type": "rate_limit_event", "session_id": sid, "rate_limit_info": json.loads(os.environ.get("MOCK_RATES_CLAUDE") or json.dumps({
        "status": "allowed", "rateLimitType": "five_hour", "resetsAt": 1796840400,
        "unifiedWindows": {"five_hour": {"utilization": 0.42, "resetsAt": 1796840400, "status": "allowed"},
                           "seven_day": {"utilization": 0.23, "resetsAt": 1797022800, "status": "allowed"}}}))}))
    print(json.dumps({"type": "result", "subtype": "success", "is_error": False, "result": text, "session_id": sid,
                      "usage": usage, "modelUsage": model_usage, "total_cost_usd": round(0.051 * turns, 3)}))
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
    # The model as the real Codex picks it: -m, else on resume the model of the session's last turn, else the configured one.
    kept = state / (sid + ".model")
    model = args[args.index("-m") + 1] if "-m" in args else kept.read_text() if resume and kept.exists() else "gpt-mock"
    # As Codex does with the effort too; MOCK_RAN_CODEX="model effort": what runs whatever was asked.
    e = next((a.split('"')[1] for a in args if a.startswith("model_reasoning_effort=")), None)
    effort_kept = state / (sid + ".effort")
    effort = e or (effort_kept.read_text() if resume and effort_kept.exists() else "")
    if os.environ.get("MOCK_RAN_CODEX"):
        model, effort = os.environ["MOCK_RAN_CODEX"].split()
    kept.write_text(model)
    effort_kept.write_text(effort)
    print(json.dumps({"type": "thread.started", "thread_id": sid}), flush=True)
    print(json.dumps({"type": "turn.started"}), flush=True)
    emit({"type": "item.completed", "item": {"id": "item_r", "type": "reasoning", "text": "**Verific structura proiectului**\n\nDetalii."}})
    emit({"type": "item.started", "item": {"id": "item_c", "type": "command_execution", "command": "bash -lc 'rg -n cache src'",
                                          "status": "in_progress"}})
    time.sleep(delay / 2)
    edit()
    look()
    emit({"type": "item.completed", "item": {"id": "item_c", "type": "command_execution", "command": "bash -lc 'rg -n cache src'",
                                            "exit_code": 0, "status": "completed"}})
    emit({"type": "item.completed", "item": {"id": "item_f", "type": "file_change", "status": "completed",
                                            "changes": [{"path": os.path.join(cwd, "src/Cache.java"), "kind": "update"}]}})
    time.sleep(delay / 2)
    if fail:
        print(json.dumps({"type": "turn.failed", "error": {"message": "simulated Codex failure"}}))
        log(session=sid, result="fail")
        sys.exit(1)
    text = reply_text()
    sessions = home / ".codex/sessions"
    sessions.mkdir(parents=True, exist_ok=True)
    rollout = sessions / f"rollout-{sid}.jsonl"
    with open(os.devnull if silent else rollout, "a", encoding="utf-8") as f:
        if not resume:
            f.write(json.dumps({"type": "session_meta", "timestamp": ts, "payload": {"id": sid, "cwd": cwd}}) + "\n")
        f.write(json.dumps({"type": "response_item", "timestamp": ts, "payload": {
            "type": "message", "role": "user", "content": [{"type": "input_text", "text": prompt}]}}) + "\n")
        f.write(json.dumps({"type": "response_item", "timestamp": ts, "payload": {
            "type": "message", "role": "assistant", "phase": "final_answer",
            "content": [{"type": "output_text", "text": text}]}}) + "\n")
        rates = os.environ.get("MOCK_RATES_CODEX") or json.dumps({"primary": {"used_percent": 12.0, "window_minutes": 300, "resets_at": 1796843043},
            "secondary": {"used_percent": 80.0, "window_minutes": 10080, "resets_at": 1796910084}, "plan_type": "plus"})
        # Usage as Codex writes it: model in turn_context, tokens and plan limits in token_count.
        turns = (state / sid).read_text().count("x") + 1
        (state / sid).write_text("x" * turns)
        f.write(json.dumps({"type": "turn_context", "payload": {"model": model, "cwd": cwd, **({"effort": effort} if effort else {})}}) + "\n")
        f.write(json.dumps({"type": "event_msg", "payload": {"type": "token_count", "info": {
            "total_token_usage": {"input_tokens": 30000 * turns, "output_tokens": 300 * turns},
            "last_token_usage": {"input_tokens": 20000 + 10000 * turns, "output_tokens": 300},
            "model_context_window": 400000},
            "rate_limits": None if rates.startswith("late:") else json.loads(rates)}}) + "\n")
        if rates.startswith("late:"):
            f.write(json.dumps({"type": "event_msg", "payload": {"type": "token_count", "info": None, "rate_limits": json.loads(rates[5:])}}) + "\n")
    print(json.dumps({"type": "item.completed", "item": {"id": "item_0", "type": "agent_message", "text": text}}))
    print(json.dumps({"type": "turn.completed", "usage": {}}))
    Path(out_file).write_text(text, encoding="utf-8")
    log(session=sid, result="ok")
