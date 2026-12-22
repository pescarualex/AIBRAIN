package com.aibrain.chat;

import com.aibrain.chat.ChatEngine.Limits;
import com.aibrain.chat.ChatEngine.Usage;
import com.aibrain.chat.ChatEngine.Window;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Non-interactive runs of the installed CLIs, with their normal permission settings
 * (no permission or sandbox flags are passed). The final answer and the session id
 * come from the CLI's structured output.
 *
 * <ul>
 *   <li>Claude Code: {@code claude -p --output-format stream-json --verbose [--session-id U | --resume U]},
 *       prompt on stdin; the JSON result carries {@code result}, {@code is_error}, {@code session_id}.</li>
 *   <li>Codex: {@code codex exec [resume ID] --json -o FILE -}, prompt on stdin; JSONL events
 *       carry {@code thread.started.thread_id}, the agent messages and failures, FILE the last message.</li>
 * </ul>
 */
final class Agents {

    private static final ObjectMapper JSON = new ObjectMapper();

    /**
     * Whose a process is: the thread and the agent (null for a check or command) of the turn that
     * started it, so Stop in one thread leaves the others working.
     */
    static final class Owner {
        final long thread;
        final String agent;
        /** The agent's CLI process, once started (a turn runs one at a time). */
        volatile Process process;
        /** What the turn looked at and got back; null when nobody asks. */
        volatile Findings found;

        Owner(long thread, String agent) {
            this.thread = thread;
            this.agent = agent;
        }

        boolean matches(long thread, String agent) {
            return this.thread == thread && (agent == null || agent.equals(this.agent));
        }
    }

    /** The owner of the processes this thread of the JVM starts; set around a turn or a check. */
    static final ThreadLocal<Owner> OWNER = new ThreadLocal<>();

    /** No owner: stopped only by a stop of everything. */
    private static final Owner NOBODY = new Owner(-1, null);

    /** Processes still running with their owner, so Ctrl-C does not leave agents working in the background. */
    static final java.util.Map<Process, Owner> LIVE = new ConcurrentHashMap<>();
    /** Processes stopped on purpose (cancel or timeout), with the reason shown in the thread. */
    private static final java.util.Map<Process, String> STOPPED = new ConcurrentHashMap<>();

    static {
        Runtime.getRuntime().addShutdownHook(new Thread(() -> LIVE.keySet().forEach(Agents::kill)));
    }

    /** Count {@code p} as running, owned by whoever runs on this thread now. */
    static void track(Process p) {
        Owner o = OWNER.get();
        if (o == null) o = NOBODY;
        else if (o.agent != null) o.process = p;
        LIVE.put(p, o);
    }

    static void untrack(Process p) {
        LIVE.remove(p);
    }

    /** Stop a CLI and everything it started (node, MCP servers, commands the agent runs). */
    static void kill(Process p) {
        p.descendants().forEach(ProcessHandle::destroy);
        p.destroy();
    }

    /** Stop one process on purpose, with the reason to show. */
    static void stop(Process p, String why) {
        STOPPED.put(p, why);
        kill(p);
    }

    /** Why the process was stopped on purpose (and forget it), or null. */
    static String stopped(Process p) {
        return STOPPED.remove(p);
    }

    static final String STOPPED_BY_USER = "oprit de utilizator";

    /** Stop every running agent turn; each ends as a failed answer saying it was stopped. */
    static void cancelAll() {
        for (Process p : LIVE.keySet()) {
            STOPPED.put(p, STOPPED_BY_USER);
            kill(p);
        }
    }

    /**
     * Stop the turns (and checks, when {@code agent} is null) of one thread; {@code agent}: only that
     * agent's turn. The other threads keep working.
     */
    static void cancel(long thread, String agent) {
        for (java.util.Map.Entry<Process, Owner> e : LIVE.entrySet()) {
            Owner o = e.getValue();
            if (!o.matches(thread, agent)) continue;
            STOPPED.put(e.getKey(), STOPPED_BY_USER);
            kill(e.getKey());
        }
    }

