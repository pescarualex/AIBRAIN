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
        if (e.isSystem())
            return "<div class=\"marker\" id=\"m" + e.seq() + "\"><span>#" + e.seq() + " · " + escape(e.text())
                + "</span></div>";
        if (e.isUser()) {
            String to = e.isBoth() ? "both" : e.recipients();
            StringBuilder b = new StringBuilder("<div class=\"msg user\" id=\"m" + e.seq() + "\"><div class=\"meta\">#" + e.seq()
                + " · tu</div><div class=\"bubble\"><span class=\"to " + escape(to) + "\">@" + escape(to) + "</span> "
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
            + escape(meta) + "</span></div>" + done(e.steps()) + body + "</div></div>";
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
        return "<div class=\"msg reply " + agent + " pending\" id=\"p-" + agent + "-" + seq + "\" data-n=\"" + steps.size() + "\">"
            + avatar(agent) + "<div class=\"body\"><div class=\"head\"><span class=\"name\">" + name(agent) + "</span>"
            + "<span class=\"dots\"><i></i><i></i><i></i></span><span class=\"meta\">lucrează la #" + seq
            + " · <span class=\"elapsed\">0:00</span></span></div>"
            + (steps.isEmpty() ? "" : steps(steps, Math.max(0, steps.size() - LIVE_STEPS))) + "</div></div>";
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
                --claude:#F08A93; --codex:#8DB2F7; --both:#E0A84E; --user:#1E2330; --accent:#E0A84E; --err:#FF7A7A; }
        html,body { margin:0; background:var(--bg); color:var(--fg);
                    font:17px/1.6 "Adwaita Sans","Noto Sans","Inter","Segoe UI",sans-serif; overflow-x:hidden; }
        #log { max-width:900px; margin:0 auto; padding:24px 28px 32px; }
        .msg { margin:0 0 26px; }
        .user { display:flex; flex-direction:column; align-items:flex-end; }
        .user .meta { color:var(--dim); font-size:13px; margin-bottom:6px; }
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
        .turn.pair { display:grid; grid-template-columns:minmax(0,1fr) minmax(0,1fr); gap:28px;
                     width:min(1320px, calc(100vw - 56px)); position:relative; left:50%; transform:translateX(-50%); }
        .turn.pair > .slot { min-width:0; }
        .turn.pair > .slot:empty { display:none; }
        .turn.pair > .slot:only-child, .turn.pair:has(> .slot:empty) > .slot { grid-column:1 / -1; }
        @media (max-width:1000px) { .turn.pair { display:block; width:auto; left:0; transform:none; } }
        .steps { list-style:none; margin:4px 0 2px; padding:0 0 0 2px; font-size:13.5px; line-height:1.55; color:#A3A9B7; }
        .steps li { white-space:nowrap; overflow:hidden; text-overflow:ellipsis; }
        .steps li:last-child { color:#D7DAE2; }
        .steps .k { display:inline-block; min-width:72px; margin-right:8px; color:#6F7687;
                    font:12px/1.55 "JetBrains Mono","Fira Code","DejaVu Sans Mono",monospace; }
        .steps .t { font:13px/1.55 "JetBrains Mono","Fira Code","DejaVu Sans Mono",monospace; }
        .steps li.think .t, .steps li.note .t, .steps li.plan .t { font:italic 13.5px/1.55 "Adwaita Sans","Noto Sans",sans-serif; }
        .steps li.more { color:#6F7687; font-style:italic; }
        .steps-done { margin:0 0 8px; }
        .steps-done summary { color:var(--dim); font-size:13px; cursor:pointer; user-select:none; width:max-content; }
        .steps-done summary:hover { color:var(--fg); }
        .steps-done[open] .steps { max-height:340px; overflow:auto; margin:6px 0 10px; padding:8px 12px;
                                  background:var(--code); border:1px solid var(--line); border-radius:10px; }
        .steps-done[open] .steps li { white-space:normal; overflow-wrap:anywhere; }
        ::selection { background:#3A4A6A; color:#fff; }
        """;

    private ThreadHtml() {}
}
