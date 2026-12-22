package com.aibrain.chat;

import com.aibrain.chat.ChatEngine.Entry;
import com.aibrain.chat.ChatEngine.Step;
import org.commonmark.Extension;
import org.commonmark.ext.gfm.tables.TablesExtension;
import org.commonmark.parser.Parser;
import org.commonmark.renderer.html.HtmlRenderer;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * HTML of the thread, shared by the desktop Chat tab (WebView) and the web chat (phone browser).
 * Agent answers are Markdown (GitHub tables included); raw HTML in them is escaped and link URLs
 * sanitized, because the text comes from the agents and is not trusted. User messages are plain text.
 */
public final class ThreadHtml {

    private static final List<Extension> EXT = List.of(TablesExtension.create());
    private static final Parser PARSER = Parser.builder().extensions(EXT).build();
    private static final HtmlRenderer RENDERER = HtmlRenderer.builder().extensions(EXT)
        .escapeHtml(true).sanitizeUrls(true).softbreak("<br>").build();   // chat style: a newline is a line break

    public static String markdown(String text) {
        return RENDERER.render(PARSER.parse(text == null ? "" : text));
    }

    public static String escape(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            switch (ch) {
                case '<' -> b.append("&lt;");
                case '>' -> b.append("&gt;");
                case '&' -> b.append("&amp;");
                case '"' -> b.append("&quot;");
                case '\'' -> b.append("&#39;");
                default -> b.append(ch);
            }
        }
        return b.toString();
    }

    public static String name(String agent) {
        return agent.equals("claude") ? "Claude" : agent.equals("codex") ? "Codex" : agent;
    }

    /**
     * One thread entry as an HTML block. A user message comes with the block its answers go into
     * ({@code t-<seq>}, one slot {@code s-<agent>-<seq>} per recipient; side by side for @both on a
     * wide screen), so every answer stays under its question even when the agents finish out of order.
     */
    public static String entry(Entry e) {
        if (e.isSystem() && ChatEngine.CHECK.equals(e.recipients())) return check(e);
        if (e.isSystem()) {
            // An undo line names the answer it undid: every screen that receives it marks that answer.
            String reverts = "";
            if (ChatEngine.REVERT.equals(e.recipients())) {
                // One answer ("…răspunsul #N"), or several after a rewind ("…răspunsurilor #a, #b").
                String t = e.text();
                int many = t.indexOf("răspunsurilor ");
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("#(\\d+)").matcher(many < 0 ? t : t.substring(many));
                List<String> seqs = new ArrayList<>();
                while (m.find()) {
                    seqs.add(m.group(1));
                    if (many < 0) break;
                }
                if (!seqs.isEmpty()) reverts = " data-reverts=\"" + String.join(" ", seqs) + "\"";
            }
            // AIBRAIN goes on by itself: the answer has its place under the line that says so.
            String agent = e.recipients().startsWith(ChatEngine.AUTO) ? e.recipients().substring(ChatEngine.AUTO.length()) : null;
            return "<div class=\"marker\" id=\"m" + e.seq() + "\"" + reverts + "><span>#" + e.seq() + " · " + escape(e.text())
                + "</span></div>" + (agent == null ? "" : "<div class=\"turn\" id=\"t-" + e.seq() + "\"><div class=\"slot\" id=\"s-" + escape(agent) + "-" + e.seq() + "\"></div></div>");
        }
        if (e.isUser()) {
            String to = e.isBoth() ? "both" : e.recipients();
            StringBuilder b = new StringBuilder("<div class=\"msg user\" id=\"m" + e.seq() + "\"><div class=\"meta\">#" + e.seq()
                + " · tu" + (ChatEngine.PLAN.equals(e.note()) ? " · <span class=\"plan-tag\">plan</span>" : "")
                + "</div><div class=\"bubble\"><span class=\"to " + escape(to) + "\">@" + escape(to) + "</span> "
                + escape(e.text()) + "</div></div>");
            List<String> agents = recipients(e);
            b.append("<div class=\"turn").append(agents.size() > 1 ? " pair" : "").append("\" id=\"t-").append(e.seq()).append("\">");
            for (String a : agents) b.append("<div class=\"slot\" id=\"s-").append(a).append('-').append(e.seq()).append("\"></div>");
            return b.append("</div>").toString();
        }
        String agent = e.author().equals("claude") ? "claude" : "codex";
        String meta = "#" + e.seq() + (e.ok() ? " · răspuns la #" : " · EȘUAT la #") + e.replyTo()
            + (e.note() == null ? "" : " · " + e.note());
        String body = e.ok() ? "<div class=\"md\">" + markdown(e.text()) + "</div>"
                             : "<div class=\"error\">Eroare: " + escape(e.text()) + "</div>";
        return "<div class=\"msg reply " + agent + "\" id=\"m" + e.seq() + "\">" + avatar(agent)
            + "<div class=\"body\"><div class=\"head\"><span class=\"name\">" + name(agent) + "</span><span class=\"meta\">"
            + escape(meta) + "</span></div>" + session(e.steps()) + done(work(e.steps())) + body + actions(e, agent) + "</div></div>";
    }

    /**
     * A check's line: its verdict, the last lines of its output (open for a command run by hand) and,
     * when it failed, a button per agent that writes the message asking to fix it.
     */
    static String check(Entry e) {
        String text = e.text();
        int nl = text.indexOf('\n');
        String head = nl < 0 ? text : text.substring(0, nl);
        String rest = nl < 0 ? "" : text.substring(nl + 1);
        boolean failed = head.contains("❌"), late = head.contains("⏱");
        StringBuilder b = new StringBuilder("<div class=\"check-line " + (failed ? "fail" : late ? "late" : "pass") + "\" id=\"m" + e.seq() + "\">"
            + "<div class=\"marker\"><span>#" + e.seq() + " · " + verdict(head) + "</span></div>");
        if (!rest.isBlank())
            b.append("<details class=\"check-out\"").append(head.startsWith("Comanda ") ? " open" : "")
             .append("><summary>Ultimele linii</summary><pre>").append(escape(rest)).append("</pre></details>");
        if (failed) {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile(" · ieșirea: (.+)$").matcher(head);
            String file = m.find() ? " Ieșirea completă e în " + m.group(1) + "." : "";
            String what = head.startsWith("Verificare după #") ? "Verificarea de la #" + e.seq() + " pică." : "Comanda de la #" + e.seq() + " a eșuat.";
            b.append("<div class=\"acts\">");
            for (String a : ChatEngine.AGENTS)
                b.append("<button class=\"act review-btn\" data-text=\"")
                 .append(escape("@" + a + " " + what + file + " Găsește cauza și repar-o."))
                 .append("\">Trimite eroarea lui ").append(name(a)).append("</button>");
            b.append("</div>");
        }
        return b.append("</div>").toString();
    }

    /** The head of a check's line, its verdict ("✅ trece", "❌ pică (cod 1)") set apart so that it reads at a glance. */
    static String verdict(String head) {
        int at = head.indexOf("✅");
        if (at < 0) at = head.indexOf("❌");
        if (at < 0) at = head.indexOf("⏱");
        if (at < 0) return escape(head);
        int end = head.indexOf(" · ", at);
        if (end < 0) end = head.length();
        return escape(head.substring(0, at)) + "<b class=\"verdict\">" + escape(head.substring(at, end)) + "</b>"
            + escape(head.substring(end));
    }

    /** A message waiting in the queue, as a faded bubble with a button that takes it out. */
    public static String queued(ChatEngine.Queued q) {
        String to = q.recipients().size() > 1 ? "both" : q.recipients().get(0);
        String names = String.join(" și ", q.recipients().stream().map(ThreadHtml::name).toList());
        return "<div class=\"msg user queued\" id=\"q-" + q.id() + "\"><div class=\"meta\">în coadă · "
            + (q.starting() ? "pleacă acum" : "pleacă când e liber " + escape(names))
            + (q.starting() ? "" : " <button class=\"act unqueue\" data-id=\"" + q.id() + "\">✕ Scoate</button>")
            + "</div><div class=\"bubble\"><span class=\"to " + escape(to) + "\">@" + escape(to) + "</span> "
            + escape(q.text()) + "</div></div>";
    }

    /** Under an answer: its changes in the project (opens the diff) and a review by the other agent. */
    static String actions(Entry e, String agent) {
        ChatEngine.Changes ch = e.changes();
        if (ch == null && !e.ok()) return "";
        StringBuilder b = new StringBuilder("<div class=\"acts\">");
        // An answer in plan mode: approving writes the message that has the agent implement it.
        if (e.ok() && e.note() != null && e.note().startsWith(ChatEngine.PLAN))
            b.append("<button class=\"act review-btn approve\" data-text=\"")
             .append(escape("@" + agent + " Aprobat: implementează planul din răspunsul #" + e.seq() + "."))
             .append("\">Aprobă planul</button>");
        if (ch != null) {
            String label = "Modificări: " + ch.files() + (ch.files() == 1 ? " fișier" : " fișiere")
                + " · +" + ch.added() + " −" + ch.removed()
                + (ch.big().isEmpty() ? "" : " · " + ch.big().size() + (ch.big().size() == 1 ? " fișier mare" : " fișiere mari"))
                + (ch.reverted() ? " · anulate" : "");
            b.append("<button class=\"act diff-btn").append(ch.reverted() ? " reverted" : "").append("\" data-seq=\"")
             .append(e.seq()).append("\"").append(ch.overlap()
                 ? " title=\"Celălalt agent a lucrat în același timp: diff-ul poate include și modificările lui.\"" : "")
             .append(">").append(escape(label)).append(ch.overlap() ? " ⚠" : "").append("</button>");
            // Back to before the question: this turn's changes and every later turn's are undone.
            if (!ch.reverted() && e.replyTo() != null)
                b.append("<button class=\"act rewind-btn\" data-seq=\"").append(e.replyTo())
                 .append("\" title=\"Anulează, de la cel mai nou, modificările acestui tur și ale tuturor turelor de după\">↺ Revino înainte de #")
                 .append(e.replyTo()).append("</button>");
        }
        if (e.ok()) {
            String other = agent.equals("claude") ? "codex" : "claude";
            b.append("<button class=\"act review-btn\" data-text=\"").append(escape(reviewText(e, agent, other)))
             .append("\">Cere review lui ").append(name(other)).append("</button>");
        }
        return b.append("</div>").toString();
    }

    /** The message that asks the other agent to review an answer (and its changes, by git trees). */
    static String reviewText(Entry e, String agent, String other) {
        StringBuilder t = new StringBuilder("@" + other + " Fă review la răspunsul #" + e.seq() + " al lui " + name(agent)
            + " (la mesajul #" + e.replyTo() + ").");
        ChatEngine.Changes ch = e.changes();
        if (ch != null && !ch.reverted() && ch.file() != null) {
            t.append(" Verifică și modificările lui din proiect: diff-ul turului e în ").append(ch.file())
             .append(" (").append(ch.files()).append(ch.files() == 1 ? " fișier" : " fișiere").append(", +").append(ch.added())
             .append(" −").append(ch.removed()).append(").");
            if (!ch.big().isEmpty())
                t.append(" Fișiere mari create sau mărite de el, care nu sunt în diff: ").append(String.join(", ", ch.big())).append('.');
            if (ch.overlap()) t.append(" Ați lucrat în paralel, deci diff-ul poate include și modificări de-ale tale.");
        }
        t.append(" Spune ce e greșit, riscant sau lipsește; nu modifica fișierele.");
        return t.toString();
    }

    /** Shown lines of a diff before the files start folded. */
    static final int DIFF_OPEN_LINES = 600;

    /**
     * A turn's unified diff as HTML: one foldable block per file, added and removed lines colored,
     * and the button that undoes the turn's changes (not when already undone).
     */
    public static String diff(int seq, String unified, ChatEngine.Changes ch) {
        StringBuilder b = new StringBuilder("<div class=\"diff-box\" id=\"d-" + seq + "\"><div class=\"diff-head\">");
        if (ch != null && ch.overlap())
            b.append("<span class=\"warn\">⚠ Celălalt agent a lucrat în același timp: pot apărea și modificările lui.</span>");
        if (ch != null && !ch.big().isEmpty())
            b.append("<span class=\"warn\">Neincluse (fișiere mari, peste ").append(TurnGit.maxFile() / 1_000_000)
             .append(" MB): ").append(escape(String.join(", ", ch.big()))).append(". Nu apar în diff și nu se anulează.</span>");
        if (ch != null && !ch.reverted())
            b.append("<button class=\"act revert-btn\" data-seq=\"").append(seq).append("\">Anulează modificările</button>");
        else if (ch != null) b.append("<span class=\"dim\">Modificările acestui tur au fost anulate.</span>");
        b.append("</div>");
        List<String[]> files = new ArrayList<>();   // {name, lines}
        String name = null;
        StringBuilder lines = null;
        int total = 0;
        for (String l : unified.split("\n", -1)) {
            if (l.startsWith("diff --git ")) {
                if (name != null) files.add(new String[]{name, lines.toString()});
                String[] parts = l.substring(11).split(" b/", 2);
                name = parts.length == 2 ? parts[1] : l.substring(11);
                lines = new StringBuilder();
                continue;
            }
            if (lines == null || l.isEmpty()) continue;   // unified diff lines are never empty: only the end
            if (l.startsWith("index ") || l.startsWith("--- ") || l.startsWith("+++ ")) continue;
            String cls = l.startsWith("@@") ? "h" : l.startsWith("+") ? "a" : l.startsWith("-") ? "d"
                : l.startsWith("new file") || l.startsWith("deleted file") || l.startsWith("Binary") || l.startsWith("old mode")
                  || l.startsWith("new mode") || l.startsWith("similarity") || l.startsWith("…") ? "m" : "c";
            lines.append("<span class=\"").append(cls).append("\">").append(escape(l)).append("</span>");
            total++;
        }
        if (name != null) files.add(new String[]{name, lines.toString()});
        if (files.isEmpty()) b.append("<div class=\"dim\">Nicio diferență de afișat.</div>");
        for (String[] f : files) {
            int add = count(f[1], "<span class=\"a\">"), del = count(f[1], "<span class=\"d\">");
            b.append("<details class=\"dfile\"").append(total <= DIFF_OPEN_LINES ? " open" : "").append("><summary><span class=\"fn\">")
             .append(escape(f[0])).append("</span><span class=\"dn\"><span class=\"pa\">+").append(add)
             .append("</span> <span class=\"pd\">−").append(del).append("</span></span></summary><pre class=\"dlines\">")
             .append(f[1]).append("</pre></details>");
        }
        return b.append("</div>").toString();
    }

    /** The agents a user message went to, in column order (Claude left, Codex right). */
    static List<String> recipients(Entry e) {
        List<String> out = new ArrayList<>();
        for (String a : ChatEngine.AGENTS) if (("," + e.recipients() + ",").contains("," + a + ",")) out.add(a);
        if (out.isEmpty()) out.add(e.recipients());
        return out;
    }

    /**
     * Entries as one HTML block, each answer in the slot under its question (as the pages place them
     * one by one). An answer whose question is not among {@code entries} stands on its own.
     */
    public static String thread(List<Entry> entries) {
        Map<String, StringBuilder> slots = new LinkedHashMap<>();
        List<Object> parts = new ArrayList<>();   // String html, or a user entry whose slots fill later
        for (Entry e : entries) {
            if (e.isUser()) {
                for (String a : recipients(e)) slots.put(a + "-" + e.seq(), new StringBuilder());
                parts.add(e);
                continue;
            }
            StringBuilder slot = e.replyTo() == null ? null : slots.get(e.author() + "-" + e.replyTo());
            if (slot != null && slot.isEmpty()) slot.append(entry(e)); else parts.add(entry(e));
        }
        StringBuilder b = new StringBuilder();
        for (Object o : parts) {
            if (o instanceof String html) { b.append(html); continue; }
            Entry u = (Entry) o;
            String html = entry(u);
            for (String a : recipients(u)) {
                String id = "id=\"s-" + a + "-" + u.seq() + "\">";
                html = html.replace(id, id + slots.get(a + "-" + u.seq()));
            }
            b.append(html);
        }
        return b.toString();
    }

    private static int count(String s, String part) {
        int n = 0;
        for (int i = s.indexOf(part); i >= 0; i = s.indexOf(part, i + part.length())) n++;
        return n;
    }

    /** Kind of a step, as shown in front of it. */
    static String label(String kind) {
        return switch (kind) {
            case "read" -> "citește";
            case "edit" -> "editează";
            case "write" -> "scrie";
            case "delete" -> "șterge";
            case "run" -> "rulează";
            case "search" -> "caută";
            case "web" -> "web";
            case "agent" -> "subagent";
            case "plan" -> "plan";
            case "think" -> "gândește";
            case "note" -> "scrie";
            default -> "unealtă";
        };
    }

    static String steps(List<Step> steps, int from) {
        StringBuilder b = new StringBuilder("<ol class=\"steps\">");
        if (from > 0) b.append("<li class=\"more\">… încă ").append(from).append(from == 1 ? " pas" : " pași").append(" înainte</li>");
        for (int i = from; i < steps.size(); i++) {
            Step s = steps.get(i);
            b.append("<li class=\"").append(escape(s.kind())).append("\"><span class=\"k\">").append(label(s.kind()))
             .append("</span><span class=\"t\">").append(escape(s.text())).append("</span></li>");
        }
        return b.append("</ol>").toString();
    }

    /** The line that says the agent went on in a new session by itself; the journal it starts from opens under it. */
    static String session(List<Step> steps) {
        if (steps == null || steps.isEmpty() || !steps.get(0).kind().equals(ChatEngine.SESSION)) return "";
        String text = steps.get(0).text();
        int nl = text.indexOf('\n');
        return "<div class=\"renewed\"><div class=\"line\"><span>↻ " + escape(nl < 0 ? text : text.substring(0, nl)) + "</span></div>"
            + (nl < 0 ? "" : "<details><summary>Jurnalul din care pornește</summary><div class=\"md\">"
                + markdown(text.substring(nl + 1)) + "</div></details>") + "</div>";
    }

    /** The steps without that line. */
    private static List<Step> work(List<Step> steps) {
        return steps == null ? List.of() : steps.stream().filter(s -> !s.kind().equals(ChatEngine.SESSION)).toList();
    }

    /** The steps of a finished answer, folded: "12 pași" opens them. */
    static String done(List<Step> steps) {
        if (steps == null || steps.isEmpty()) return "";
        return "<details class=\"steps-done\"><summary>" + steps.size() + (steps.size() == 1 ? " pas" : " pași")
            + "</summary>" + steps(steps, 0) + "</details>";
    }

    private static String avatar(String agent) {
        return "<div class=\"av " + agent + "\">" + (agent.equals("claude") ? "C" : "X") + "</div>";
    }

    /** Steps shown live under a working agent: the last few. */
    static final int LIVE_STEPS = 6;

    /** "working" placeholder shown until an agent's answer arrives; the page counts the elapsed time. */
    public static String pending(String agent, int seq) {
        return pending(agent, seq, List.of());
    }

    /** The placeholder with the last steps the agent took so far. */
    public static String pending(String agent, int seq, List<Step> steps) {
        if (agent.equals(ChatEngine.CHECK)) {
            String what = steps.isEmpty() ? "verificare" : steps.get(0).text();
            return "<div class=\"marker pending check\" id=\"p-check-" + seq + "\" data-n=\"" + steps.size() + "\"><span>"
                + "<span class=\"dots\"><i></i><i></i><i></i></span> " + escape(what) + " · <span class=\"elapsed\">0:00</span></span></div>";
        }
        return "<div class=\"msg reply " + agent + " pending\" id=\"p-" + agent + "-" + seq + "\" data-n=\"" + steps.size() + "\">"
            + avatar(agent) + "<div class=\"body\"><div class=\"head\"><span class=\"name\">" + name(agent) + "</span>"
            + "<span class=\"dots\"><i></i><i></i><i></i></span><span class=\"meta\">lucrează la #" + seq
            + " · <span class=\"elapsed\">0:00</span></span></div>" + session(steps)
            + (work(steps).isEmpty() ? "" : steps(work(steps), Math.max(0, work(steps).size() - LIVE_STEPS))) + "</div></div>";
    }

    /** web/thread.js: how both pages place entries and working placeholders. */
    public static final String SCRIPT = resource("web/thread.js");

    static String resource(String name) {
        try (InputStream in = ThreadHtml.class.getResourceAsStream("/" + name)) {
            if (in == null) throw new IllegalStateException("lipsește resursa " + name);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The thread's style sheet (dark theme, bubbles, avatars, code boxes). */
    public static final String CSS = """
        :root { --bg:#0F1115; --fg:#E8EAF0; --dim:#8F96A6; --line:#222632; --line2:#2A2F3B; --code:#12151C;
                --claude:#F08A93; --codex:#8DB2F7; --both:#E0A84E; --user:#1E2330; --accent:#E0A84E; --err:#FF7A7A; --ok:#7FD1A0; }
        html,body { margin:0; background:var(--bg); color:var(--fg);
                    font:17px/1.6 "Adwaita Sans","Noto Sans","Inter","Segoe UI",sans-serif; overflow-x:hidden; }
        #log { max-width:900px; margin:0 auto; padding:24px 28px 32px; }
        .msg { margin:0 0 26px; }
        .user { display:flex; flex-direction:column; align-items:flex-end; }
        .user .meta { color:var(--dim); font-size:13px; margin-bottom:6px; }
        .plan-tag { color:#D9A84A; font-weight:600; }
        .act.approve { color:#D9A84A; border-color:#5A4A26; }
        .user.queued .bubble { opacity:.6; border:1px dashed var(--line2); }
        .user.queued .meta .act { padding:2px 8px; margin-left:6px; font-size:12px; }
        .bubble { max-width:78%; background:var(--user); border-radius:16px 16px 4px 16px; padding:11px 16px;
                  white-space:pre-wrap; overflow-wrap:anywhere; }
        .to { font-weight:600; } .to.claude { color:var(--claude); } .to.codex { color:var(--codex); } .to.both { color:var(--both); }
        .reply { display:flex; gap:14px; }
        .av { flex:0 0 34px; height:34px; border-radius:10px; color:#fff; font-weight:700; font-size:15px;
              display:flex; align-items:center; justify-content:center; margin-top:1px; }
        .av.claude { background:#B8343F; } .av.codex { background:#2C5BC4; }
        .body { flex:1; min-width:0; }
        .head { display:flex; flex-wrap:wrap; align-items:baseline; gap:10px; margin-bottom:4px; }
        .name { font-weight:600; } .claude .name { color:var(--claude); } .codex .name { color:var(--codex); }
        .head .meta { color:var(--dim); font-size:13px; }
        .pending .head { align-items:center; margin-top:5px; }
        .dots i { display:inline-block; width:6px; height:6px; border-radius:50%; margin-right:4px; }
        .claude .dots i { background:#E0656F; } .codex .dots i { background:#5B8EF0; }
        .dots i { opacity:.25; animation:pulse 1.2s ease-in-out infinite; }
        .dots i:nth-child(2) { animation-delay:.2s; } .dots i:nth-child(3) { animation-delay:.4s; }
        @keyframes pulse { 0%,80%,100% { opacity:.25; } 40% { opacity:1; } }
        .md { overflow-wrap:anywhere; }
        .md > :first-child { margin-top:0; } .md > :last-child { margin-bottom:0; }
        .md p, .md ul, .md ol { margin:0 0 12px; } .md li { margin:4px 0; } .md ul, .md ol { padding-left:24px; }
        .md h1,.md h2,.md h3,.md h4 { margin:18px 0 8px; line-height:1.3; font-weight:650; }
        .md h1 { font-size:22px; } .md h2 { font-size:20px; } .md h3 { font-size:18px; } .md h4 { font-size:17px; }
        .md code { font:14.5px/1.6 "JetBrains Mono","Fira Code","DejaVu Sans Mono",monospace; }
        .md :not(pre) > code { background:#1A1E27; padding:2px 6px; border-radius:5px; }
        .code { background:var(--code); border:1px solid var(--line); border-radius:12px; margin:0 0 14px; }
        .code-head { display:flex; align-items:center; justify-content:space-between; padding:4px 8px 4px 14px;
                     border-bottom:1px solid #1E222C; color:var(--dim); font-size:13px; }
        .code pre { margin:0; padding:14px 16px; overflow-x:auto; color:#D6D9E0; }
        .copy { font:13px "Adwaita Sans","Noto Sans",sans-serif; color:#C9CDD6; background:transparent; border:0;
                border-radius:6px; padding:5px 10px; cursor:pointer; }
        .copy:hover { background:#1E2330; color:#fff; }
        .md table { border-collapse:collapse; margin:0 0 14px; font-size:15.5px; display:block; overflow-x:auto; }
        .md th,.md td { padding:8px 14px; text-align:left; border-bottom:1px solid #1E222C; }
        .md th { color:#9AA1B1; font-weight:600; border-bottom-color:var(--line2); }
        .md a { color:var(--accent); }
        .md blockquote { border-left:3px solid var(--line2); margin:0 0 12px; padding-left:14px; color:#B4BAC6; }
        .md hr { border:0; border-top:1px solid var(--line); margin:16px 0; }
        .error { color:var(--err); font-weight:600; white-space:pre-wrap; }
        .marker { display:flex; align-items:center; gap:14px; color:var(--dim); font-size:13px; font-weight:500;
                  margin:4px 0 26px; text-align:center; }
        .marker::before, .marker::after { content:""; flex:1; height:1px; background:var(--line); }
        .empty { color:var(--dim); text-align:center; margin-top:90px; }
        .check-line { margin:4px 0 26px; }
        .check-line .marker { margin-bottom:8px; }
        .check-line .marker > span, .marker.pending > span { min-width:0; overflow-wrap:anywhere; }
        .marker > span { min-width:0; overflow-wrap:anywhere; white-space:pre-line; text-align:left; }
        .check-line.pass .marker { color:var(--ok); } .check-line.fail .marker { color:var(--err); }
        .check-line.pass .marker::before, .check-line.pass .marker::after { background:#2E5A40; }
        .check-line.fail .marker::before, .check-line.fail .marker::after { background:#6A2E33; }
        .check-line .verdict { font-weight:700; padding:1px 8px; border-radius:6px; white-space:nowrap; }
        .check-line.pass .verdict { background:#173524; color:#9BE3B5; }
        .check-line.fail .verdict { background:#3E1A1E; color:#FF9A9A; }
        .check-line.late .marker { color:#D9A84A; } .check-line.late .verdict { background:#3A2E14; color:#F0CB7E; }
        .check-out { margin:0 auto; max-width:900px; font-size:13px; color:#9AA1B1; }
        .check-out summary { cursor:pointer; text-align:center; }
        .check-out pre { white-space:pre-wrap; overflow-wrap:anywhere; background:#12151C; border:1px solid var(--line);
                         border-radius:10px; padding:10px 12px; margin:8px 0 0;
                         font:12.5px/1.5 "JetBrains Mono","Fira Code","DejaVu Sans Mono",monospace; color:#C9CDD6; }
        .check-line .acts { justify-content:center; }
        .check .dots i { background:#D9A84A; }
        .marker.pending .dots { display:inline-flex; vertical-align:middle; margin-right:4px; }
        .turn.pair { display:grid; grid-template-columns:minmax(0,1fr) minmax(0,1fr); gap:28px;
                     width:min(1320px, calc(100vw - 56px)); position:relative; left:50%; transform:translateX(-50%); }
        .turn.pair > .slot { min-width:0; }
        .turn.pair > .slot:empty { display:none; }
        .turn.pair > .slot:only-child, .turn.pair:has(> .slot:empty) > .slot { grid-column:1 / -1; }
        @media (max-width:1000px) { .turn.pair { display:block; width:auto; left:0; transform:none; } }
        .steps { list-style:none; margin:4px 0 2px; padding:0 0 0 2px; font-size:13.5px; line-height:1.55; color:#A3A9B7; }
        .steps li { display:flex; align-items:baseline; }
        .steps .t { flex:1; min-width:0; overflow-wrap:anywhere; }
        .steps li.think .t, .steps li.note .t { white-space:pre-wrap; }
        .steps li:last-child { color:#D7DAE2; }
        .steps .k { display:inline-block; flex:none; min-width:72px; margin-right:8px; color:#6F7687;
                    font:12px/1.55 "JetBrains Mono","Fira Code","DejaVu Sans Mono",monospace; }
        .steps .t { font:13px/1.55 "JetBrains Mono","Fira Code","DejaVu Sans Mono",monospace; }
        .steps li.think .t, .steps li.note .t, .steps li.plan .t { font:italic 13.5px/1.55 "Adwaita Sans","Noto Sans",sans-serif; }
        .steps li.more { color:#6F7687; font-style:italic; }
        .steps-done { margin:0 0 8px; }
        .renewed { margin:4px 0 10px; font-size:13px; }
        .renewed .line { display:flex; align-items:center; gap:12px; color:#7FC8A9; font-weight:600; }
        .renewed .line::before, .renewed .line::after { content:""; flex:1; height:1px; background:#7FC8A9; opacity:.4; }
        .renewed .line > span { min-width:0; overflow-wrap:anywhere; text-align:center; }
        .renewed summary { color:var(--dim); cursor:pointer; user-select:none; width:max-content; margin-top:4px; }
        .renewed .md { margin-top:6px; padding:8px 12px; border:1px solid var(--line); border-radius:10px; font-size:13.5px; }
        .steps-done summary { color:var(--dim); font-size:13px; cursor:pointer; user-select:none; width:max-content; }
        .steps-done summary:hover { color:var(--fg); }
        .steps-done[open] .steps { max-height:340px; overflow:auto; margin:6px 0 10px; padding:8px 12px;
                                  background:var(--code); border:1px solid var(--line); border-radius:10px; }
        .steps-done[open] .steps li { white-space:normal; overflow-wrap:anywhere; }
        .acts { display:flex; flex-wrap:wrap; gap:8px; margin-top:10px; }
        .act { font:13px "Adwaita Sans","Noto Sans",sans-serif; color:#B4BAC6; background:#161A22; border:1px solid var(--line2);
               border-radius:8px; padding:4px 10px; cursor:pointer; }
        .act:hover { color:#fff; background:#1E2330; }
        .act.diff-btn { color:#9FC79A; } .act.diff-btn.reverted { color:var(--dim); text-decoration:line-through; }
        .act.revert-btn { color:#FFB4B4; border-color:#5A2E2E; }
        .act.rewind-btn { color:#E6B8FF; border-color:#46305A; }
        .diff-box { margin-top:10px; border:1px solid var(--line); border-radius:10px; background:var(--code); overflow:hidden; }
        .diff-head { display:flex; flex-wrap:wrap; align-items:center; gap:10px; justify-content:flex-end; padding:8px 10px;
                     border-bottom:1px solid var(--line); font-size:13px; }
        .diff-head .warn { color:var(--accent); margin-right:auto; } .diff-head .dim, .diff-box > .dim { color:var(--dim); }
        .diff-box > .dim { padding:10px; font-size:13px; }
        .dfile + .dfile { border-top:1px solid var(--line); }
        .dfile summary { display:flex; gap:12px; justify-content:space-between; padding:7px 12px; cursor:pointer;
                         font:13px/1.5 "JetBrains Mono","Fira Code","DejaVu Sans Mono",monospace; color:#D6D9E0; }
        .dfile .fn { overflow-wrap:anywhere; } .dfile .dn { white-space:nowrap; }
        .pa { color:#7BD88F; } .pd { color:#FF8A8A; }
        .dlines { margin:0; padding:6px 0 10px; overflow-x:auto; font:12.5px/1.5 "JetBrains Mono","Fira Code","DejaVu Sans Mono",monospace; }
        .dlines span { display:block; padding:0 12px; white-space:pre; min-width:max-content; }
        .dlines .a { background:#16301E; color:#B6F0C2; } .dlines .d { background:#3A1C1F; color:#FFC2C2; }
        .dlines .h { color:#8DB2F7; background:#161C2C; } .dlines .m { color:var(--dim); font-style:italic; } .dlines .c { color:#AEB4C0; }
        ::selection { background:#3A4A6A; color:#fff; }
        """;

    private ThreadHtml() {}
}