    /**
     * Outcome of one CLI run. {@code sessionMissing} means the CLI rejected the resumed
     * session id before doing any work, so retrying with a fresh session is safe.
     */
    /** Stored for a turn that ended normally without text, so the thread shows it was answered. */
    static final String EMPTY = "(răspuns gol)";

    record Result(boolean ok, String sessionId, String text, String error, boolean sessionMissing, Usage usage,
                  Telemetry.Tokens tokens) {
        Result(boolean ok, String sessionId, String text, String error, boolean sessionMissing) {
            this(ok, sessionId, text, error, sessionMissing, null, null);
        }
    }

    interface Agent {
        String name();
        String display();
        /**
         * Run one turn. {@code sessionId == null} starts a new session. {@code onSession}
         * is called as soon as the session id is known (before the CLI writes its
         * transcript where possible), so it can be excluded from import early. {@code onStep}
         * gets what the agent does while it works (tools, commands), from the CLI's event stream.
         */
        Result run(String sessionId, String prompt, Path cwd, Consumer<String> onSession,
                   Consumer<ChatEngine.Step> onStep, boolean plan) throws Exception;

        /** A turn that may change files. */
        default Result run(String sessionId, String prompt, Path cwd, Consumer<String> onSession,
                           Consumer<ChatEngine.Step> onStep) throws Exception {
            return run(sessionId, prompt, cwd, onSession, onStep, false);
        }
    }

    static Agent byName(String name) {
        return byName(name, List.of());
    }

    /** {@code extra}: the router's flags for this turn (model, effort, tool limits); none otherwise. */
    static Agent byName(String name, List<String> extra) {
        return switch (name) {
            case "claude" -> new Claude(extra);
            case "codex" -> new Codex(extra);
            default -> throw new IllegalArgumentException(name);
        };
    }

    /**
     * The CLI to run: the env override, else the first match on PATH, else the usual install
     * places. An app started from the desktop menu does not get the shell's PATH (nvm, ~/.local/bin),
     * so the common locations are searched too.
     */
    static String bin(String env, String name) {
        String v = System.getenv(env);
        if (v != null && !v.isBlank()) return v;
        Path found = locate(name);
        return found == null ? name : found.toString();
    }

    static Path locate(String name) {
        List<Path> dirs = new ArrayList<>();
        for (String d : System.getenv().getOrDefault("PATH", "").split(java.io.File.pathSeparator))
            if (!d.isBlank()) dirs.add(Path.of(d));
        Path home = Path.of(System.getProperty("user.home"));
        dirs.add(home.resolve(".local/bin"));
        dirs.add(home.resolve(".npm-global/bin"));
        dirs.add(home.resolve(".bun/bin"));
        dirs.add(home.resolve(".cargo/bin"));
        Path nvm = home.resolve(".nvm/versions/node");
        if (Files.isDirectory(nvm)) {
            try (var versions = Files.list(nvm)) {
                // Newest node version first.
                versions.sorted(java.util.Comparator.reverseOrder()).forEach(v -> dirs.add(v.resolve("bin")));
            } catch (Exception ignore) {
                // unreadable: skip
            }
        }
        dirs.add(Path.of("/usr/local/bin"));
        dirs.add(Path.of("/usr/bin"));
        for (Path d : dirs) {
            Path p = d.resolve(name);
            if (Files.isExecutable(p) && !Files.isDirectory(p)) return p;
        }
        return null;
    }

    /** Tools a chat turn of Claude may not use: each outlives the answer. */
    static final String CLAUDE_DISALLOWED = "ScheduleWakeup,CronCreate";

    static Path home() {
        return Path.of(System.getenv().getOrDefault("HOME", System.getProperty("user.home")));
    }

    private static final java.util.regex.Pattern CODEX_MODEL = java.util.regex.Pattern.compile("(?m)^model\\s*=\\s*\"([^\"]+)\""),
        CODEX_EFFORT = java.util.regex.Pattern.compile("(?m)^model_reasoning_effort\\s*=\\s*\"([^\"]+)\""),
        CODEX_SERVER = java.util.regex.Pattern.compile("(?m)^\\[mcp_servers\\.\"?([^\\].\"]+)\"?\\]");

