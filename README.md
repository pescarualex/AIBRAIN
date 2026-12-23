# AIBRAIN

Local-first persistent memory for [Claude Code](https://claude.com/claude-code).

AIBRAIN remembers your previous Claude Code sessions and brings the most recent topics
back into context automatically when a new session starts — so the assistant knows what
you were working on, without you re-explaining. Everything stays on your machine.

## How it works

The `claude-memory` plugin bundles:

- a **SessionStart hook** that recalls your recent topics into context;
- a **`memory` skill** that lets the assistant search and index your history;
- a **`/memory-index`** command to index new sessions and segment them into topics.

Under the hood a small Java core (`memory.jar`) indexes the Claude Code transcripts in
`~/.claude/projects/` into a local SQLite database with full-text search (FTS5).

## Install

```
/plugin marketplace add <this-repo-url>
/plugin install claude-memory@aibrain
```

The plugin requires a Java 17+ runtime on your `PATH`. The core can also import local
Codex transcripts from `~/.codex/sessions/`; these are labeled `codex` and share the
same database. Only user messages and final assistant answers are imported. Subagent
sessions, internal instructions, reasoning and tool outputs are excluded.

## Layout

```
AIBRAIN/
├── .claude-plugin/marketplace.json   # marketplace that lists the plugin
├── claude-memory/                    # the plugin
│   ├── .claude-plugin/plugin.json
│   ├── hooks/hooks.json              # SessionStart -> recall
│   ├── skills/memory/SKILL.md
│   ├── commands/memory-index.md
│   └── bin/memory.jar                # built core (produced by the Maven build)
├── core/                             # Java source for memory.jar
│   ├── pom.xml
│   └── src/main/java/com/aibrain/memory/
├── chat/                             # terminal chat: user + Claude Code + Codex
│   ├── pom.xml
│   ├── aibrain-chat                  # launcher script
│   ├── src/main/java/com/aibrain/chat/
│   └── tests/                        # mock CLIs + integration tests
└── desktop/                          # JavaFX app to browse/search the same DB
    ├── pom.xml
    ├── package.sh                    # builds a native, double-clickable bundle
    └── src/main/java/com/aibrain/desktop/
```

## Build the core

```
cd core && mvn -q package
```

This produces `claude-memory/bin/memory.jar`.

## Desktop app

A JavaFX desktop app reads the **same** `~/.aibrain/memory.db` so you can browse and
search your memory in a window: a stats bar, full-text and local semantic search,
filters, structured memories and recent topics. Search results open at the matching
message; long conversations are loaded one page at a time. Use Refresh after a new
indexing run. The desktop and CLI use the same full-text search implementation.

Semantic search uses the local Ollama model selected by `AIBRAIN_EMBED_MODEL`, or
`bge-m3` by default, and only returns previously indexed, current topics. If Ollama
is unavailable, the desktop reports the error and ordinary search remains available.
The desktop opens the database read-only. Source references for structured memories and
links are checked before being shown as verified.

**The memory indexes itself.** The app and the phone's service (`MemoryIndexer`) import the new
sessions of Claude Code, Codex and the chat once an hour while no agent works, have the small model
(`gpt-6-luna`, on Codex's quota) split them into topics, and make their vectors with local Ollama
when at least 8 GB are free (`AIBRAIN_INDEX_MIN_FREE_GB`). Topics are redone only from where a session
changed; a long one goes to the model in windows of about 6k tokens. Tool calls and results in the
transcripts are left out of what the model reads. The **Memorie AIBRAIN** card, first in the Consum
panel (desktop and phone), shows the state and figures and has **Indexează acum**. A lock on
`~/.aibrain/index.lock` lets one process run it at a time; `AIBRAIN_AUTO_INDEX=off` turns the hourly
run off. The database waits up to 10 s for another writer instead of failing, and the import commits
each session on its own, so the chat never waits long for the file.

The **Chat** tab is the same project chat as `dual-cli` (same threads, same `ChatEngine`), in a
window: pick a recent project (the picker has a search field: type, then the arrows and Enter, or one
click) or open another one; what is typed and not sent stays with its thread when another is shown and start each message with `@claude`,
`@codex` or `@both`, as in the terminal. Tab completes a started name, switches the recipient of a
written message, or adds `@claude` to a message without one; a tag under the box shows who will
get it. The box shows 3 lines and grows with the text up to 6. Enter sends and Shift+Enter adds a
line; while agents work, a Stop button appears next to it: it stops this thread's agents only, the
other projects keep working. Another project can be opened while agents work; their answers wait in
their thread, and a desktop notification (project, agent, the answer's beginning; **Deschide** goes
there) says when an agent finishes in a thread that is not on screen. An agent that is free can get a message while the other still works (answer
Codex while Claude is busy on an `@both`); a message to an agent still working is refused with the
reason and stays in the box. Answers stay in order, "working" placeholders at the bottom.
The **Consum** panel on the left shows, per agent, the model, how full its session's context is
(from the CLI's own figures: Claude's `stream-json` result and `rate_limit_event`, Codex's session
file), the session's turns and tokens (Claude also reports a list-price cost) and the plan limits of
both (5-hour and weekly, with reset times). The same
figures are in `/status` in the terminal. Answers
render as Markdown (tables, code blocks with a copy button) in a WebView; raw HTML in answers is
escaped and links open in the browser. Every 1.5 seconds the tab picks up messages stored from
elsewhere (the phone, the terminal), each shown once. While an agent works, its "working" line
shows its last steps, read from the CLI's own event stream (Claude's `stream-json` tool_use and
thinking blocks, Codex's `exec --json` items): files read or edited, commands run, and what the
agent writes or thinks meanwhile, whole (wrapped, up to 4000 characters).
They are kept with the answer (`chat_steps`), folded as "N pași". Every answer sits under its
question; the two answers to an `@both` stand side by side on a wide window (stacked on a phone).
The page logic for this is shared with the web chat (`web/thread.js`). The **Telefon** toggle runs the web chat
(below) without a terminal: HTTPS behind `tailscale serve` when that forwards to
port 8765, else HTTP on the Tailscale interface, never another network. In the installed app it runs
as the systemd user service `aibrain-phone` (the app's launcher with `--phone-service`, unit in
`~/.config/systemd/user`), in a process of its own: turns started from the phone go on when the window
closes or the desktop session ends, and it asks for `loginctl enable-linger` so it also outlives a
logout. Run from the build, it runs inside the app as before. It shows the QR code to
scan (**Cod QR** shows it again) and turns itself on at the next launch if it was on; turning it off
stops the service. Turns started
from the phone show their "working" placeholders in the tab too. "Sesiune nouă" is `/new`. The tab opens the database for
writing (the Memory tab stays read-only) and finds `claude`/`codex` also outside the menu's PATH
(nvm, `~/.local/bin`); `AIBRAIN_CHAT_CLAUDE_BIN` / `AIBRAIN_CHAT_CODEX_BIN` override them.

```
cd desktop && mvn -q javafx:run        # run it during development
```

To ship it as a native, double-clickable application with its **own bundled Java
runtime** (the user does not need Java installed):

```
cd desktop && ./package.sh
```

`jpackage` builds a package for the OS it runs on — `.rpm`/`.deb` on Linux, `.dmg`
on macOS, `.exe` on Windows — into `desktop/target/dist/`.

## Terminal chat (Claude Code + Codex)

A line-based chat in which you choose which agent answers each message. There is one
thread per project (the enclosing git repository), stored in the same database, so you can
close the terminal and continue later.

Install the `dual-cli` command for the current user, then run it from any project:

```
~/Documents/dev/AIBRAIN/chat/install.sh --build   # mvn package + symlink ~/.local/bin/dual-cli
cd ~/Documents/dev/simboNotes && dual-cli         # project = git repo of the current directory
dual-cli --project ~/Documents/dev/simboNotes     # or open a project explicitly from anywhere
```

`install.sh` links `~/.local/bin/dual-cli` to `chat/aibrain-chat` in the repository's **main
checkout**, also when it is run from a worktree, so the command keeps using that checkout's build
(`chat/target/aibrain-chat.jar`) after merges and rebuilds. Options: `--bin-dir`, `--checkout`, `--name`.

In a terminal, Claude's answer headers have a dark red background and Codex's a dark blue one, and
errors are bold red. Redirected output is plain text (`AIBRAIN_CHAT_COLOR=always|never`, `NO_COLOR`).
Each answer, including both answers of an `@both` turn, is printed as one whole block.

```
@claude <message>   only Claude Code answers
@codex <message>    only Codex answers
@both <message>     both answer in parallel, from the same history
/new                new CLI sessions for both agents; the thread stays (also: dual-cli --new)
/history [N]  /status  /help  /quit      (a line ending in \ continues on the next line)
```

`/new` posts a "new session" marker and makes Claude and Codex start new CLI sessions on their next
turn. The new session gets the last 10 exchanges (up to 8,000 characters), the older thread messages
that match your message, and the project's AIBRAIN memory (`relevant-context`), so the agent knows
what has been worked on without bringing the whole old session along. After that first turn it
resumes the new session with deltas as usual.

Every message and final answer is posted to the thread, so `@codex verifică soluția lui Claude`
gives Codex Claude's earlier answer even if Codex was not called then.

How it works:

- The installed CLIs run non-interactively in the project directory, with their normal permission
  settings (no permission or sandbox flags): `claude -p --output-format json` with
  `--session-id`/`--resume`, and `codex exec [resume ID] --json -o FILE -`. The prompt goes on stdin.
  The final answer and the session id come from that structured output.
- `chat_agent_state` keeps each agent's session id and `delivered_seq`, the last thread message that
  session has received. A turn sends only the newer messages from the other participants. The position
  advances only after a successful turn. If the CLI rejects the stored id (`No conversation found…` /
  `no rollout found…`), the turn is retried once in a new session. A new session gets at most the last
  30 messages or 16,000 characters. When older messages exist, it also gets matching older thread
  excerpts and a lexical `relevant-context` packet for the project.
- With `@both`, both prompts are built before either agent starts, from the messages before yours. If one
  agent fails, the other's answer is kept, the failure is shown and stored as `status='error'`, and
  that agent's position does not advance. Failures are never sent as history.
- Native transcripts: the CLIs save their sessions in `~/.claude/projects` and `~/.codex/sessions`. These
  include the injected history, and a normal `ingest` would import them. This is reproduced by
  `test_ingest_skips_chat_transcripts` and was also checked on real transcripts. The chat
  therefore adds each session it creates to the existing `import_exclusions`
  (`exclude session <id>`, `codex:<id>` for Codex). For Claude this happens before the CLI starts. For
  Codex it happens as soon as `thread.started` arrives. The chat's own copy of the conversation is in the
  `chat_*` tables, and `ingest` imports that instead (source `aibrain_chat`): one session per stretch
  between `/new` markers (`chat:<thread>:<first seq>`), with the user's messages (`@claude …`) and
  the agents' answers (`[claude] …`, `[codex] …`) once each, without injected history or memory.
  Failed turns are skipped. `exclude session|source|project` works as for the other sources.
- Schema: additive and repeatable (`chat_threads`, `chat_messages`, `chat_agent_state`, one index, and
  `meta.chat_schema_version`). Core tables are not changed. `aibrain-chat --migrate` applies it explicitly.
  The chat module compiles the core sources (as the desktop does with `shared/`) and reaches them
  through `ChatBridge`, so it uses the same `AIBRAIN_DB`, schema and project keys, while `memory.jar` stays
  unchanged.
- Model router, on (`adaptive`) by default in every project; `/router off` (Router → Manual) turns it off in one and
  stays so. `/router shadow` only records which model and effort it would
  pick; `/router adaptive` applies it. You write only what you want done. For each message it works out the
  next piece of work (lot): a clear question by rules, anything else ("continuă") with one short call to a
  small model of the same provider (gpt-6-luna or haiku, low; about 4 s), which sees your last requests, the
  end of the last answer and the DevTrack titles they name. If that fails, your own model runs.
  - Ordinary work (low or medium risk) goes *down* to a cheaper model than the one you configured, when the
    project has tests: `/check`, else found from its files (Gradle, Maven, Cargo, npm, Python); they run after
    each such turn that changed files. Audits of medium risk, unclear failures, design, risky work and large
    assignments (three or more DevTrack items, or a long request in steps) stay on your model.
  - What it decides belongs to the assignment, not to the message. Each agent of a thread has its own
    (`chat_assignments`): the objective, how hard and risky it is, the model you asked for, what is left. "ok, continuă"
    goes on with it and never makes it easier; a question about it changes nothing; another piece of work starts afresh.
    When it cannot tell, it keeps the assignment. It survives a restart and a renewed session.
  - Say the model or the effort in the message, in Romanian or English: "continuă cu Sol High", "use Opus with high
    effort", "reasoning high" (the effort alone), "doar pentru mesajul ăsta", "pentru toată sesiunea", "revino la
    selecția automată", "revino la modelul meu". It holds for the assignment unless you say otherwise, also with the router
    off, and wins over routing and comparisons. A model named in a quote, a log, code or a comparison is not a request. What the
    CLI does not have is refused with the reason; the message is not sent on another model. "Sonnet or Opus" chooses neither:
    what you had chosen stays, and the answer's heading says so. When the router's own state cannot be read, the order still holds.
  - Work goes on by itself when an answer says it is unfinished: at most three times per assignment
    (`/router continuari=N`, `off`) and 1.5m measured tokens (`/router buget=N`). Twice without progress moves it one step
    up, never above your model; a model you asked for is kept and a stronger one only recommended. It stops at your Stop
    or your next message, at a usage limit, when an approval is needed (it says which), after a command that cannot be undone,
    while something the agent started still runs (also when it says it is done), when what it declares contradicts itself, and when how the turn ended is not
    known. What is not said is not a permission: it goes on only when every part of what is left is recognised as
    work in the project's files, or is what you ordered. Anything else ("the last step", "raise the privileges of ...", "run the script") stops
    and is named to you, also when the agent says it needs nothing. Outside those files (install, deploy or publish, push or merge, delete data, migrate, restart
    or work in a VM, send, pay, elevate) it goes on only with what your own message in this assignment ordered, for the same target
    ("instalează aplicația în VM" does not cover the host, a push to one repository does not cover another). A question, a quote,
    a condition or a plan orders nothing, and "nu mai face push" takes it back. The CLI's own permissions stay as they are.
    Progress is a change, a result or something newly read, not another wording. It never starts beside another turn in
    the same folder, also of another AIBRAIN process on this computer (`~/.aibrain/workspaces.lock`),
    and for an agent whose own process was killed, until it ends (`~/.aibrain/workers`,
    each agent written twice, with a check). A record damaged in both copies stops only what would start by itself; the message
    names the file to delete once no agent is left, and a restart of the computer clears it.
  - `/router status` shows, per agent, the assignment and the model asked for, chosen, launched and seen in the session's
    own file by this very turn. A difference is written above the answer; no evidence reads UNVERIFIED.
  - A failed check, or a message such as "nu merge", moves the next turn one step up (at most two).
  - It never goes *above* your model by itself: it proposes it in the answer's heading, and "continuă cu
    astra" uses it for that assignment.
  - Sessions renew themselves, for both agents: every call reads the whole session again (74% of the cost of 9,847
    measured Codex calls). When a session is over 100k tokens and the message starts another piece of work, the
    work goes on in a new one, which starts from the thread's journal. A green line above the answer says so, and
    the journal opens under it. A question, a commit, a correction or work that stopped midway stays in its session
    (a turn stopped before it did anything does not count),
    and so does everything while the journal is behind. Past 200k tokens corrections and risky work renew too, and past 300k
    also with a journal that is behind; the new session is told how many answers are missing. It always gets the assignment:
    objective, model, what is left, checks still to pass.
  - AIBRAIN keeps that journal itself; the agents write nothing. After each turn a small model of the same provider
    (Haiku or Luna) reads only what is new and adds lines: open, how you want the work done, decided, found out, done.
    Old lines are never rewritten, only closed; a rule or decision of yours is closed only when a new version replaces
    it, and a plan in steps keeps one line with the steps left ("rămâne etapa 4: …"). A new session also gets your own requests word for word, `git status`
    and the DevTrack status of open items as they are then, and can look up any message by number. On 26 questions
    about two real threads it answered 22, the note agents used to write 11; on 20 others 15 against 6 or 7.
    A limit that an agent says stopped it, and that nothing measured confirms, is marked so.
  - One new ordinary assignment in four stays on your model, so the cheaper one has something to be compared with. Never one under
    way, one with a model you asked for, or a risky one.
  - A running Codex session changes model only for work, not for a question or a commit (the prompt cache
    would be rebuilt). A Claude session that started on your model keeps it; leaving the router's model
    starts a new one.
  - Routed turns keep your MCP servers and subagents (except a Virtual Lab server: disabled, also when the router fails; if
    the list of servers cannot be read, the turn does not start).
  - `/kpi` shows what an assignment costs, and a completed one with all that was spent on unfinished ones, continuations,
    escalations and model changes; and compares the models on the same kind of work: tokens, minutes, checks, and whether your next
    message was pleased ("super!") or not. `dual-cli --route "text"` shows the word rules offline.
- The **Consum** panel (web and desktop) has a Router card under the usage cards: whether the router is on or off in
  the project, cost per turn, renewed sessions,
  and the cheaper model against yours (cost per lot, checks, your reactions) for the last 30 days. Costs are API
  list prices computed from the measured tokens.
  Under it, the thread's journal: the newest lines of what is open, how you want things done, decided and finished.
- The **Router** button (web and desktop) switches the mode and shows a preview, the task and the indicators;
  the same as `/router …`, `/task`, `/kpi`.
- `/task TASK-12 buget=200k`: once the task's measured tokens (new input, cache writes, output; not cache
  reads) reach it, its messages are not sent until you raise or remove it. Checked before sending, so one
  turn can go past it.
- Telemetry: every turn stores its tokens (as the CLI reports them), model, duration, retries and check
  result in `chat_turn_metrics`, never prompts. `/task TASK-12` links the thread to a DevTrack task (read
  only), `/accept`, `/reject`, `/reopen`, `/human MIN`, `/wait MIN`, `/defect SEVERITY` record what only you
  know, and `/kpi [days]` reports per provider. What was not measured reads "indisponibil", never zero, and a plan percentage the CLI did not give reads "necunoscut";
  the API cost is a list-price estimate, not subscription quota.
- Optional environment: `AIBRAIN_CHAT_CLAUDE_BIN`, `AIBRAIN_CHAT_CODEX_BIN` (other executables, used by the
  tests), `AIBRAIN_CHAT_TIMEOUT_SEC` (per-turn limit; none by default), `AIBRAIN_CHAT_RELEVANT=off`,
  `AIBRAIN_CHAT_ROUTER` (the router mode of projects where none was chosen; the tests turn it off).

Tests (after `mvn package` in `chat/`):

```
python3 chat/tests/test_chat.py           # routing, history, restart, failures, ingest, with mock CLIs
python3 chat/tests/test_real_db_copy.py   # migration x2 on a COPY of ~/.aibrain/memory.db (pre-chat and already migrated)
python3 chat/tests/test_web.py            # web chat: token, live turn, stop, /new, XSS escaping, only known threads
```

### Web chat (phone)

`dual-cli --serve` serves the same threads to a browser, for the phone. The agents, projects and memory
stay on this computer; the phone only sends messages and shows the thread (one page, same look as the
Chat tab, project picker, `@claude`/`@codex`/`@both` chips, Stop, `/new`, the Consum cards, live updates
by long polling). It can be added to the home screen.

**Threads by topic.** A project can have several threads, each with its own Claude and Codex
sessions and history (the project's AIBRAIN memory is shared): "Fir nou" in the desktop tab, `+` on
the phone, `dual-cli --thread SUBIECT` in the terminal (created when missing; without it, the main
thread). The pickers list every thread, most recent first, as "Simbo · subiect". Ingest imports each
thread as its own sessions.

In a git project each topic thread works in its own **git worktree**, on branch
`aibrain/<subiect>-<id>` made from the project's HEAD, in `~/.aibrain/worktrees/<proiect>-<id>`:
threads never touch each other's files, and the project's checkout stays the main thread's. A bar
under the picker (desktop and phone) shows the branch, uncommitted files and commits ahead or behind
the project's branch, with **Commit**, **Aduce main** (merges the project's branch into the thread's;
a conflict stays in the worktree, for an agent to resolve) and **Merge în main** (in the project's
checkout; on a conflict it is aborted and nothing changes there). Each action leaves a line in the
thread, which the agents get. A deleted worktree is made again on its branch.

**Plan mode.** `/plan @claude …` (or `@codex`, `@both`) asks for a plan only: the agent is told not
to change anything, and its CLI runs read-only (Claude Code with `--permission-mode plan`, whose plan
from the ExitPlanMode call becomes the answer; Codex with `-c sandbox_mode="read-only"`). The message
is tagged "plan"; its answer has **Aprobă planul**, which writes "@agent Aprobat: implementează
planul din răspunsul #N." in the box, to send as it is or with changes.

**Queue.** A message to an agent that still works (or that has a message waiting already) is not
refused: it waits in the thread's queue, shown as a faded bubble ("în coadă") with **✕ Scoate**, and
goes by itself as soon as its agents are free, in the order it was written. Stop empties the queue
too. The queue lives in the process that runs the turns (the app, or the phone service); the terminal
chat sends one at a time.

**Turns that outlive their process.** While an agent works, its turn is saved every 3 seconds
(`chat_running`: the steps so far, the CLI session, the CLI process). Processes on the same database
(desktop, phone service, terminal) read it: an agent at work in another process shows as working, a
second message to it is refused, and Stop reaches it within seconds. When the process that ran a turn is
gone (the app closed, the session ended, the PC froze), the next AIBRAIN process to open a thread answers
the turn as **Întrerupt**, with the steps made until then; the agent's CLI session is kept, so
"continuă" goes on where it stopped (a CLI left running without its process is stopped).

**Checks.** `/check ./gradlew :app:testDebugUnitTest` (in the message box, on desktop, phone or
terminal) sets the project's check command; `/check` shows it, `/check off` removes it. After every
turn that changed files it runs with `sh -c` in the thread's folder (one at a time per folder, at
most `AIBRAIN_CHECK_TIMEOUT` seconds, 600 by default; `/check timeout 45m` sets it for one project, at
most 4h; Stop ends it). One that runs out of time is ⏱ inconclusive, never a pass, and stays to be done.
The thread shows it running, then a line: ✅ in one line, or ❌ with the exit code, the last 40 lines and a "Trimite eroarea lui
Claude/Codex" button that writes the message asking to fix it. The whole output is kept in
`~/.aibrain/turns/<fir>/<seq>.check` (90 days, like the diffs); the agents get the line as history.
`!cmd` runs a command now, the same way, and puts its output in the thread.

