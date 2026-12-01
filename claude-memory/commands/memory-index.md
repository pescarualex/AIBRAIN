---
description: Index Claude Code and Codex sessions into memory and segment them into topics
allowed-tools: Bash(java:*)
---
Step 1 — incremental indexing (runs automatically):

!`java -jar "$CLAUDE_PLUGIN_ROOT/bin/memory.jar" ingest`

Step 2 — segment the new/changed sessions into topics:
1. Run `pending` to list sessions without segments or requiring refresh (most recent first).
   The last two TSV fields are `dirty_from` and `revision`; save the revision for step 3.
2. For each remaining session: run `segments <sid>` and `spine <sid>` and identify the
   topics in chronological order — a short `topic`, a one-sentence `summary`, and `start_seq`:
   the `[seq]` number of the first message where that topic begins (so the desktop app can show
   just that topic's slice of the conversation).
3. Write them via stdin (heredoc), in chronological order:
   ```
   java -jar "$CLAUDE_PLUGIN_ROOT/bin/memory.jar" set-segments <sid> <revision> <<'EOF'
   [{"topic":"…","summary":"…","start_seq":0}, {"topic":"…","summary":"…","start_seq":42}]
   EOF
   ```
   Write the complete list, including any previous topics. If the revision is stale, reread
   the session and retry; do not overwrite a newer snapshot. A single-topic session has a single
   element (`start_seq` 0). `start_seq` is optional; without it a topic falls back to the whole session.

At the end, report briefly: how many new sessions/messages, and how many sessions you segmented.