    private static String codexConfig() throws Exception {
        String home = System.getenv("CODEX_HOME");
        Path config = (home == null || home.isBlank() ? home().resolve(".codex") : Path.of(home)).resolve("config.toml");
        return Files.notExists(config) ? "" : Files.readString(config);     // there but not readable: not the same as empty
    }

    /** The model the user set for this CLI; the provider's usual one (opus, sol) when none is set. */
    static Router.Step configured(String agent) throws Exception {
        if (agent.equals("claude")) {
            Path settings = home().resolve(".claude/settings.json");
            JsonNode set = Files.isRegularFile(settings) ? JSON.readTree(settings.toFile()) : JSON.createObjectNode();
            String model = set.path("model").asText(""), effort = claudeEffort(set);
            return new Router.Step(model.isBlank() ? "opus" : model, effort == null ? "medium" : effort, false, false);
        }
        String config = codexConfig();
        int table = config.indexOf("\n[");
        String top = table < 0 ? config : config.substring(0, table);
        var model = CODEX_MODEL.matcher(top);
        var effort = CODEX_EFFORT.matcher(top);
        return new Router.Step(model.find() ? model.group(1) : "gpt-6.2-sol", effort.find() ? effort.group(1) : "medium", false, false);
    }

    /** Claude Code's own order: the environment, then settings.json; null when neither says. */
    private static String claudeEffort(JsonNode settings) {
        String env = System.getenv("CLAUDE_CODE_EFFORT_LEVEL"), set = env == null || env.isBlank() ? settings.path("effortLevel").asText("") : env;
        return set.matches("low|medium|high|xhigh|max") ? set : null;
    }

    /** {model, effort} only as the user wrote them, null where the CLI's own default holds: what a turn can be checked against. */
    static String[] written(String agent) throws Exception {
        if (agent.equals("claude")) {
            Path settings = home().resolve(".claude/settings.json");
            JsonNode set = Files.isRegularFile(settings) ? JSON.readTree(settings.toFile()) : JSON.createObjectNode();
            return new String[]{set.path("model").asText(null), claudeEffort(set)};
        }
        String config = codexConfig();
        int table = config.indexOf("\n[");
        String top = table < 0 ? config : config.substring(0, table);
        var model = CODEX_MODEL.matcher(top);
        var effort = CODEX_EFFORT.matcher(top);
        return new String[]{model.find() ? model.group(1) : null, effort.find() ? effort.group(1) : null};
    }

    /** The configured MCP servers of this CLI, by name. */
    static List<String> servers(String agent) throws Exception {
        List<String> out = new ArrayList<>();
        if (agent.equals("claude")) {
            Path config = home().resolve(".claude.json");
            if (!Files.notExists(config)) JSON.readTree(Files.readString(config)).path("mcpServers").fieldNames().forEachRemaining(out::add);
        } else {
            var m = CODEX_SERVER.matcher(codexConfig());
            while (m.find()) out.add(m.group(1));
        }
        return out;
    }

    static final class Claude implements Agent {
        private final List<String> extra;

        Claude(List<String> extra) { this.extra = extra; }

        public String name() { return "claude"; }
        public String display() { return "Claude"; }

