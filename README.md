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