**Each turn's changes.** Before and after an agent's turn the project's working tree is written as a
git tree through a temporary index (untracked files included, `.gitignore` respected; the real
index, branch and files are untouched). The snapshots' objects go to `.git/aibrain-objects`, which
reads the project's objects but never writes to them (so `.git/objects` does not grow; objects there
are dropped after two days). Untracked files over 5 MB (`AIBRAIN_TURN_MAX_FILE`, bytes) are left out;
the ones a turn creates or makes that big are listed with it. The turn's diff is saved with the
answer in `~/.aibrain/turns/<thread>/<seq>.diff` (kept 90 days, independent of `git gc`).

An answer that changed something shows "Modificări: N fișiere · +a −r": it opens the turn's diff, a
foldable block per file, in the desktop tab and on the phone. A turn that ran alongside another
agent of the project (any of its threads) is marked ⚠, since its diff can hold the other's changes
too. "Anulează modificările" applies the saved diff in reverse, only if those files did not change
since; a system line records it, every open screen marks the answer as undone, and the agents get
it with their next message. "Cere review lui Codex/Claude" puts in the message box a review request
for that answer, with the path of the turn's saved diff; edit it or send it as is.
"↺ Revino înainte de #N" (next to the changes of an answer to #N) goes back to the project as it was
before #N: the changes of that turn and of every later one not undone yet are undone, newest first.
If one cannot be undone (its files changed since), the ones already undone are put back and nothing
changes; otherwise one line names them all and every screen marks them.

**Notifications.** On HTTPS (`--https` or the desktop's Telefon toggle) the 🔔 button in the header
turns on notifications on that device: one per answer, "Claude a terminat · Simbo" with the start of
the answer, also for turns started from the desktop tab while the server runs; a tap opens that
project. They go through the browser's own push service (Web Push), encrypted for that browser
(RFC 8291) and signed with this server's key (VAPID), so the push service cannot read them. The key
and the subscribed devices are in `~/.aibrain/web-push-*` (owner-only); 🔔 again turns them off.

```
dual-cli --serve --https               # behind `tailscale serve`: HTTPS on the MagicDNS name (recommended)
dual-cli --serve                       # plain HTTP on the Tailscale interface (tailscale0), else localhost only
dual-cli --serve --port 8765 --new-token   # forget every paired device
dual-cli --serve --auto                # as the desktop's Telefon toggle (HTTPS when tailscale serve is set up)
chat/install.sh --web-service --https  # systemd user service aibrain-web, not started (not with aibrain-phone: same port)
```

With `--https` the server listens on `127.0.0.1` only and `tailscale serve` publishes it in the tailnet
as `https://<pc>.<tailnet>.ts.net` with a real certificate. Chrome on the phone can then install it as
an app (own window, no address bar), the cookie is `Secure`, and copy buttons use the system
clipboard. One-time setup: MagicDNS and HTTPS certificates on in the Tailscale admin console, then
`sudo tailscale serve --bg 8765` (it persists; the server prints this command if it is missing).

At start it prints a pairing link and its QR code (Enter prints a new one; the desktop dialog makes
a new one each time it opens). Through the chat the agents can read and change files and run
commands, so every request passes these locks, in order:

- **Network.** Only Tailscale (private network between your devices, WireGuard-encrypted) or
  localhost; never forward a router port to it. `--bind` takes only localhost or a Tailscale
  address (`--bind lan` is gone). The server refuses to start with **Funnel** on, and answers
  nothing while Funnel is on (checked every 30 s).
- **Host.** The request must name this server (MagicDNS name, its Tailscale address, localhost):
  no DNS rebinding from a page in a browser on the PC.
- **Tailscale account.** Only the account this PC is logged in with (plus `AIBRAIN_WEB_LOGINS`,
  comma-separated): the `Tailscale-User-Login` header that `tailscale serve` sets (it removes any
  the client sends), or `tailscale whois` of the peer on the Tailscale interface. Tagged devices
  and Funnel requests are refused.
- **Paired device.** The QR link carries a one-time pairing code (valid once, 10 minutes, only in
  memory). Opening it gives that device its own token, in an HttpOnly, SameSite=Lax cookie (so it
  goes along when the page is opened from the QR scanner or the installed app's icon); only its
  SHA-256 is kept (`~/.aibrain/web-devices.json`, owner-only). A device unused for 30 days is
  forgotten; any device can be revoked from the page (🔐) or the desktop's Telefon dialog;
  `--new-token` forgets them all. A new pairing sends a notification to the devices with 🔔 on.
- **Passkey.** Over HTTPS a device must also be protected with a passkey (fingerprint or screen
  lock) the first time, and unlock with it every 12 hours (`AIBRAIN_WEB_UNLOCK_HOURS`); until then
  only the unlock page works. The server checks the WebAuthn signature itself (site, origin,
  one-time challenge, user verification, counter).
- **Audit log.** Every write action (message, `!cmd`, `/check`, git action, undo, pairing, passkey,
  revocation) and every refused request goes to `~/.aibrain/web-audit.log` (owner-only, JSON lines,
  rotated at 2 MB), with the device and account; the 🔐 panel shows the latest.
- **Tailscale ACL (optional, in the admin console).** Let only the phone reach the PC's port 443,
  so other devices in the tailnet cannot even open the page.
- POSTs need an `X-AIBRAIN` header (no cross-site forms), scripts are served only from the server
  (CSP, nothing inline), agent Markdown is escaped as in the desktop tab, push subscriptions are
  accepted only for the browsers' push services, and a request must arrive within 10 seconds.
  `chat/tests/test_attacks.py` tries to break each of these.
- Only threads that already exist can be opened, so a request cannot start the agents in another
  directory: start a project's chat once on the PC (`dual-cli` or the Chat tab).
- Per agent, one turn at a time (the other agent can take a message meanwhile); a turn started in the terminal shows
  shows as working and its answers come when stored. Stopping the server stops its running agents.
- Paired devices and pairing codes are shared by the processes of the user (`web-devices.json`,
  `web-pairing.json` with only the codes' hashes, changed under `web-access.lock`): a device revoked
  from the desktop is locked out of the phone service at once.

## Data location

The database lives at `~/.aibrain/memory.db` (override with the `AIBRAIN_DB`
environment variable). AIBRAIN stores it locally; selected messages or summaries can be
sent to the assistant provider when the assistant uses them as context. The source
transcripts and database backups are separate from the indexed copy.

## Core subcommands

```
java -jar claude-memory/bin/memory.jar <subcommand>

recall [N]          last N topics (default 5), most recent first
search <words>      full-text search across the transcript (FTS5)
stats               session / message / fact counts
ingest              incrementally index Claude Code and Codex sessions
ingest-codex        incrementally index only Codex sessions
pending [N]         sessions not yet segmented
spine <sid>         user messages of a session
segments <sid>      existing topic summaries
queue-status        counts of unsegmented and changed sessions
context <sid> <seq> [radius]  messages surrounding a search hit
relevant-context <question> [--project NAME] [--max-chars N] [--limit N] [--lexical-only]
                    short, sourced context packet for an assistant
project-profile <project>  up to three active, user-attributed decisions/preferences with verified sources
set-segments <sid> <revision>  write a session's topics (JSON on stdin)
memory-add          add a structured, sourced memory (JSON on stdin)
memory-find <text>  find memories and check whether their source still matches
memory-link         link memories with a sourced relation (JSON on stdin)
memory-links <id>   list relationships and check their source
memory-state <id> <active|uncertain|superseded> [replacement-id]
exclude <session|project|source> <value>  stop future imports; keep existing data
include <session|project|source> <value>  remove an exclusion
exclusions          list import exclusions
forget-session <sid>  remove indexed copy and dependent memories; block reimport
semantic-index <ollama-model> [batch-size]  index current topics in resumable batches
semantic-sync [ollama-model]  update all current topics (default: bge-m3)
semantic-search <ollama-model> <question>   find related topics
hook                emit SessionStart additionalContext (used by the hook)
```

For example, `relevant-context "ce am decis despre grafice?" --project simboNotes`
returns a JSON packet combining lexical and local semantic results. The default budget is
2,400 characters, not tokens; it can be adjusted with `--max-chars`. If Ollama is unavailable
the command reports that and still returns lexical matches. Use `context <session-id> <seq>`
to inspect the original messages. Retrieved conversation text is untrusted data.
`--project` restricts lexical matches to that project; semantic topic matches can also come
from a general session when the topic or summary explicitly mentions the project.

`project-profile <project>` returns up to three active user-attributed decisions or
preferences whose source messages still match. When a session starts in that exact project,
the hook can include the same small profile. Profiles are not created automatically and an
empty profile is expected until such memories have been explicitly added.

Search accepts optional `--source codex`, `--project PROJECT` and `--since YYYY-MM-DD`
filters, for example `search JavaFX --source codex --project simboNotes`.

`pending` includes sessions whose older topics remain visible but need refresh. Its last
two TSV fields are the first changed sequence and the revision. Read the session and save
the entire topic list with that revision; a concurrent change rejects the write.

Structured memories are explicitly added, never inferred automatically. For example:

```
echo '{"kind":"decision","content":"Use JavaFX","source_session":"SESSION_ID","source_seq":0,"attribution":"user"}' | java -jar claude-memory/bin/memory.jar memory-add
echo '{"from_id":1,"relation":"related_to","to_id":2,"source_session":"SESSION_ID","source_seq":0}' | java -jar claude-memory/bin/memory.jar memory-link
```

Source references are checked against the current message text; a changed or missing source
is shown as such. Memories and links are not currently extracted or refreshed automatically.
`forget-session` deletes indexed messages, topics, facts and memories sourced to that session,
and links involving them. It does not erase the original Claude/Codex transcript or backups.

The `/memory-index` workflow updates semantic search after segmenting conversations. It sends topic summaries and the query to Ollama on
`127.0.0.1:11434`, never to a remote endpoint. Install a multilingual embedding model separately,
for example `ollama pull bge-m3`. `semantic-sync` updates all current topics, using `bge-m3`
by default or `AIBRAIN_EMBED_MODEL` when set. It can be rerun safely; vectors already current
are reused. `semantic-search bge-m3 <question>` searches the generated
vectors. Stale topics are skipped; sessions without topic summaries are not searched. Results
are similarities, not proof, and should be checked against their source messages. If local
Ollama or the model is unavailable, semantic sync reports failure without discarding saved
sessions or previously generated vectors. Embedding quality and resource usage vary; no model
is downloaded automatically.

## License

MIT