        public Result run(String sessionId, String prompt, Path cwd, Consumer<String> onSession,
                          Consumer<ChatEngine.Step> onStep, boolean plan) throws Exception {
            List<String> cmd = new ArrayList<>(List.of(bin("AIBRAIN_CHAT_CLAUDE_BIN", "claude"),
                "-p", "--output-format", "stream-json", "--verbose"));
            // A turn ends with its answer: a wakeup or a scheduled task would keep the CLI (and the
            // agent, and every message queued for it) waiting after the answer is written.
            cmd.addAll(List.of("--disallowedTools", CLAUDE_DISALLOWED));
            cmd.addAll(extra);
            boolean restricted = extra.contains("--strict-mcp-config");
            // Plan mode: Claude Code's own (read only; the plan comes in its ExitPlanMode call).
            if (plan) cmd.addAll(List.of("--permission-mode", "plan"));
            String sid = sessionId;
            if (sid == null) {
                // Choose the id up front: it is excluded from import before the transcript exists.
                sid = UUID.randomUUID().toString();
                cmd.add("--session-id");
            } else {
                cmd.add("--resume");
            }
            cmd.add(sid);
            onSession.accept(sid);
            // stream-json (not json): only the stream carries rate_limit_event, the plan limits.
            JsonNode[] rate = {null};
            Findings found = OWNER.get() == null ? null : OWNER.get().found;
            String[] proposed = {null}, answered = {null};
            Proc p = Proc.run(cmd, cwd, prompt, line -> {
                if (restricted && line.contains("\"init\"")) stopIfOpen(line);
                boolean limits = line.contains("\"rate_limit_event\"");
                if (!limits && !line.contains("\"assistant\"") && !line.contains("\"tool_result\"")) return;
                try {
                    JsonNode n = JSON.readTree(line);
                    if (limits && "rate_limit_event".equals(n.path("type").asText())) rate[0] = n.path("rate_limit_info");
                    else {
                        String model = n.path("message").path("model").asText("");
                        if (!n.path("parent_tool_use_id").isTextual() && !model.isEmpty() && !model.startsWith("<")) answered[0] = model;
                        if (plan) {
                            for (JsonNode c : n.path("message").path("content"))
                                if ("ExitPlanMode".equals(c.path("name").asText()) && c.path("input").hasNonNull("plan"))
                                    proposed[0] = c.path("input").path("plan").asText();
                        }
                        for (ChatEngine.Step st : AgentSteps.claude(n, cwd)) onStep.accept(st);
                        if (found != null) found.claude(n);
                    }
                } catch (Exception ignore) {
                    // not JSON
                }
            });
            String out = p.stdout().strip();
            String all = out + "\n" + p.stderr();
            if (sessionId != null && all.contains("No conversation found with session ID")) {
                return new Result(false, sessionId, null, firstLine(all), true);
            }
            JsonNode result = null;
            for (String line : out.split("\n")) {
                try {
                    JsonNode n = JSON.readTree(line);
                    if (n != null && n.isObject() && ("result".equals(n.path("type").asText()) || (!n.has("type") && n.has("result")))) result = n;
                } catch (Exception ignore) {
                    // not JSON: a warning line
                }
            }
            if (result == null) {
                return new Result(false, sid, null, "Claude nu a returnat un rezultat JSON (exit " + p.exit() + "): "
                    + tail(all), false);
            }
            String returned = result.path("session_id").asText(sid);
            if (!returned.equals(sid)) onSession.accept(returned);
            String text = result.path("result").asText("");
            boolean error = result.path("is_error").asBoolean(false)
                || !result.path("subtype").asText("success").equals("success");
            if (error) {
                return new Result(false, returned, null, text.isBlank()
                    ? "Claude a terminat fără răspuns (" + result.path("subtype").asText("?") + ")" : text, false, null,
                    Telemetry.claude(result));
            }
            // In plan mode the plan itself is in the ExitPlanMode call; the final text may only say it is ready.
            if (proposed[0] != null && !proposed[0].isBlank() && !text.contains(proposed[0].strip()))
                text = proposed[0].strip() + (text.isBlank() ? "" : "\n\n" + text.strip());
            // A successful turn with no text (e.g. "don't answer") is still a turn: the session saw the history.
            return new Result(true, returned, text.isBlank() ? EMPTY : text.strip(), null, false, claudeUsage(result, rate[0], answered[0]),
                Telemetry.claude(result));
        }
    }

    /**
     * Usage from Claude's JSON result: modelUsage (model, context window, cost) and usage.iterations. {@code answered}: the
     * model of the turn's last answer in the stream, null when it said none; the totals cover every model of the session.
     */
    static Usage claudeUsage(JsonNode result, JsonNode rateLimit, String answered) {
        try {
            String model = null;
            long window = 0, out = 0;
            Double cost = result.has("total_cost_usd") ? result.path("total_cost_usd").asDouble() : null;
            // The one the answer came from; when the stream did not say, the one that wrote the most in the session.
            var fields = result.path("modelUsage").fields();
            long best = -1;
            while (fields.hasNext()) {
                var f = fields.next();
                long o = f.getValue().path("outputTokens").asLong(0);
                if (answered != null && Execution.same(f.getKey(), answered)) o = Long.MAX_VALUE;
                if (o > best) {
                    best = o;
                    model = f.getKey();
                    window = f.getValue().path("contextWindow").asLong(0);
                }
            }
            JsonNode u = result.path("usage");
            JsonNode last = u;
            JsonNode it = u.path("iterations");
            if (it.isArray() && !it.isEmpty()) last = it.get(it.size() - 1);
            long ctx = last.path("input_tokens").asLong(0) + last.path("cache_read_input_tokens").asLong(0)
                + last.path("cache_creation_input_tokens").asLong(0) + last.path("output_tokens").asLong(0);
            long in = u.path("input_tokens").asLong(0) + u.path("cache_read_input_tokens").asLong(0)
                + u.path("cache_creation_input_tokens").asLong(0);
            out = u.path("output_tokens").asLong(0);
            if (model == null && ctx == 0) return null;
            return new Usage(model, ctx, window, in, out, cost, claudeLimits(rateLimit), false);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Plan limits from Claude's rate_limit_event: {@code unifiedWindows.five_hour} and
     * {@code seven_day}, utilization 0..1 and resetsAt in epoch seconds.
     */
    static Limits claudeLimits(JsonNode info) {
        if (info == null || !info.isObject()) return null;
        JsonNode w = info.path("unifiedWindows");
        Window five = claudeWindow(w.path("five_hour"), 300);
        Window week = claudeWindow(w.path("seven_day"), 10080);
        if (five == null && week == null) {
            // Older shape: one window named by rateLimitType.
            String type = info.path("rateLimitType").asText("");
            if (info.has("utilization")) {
                Window one = new Window(percent(info.path("utilization"), 100),
                    type.equals("seven_day") ? 10080 : 300, info.path("resetsAt").asLong(0));
                return type.equals("seven_day") ? new Limits(null, one, null) : new Limits(one, null, null);
            }
            return null;
        }
        return new Limits(five, week, null);
    }

    /** A measured part, in percent; null when it is missing or is not one. */
    private static Double percent(JsonNode n, int scale) {
        double d = n.isNumber() ? n.asDouble() : n.isTextual() ? n.asDouble(-1) : -1;
        return d >= 0 && Double.isFinite(d) ? d * scale : null;
    }

    private static Window claudeWindow(JsonNode w, int minutes) {
        if (!w.isObject() || !w.has("utilization")) return null;     // named for its status only: no measure was meant
        return new Window(percent(w.path("utilization"), 100), minutes, w.path("resetsAt").asLong(0));
    }

    /** Codex keeps usage in its session file (rollout), not in `exec --json`: last token_count and model. */
    static Usage codexUsage(String threadId) {
        try {
            Rollout r = readRollout(threadId);
            if (r == null) return null;
            String model = r.model();
            JsonNode tokens = r.tokens();
            if (tokens == null) return model == null ? null : new Usage(model, 0, 0, 0, 0, null, null, true);
            JsonNode info = tokens.path("info");
            JsonNode last = info.path("last_token_usage");
            JsonNode total = info.path("total_token_usage");
            long ctx = last.path("input_tokens").asLong(0) + last.path("output_tokens").asLong(0);
            JsonNode rl = r.rates();
            Limits limits = rl.isObject()
                ? new Limits(window(rl.path("primary")), window(rl.path("secondary")), rl.path("plan_type").asText(null))
                : null;
            return new Usage(model, ctx, info.path("model_context_window").asLong(0), total.path("input_tokens").asLong(0),
                total.path("output_tokens").asLong(0), null, limits, true);
        } catch (Exception e) {
            return null;
        }
    }

    /** Codex's session totals after its last turn, with the model and effort that ran; null = unknown. */
    static Telemetry.Tokens codexTokens(String threadId) {
        try {
            Rollout r = readRollout(threadId);
            return r == null ? null : Telemetry.codex(r.model(), r.effort(),
                r.tokens() == null ? null : r.tokens().path("info").path("total_token_usage"));
        } catch (Exception e) {
            return null;
        }
    }

    /** The last turn_context and token_count of a Codex session file; {@code rates}: the plan limits, which can come after the tokens. */
    private record Rollout(String model, String effort, JsonNode tokens, JsonNode rates) {}

    private static Rollout readRollout(String threadId) throws Exception {
        if (threadId == null) return null;
        Path file = rollout(threadId);
        if (file == null) return null;
        String model = null, effort = null;
        JsonNode tokens = null, rates = com.fasterxml.jackson.databind.node.MissingNode.getInstance();
        try (var lines = Files.lines(file, StandardCharsets.UTF_8)) {
            for (String l : (Iterable<String>) lines::iterator) {
                if (l.contains("\"turn_context\"")) {
                    JsonNode n = JSON.readTree(l);
                    if ("turn_context".equals(n.path("type").asText())) {
                        model = n.path("payload").path("model").asText(null);
                        effort = n.path("payload").path("effort").asText(null);     // each context by itself
                    }
                } else if (l.contains("\"token_count\"")) {
                    JsonNode n = JSON.readTree(l);
                    if (!"token_count".equals(n.path("payload").path("type").asText())) continue;
                    boolean counted = !n.path("payload").path("info").isNull();
                    if (counted) tokens = n.path("payload");
                    if (counted || n.path("payload").path("rate_limits").isObject()) rates = n.path("payload").path("rate_limits");
                }
            }
        }
        return new Rollout(model, effort, tokens, rates);
    }

    private static Window window(JsonNode w) {
        if (!w.isObject()) return null;
        return new Window(percent(w.path("used_percent"), 1), w.path("window_minutes").asInt(0), w.path("resets_at").asLong(0));
    }

    private static final java.util.Map<String, Path> ROLLOUTS = new ConcurrentHashMap<>();

    /** $CODEX_HOME or $HOME/.codex, as Codex itself: sessions/YYYY/MM/DD/rollout-<time>-<thread id>.jsonl. */
    static Path rollout(String threadId) throws Exception {
        Path known = ROLLOUTS.get(threadId);
        if (known != null && Files.exists(known)) return known;
        String home = System.getenv("CODEX_HOME");
        Path sessions = (home == null || home.isBlank() ? Path.of(System.getenv().getOrDefault("HOME", System.getProperty("user.home")), ".codex") : Path.of(home))
            .resolve("sessions");
        if (!Files.isDirectory(sessions)) return null;
        String suffix = threadId + ".jsonl";
        try (var found = Files.find(sessions, 5, (p, a) -> a.isRegularFile() && p.getFileName().toString().endsWith(suffix))) {
            Path p = found.findFirst().orElse(null);
            if (p != null) ROLLOUTS.put(threadId, p);
            return p;
        }
    }

    /** A restricted run that reports a server it should not have is stopped before it uses it. */
    private static void stopIfOpen(String init) {
        try {
            for (JsonNode s : JSON.readTree(init).path("mcp_servers")) {
                String server = s.path("name").asText();
                Owner o = OWNER.get();
                if (!RoutedRun.APPROVED_SERVERS.contains(server) && o != null && o.process != null)
                    stop(o.process, "oprit de router: server MCP neaprobat (" + server + ")");
            }
        } catch (Exception ignore) {
            // not the init event
        }
    }

    static final class Codex implements Agent {
        private final List<String> extra;

        Codex(List<String> extra) { this.extra = extra; }

        public String name() { return "codex"; }
        public String display() { return "Codex"; }

        public Result run(String sessionId, String prompt, Path cwd, Consumer<String> onSession,
                          Consumer<ChatEngine.Step> onStep, boolean plan) throws Exception {
            Path last = Files.createTempFile("aibrain-chat-codex", ".txt");
            AgentSteps.Codex steps = new AgentSteps.Codex(cwd);
            Findings found = OWNER.get() == null ? null : OWNER.get().found;
            try {
                List<String> cmd = new ArrayList<>(List.of(bin("AIBRAIN_CHAT_CODEX_BIN", "codex"), "exec"));
                if (sessionId != null) cmd.add("resume");
                // Plan mode: a read-only sandbox (-c works for a new session and for resume alike).
                if (plan) cmd.addAll(List.of("-c", "sandbox_mode=\"read-only\""));
                cmd.addAll(extra);
                cmd.addAll(List.of("--json", "-o", last.toString()));
                if (sessionId != null) cmd.add(sessionId);
                cmd.add("-");
                String[] thread = {sessionId};
                String[] lastMessage = {null};
                boolean[] completed = {false};
                List<String> errors = new ArrayList<>();
                Proc p = Proc.run(cmd, cwd, prompt, line -> {
                    JsonNode n;
                    try { n = JSON.readTree(line); } catch (Exception e) { return; }
                    if (n == null) return;
                    try {
                        for (ChatEngine.Step st : steps.line(n)) onStep.accept(st);
                        if (found != null) found.codex(n);
                    } catch (Exception ignore) {
                        // an unexpected item shape: no step for it
                    }
                    switch (n.path("type").asText()) {
                        case "thread.started" -> {
                            String id = n.path("thread_id").asText(null);
                            if (id != null && !id.isBlank()) {
                                thread[0] = id;
                                onSession.accept(id);
                            }
                        }
                        case "item.completed" -> {
                            JsonNode item = n.path("item");
                            if ("agent_message".equals(item.path("type").asText()))
                                lastMessage[0] = item.path("text").asText("");
                        }
                        case "turn.completed" -> completed[0] = true;
                        case "turn.failed" -> errors.add(n.path("error").path("message").asText(n.toString()));
                        case "error" -> errors.add(n.path("message").asText(n.toString()));
                        default -> {}
                    }
                });
                String all = p.stdout() + "\n" + p.stderr();
                if (sessionId != null && all.contains("no rollout found")) {
                    return new Result(false, sessionId, null, firstLine(grep(all, "no rollout found")), true);
                }
                String text = Files.exists(last) ? Files.readString(last, StandardCharsets.UTF_8) : "";
                if (text.isBlank() && lastMessage[0] != null) text = lastMessage[0];
                // A completed turn with an empty message (e.g. "don't answer") is still a turn.
                boolean emptyTurn = text.isBlank() && completed[0] && p.exit() == 0 && errors.isEmpty();
                if (p.exit() != 0 || !errors.isEmpty() || (text.isBlank() && !emptyTurn)) {
                    String why = !errors.isEmpty() ? String.join("; ", errors)
                        : "exit " + p.exit() + ": " + tail(grep(all, "rror"));
                    return new Result(false, thread[0], null, why, false, null, codexTokens(thread[0]));
                }
                return new Result(true, thread[0], emptyTurn ? EMPTY : text.strip(), null, false, codexUsage(thread[0]),
                    codexTokens(thread[0]));
            } finally {
                Files.deleteIfExists(last);
            }
        }
    }

    /** A finished process: exit code, full stdout and the tail of stderr. */
    record Proc(int exit, String stdout, String stderr) {
        static Proc run(List<String> cmd, Path cwd, String stdin, Consumer<String> onLine) throws Exception {
            ProcessBuilder pb = new ProcessBuilder(cmd).directory(cwd.toFile());
            // A CLI found outside PATH (e.g. under nvm) may need its own directory on PATH: `claude`
            // starts with `#!/usr/bin/env node`, and node lives next to it.
            Path exe = Path.of(cmd.get(0));
            if (exe.isAbsolute() && exe.getParent() != null) {
                String path = pb.environment().getOrDefault("PATH", "");
                String dir = exe.toRealPath().getParent().toString();
                String link = exe.getParent().toString();
                pb.environment().put("PATH", link + java.io.File.pathSeparator + dir
                    + (path.isEmpty() ? "" : java.io.File.pathSeparator + path));
            }
            Process proc = pb.start();
            track(proc);
            // The limit must hold while the CLI is still writing, so a watchdog stops it.
            long timeout = timeoutSeconds();
            Thread watchdog = null;
            if (timeout > 0) {
                watchdog = new Thread(() -> {
                    try {
                        if (!proc.waitFor(timeout, TimeUnit.SECONDS)) {
                            STOPPED.put(proc, "timeout după " + timeout + " s");
                            kill(proc);
                        }
                    } catch (InterruptedException ignore) {
                        // the turn finished
                    }
                }, "aibrain-chat-timeout");
                watchdog.setDaemon(true);
                watchdog.start();
            }
            try {
                Workspace.worker(cwd, proc);     // before it is told what to do
                StringBuilder err = new StringBuilder();
                Thread errReader = new Thread(() -> {
                    try (BufferedReader r = new BufferedReader(new InputStreamReader(proc.getErrorStream(), StandardCharsets.UTF_8))) {
                        String l;
                        while ((l = r.readLine()) != null) {
                            synchronized (err) {
                                err.append(l).append('\n');
                                if (err.length() > 20000) err.delete(0, err.length() - 20000);
                            }
                        }
                    } catch (Exception ignore) {
                        // process ended
                    }
                });
                errReader.setDaemon(true);
                errReader.start();
                Thread writer = new Thread(() -> {
                    try (OutputStream os = proc.getOutputStream()) {
                        os.write(stdin.getBytes(StandardCharsets.UTF_8));
                    } catch (Exception ignore) {
                        // the CLI closed stdin early; its exit status tells what happened
                    }
                });
                writer.setDaemon(true);
                writer.start();
                StringBuilder out = new StringBuilder();
                try (BufferedReader r = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                    String l;
                    while ((l = r.readLine()) != null) {
                        out.append(l).append('\n');
                        onLine.accept(l);
                    }
                } catch (java.io.IOException closed) {
                    // Stopping the process from this thread closes its output: the reason is below.
                    if (!STOPPED.containsKey(proc)) throw closed;
                }
                proc.waitFor();
                String stopped = STOPPED.remove(proc);
                if (stopped != null) throw new IllegalStateException(stopped);
                errReader.join(2000);
                String e;
                synchronized (err) { e = err.toString(); }
                return new Proc(proc.exitValue(), out.toString(), e);
            } finally {
                untrack(proc);
                STOPPED.remove(proc);
                if (watchdog != null) watchdog.interrupt();
                if (proc.isAlive()) kill(proc);   // interrupted or failed while reading: leave nothing running
            }
        }
    }

    /** Optional per-turn limit (AIBRAIN_CHAT_TIMEOUT_SEC); none by default, agents may work long. */
    static long timeoutSeconds() {
        try {
            return Long.parseLong(System.getenv().getOrDefault("AIBRAIN_CHAT_TIMEOUT_SEC", "0"));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    static String firstLine(String s) {
        for (String l : s.split("\n")) if (!l.isBlank()) return l.strip();
        return s.strip();
    }

    static String grep(String s, String needle) {
        StringBuilder b = new StringBuilder();
        for (String l : s.split("\n")) if (l.contains(needle)) b.append(l).append('\n');
        return b.length() == 0 ? s : b.toString();
    }

    static String tail(String s) {
        s = s.strip();
        return s.length() <= 600 ? s : "…" + s.substring(s.length() - 600);
    }

    private Agents() {}
}
