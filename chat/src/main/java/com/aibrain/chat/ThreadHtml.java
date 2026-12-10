package com.aibrain.chat;

import com.aibrain.chat.ChatEngine.Entry;
import org.commonmark.Extension;
import org.commonmark.ext.gfm.tables.TablesExtension;
import org.commonmark.parser.Parser;
import org.commonmark.renderer.html.HtmlRenderer;

import java.util.List;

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

    /** One thread entry as an HTML block. */
    public static String entry(Entry e) {
        if (e.isSystem())
            return "<div class=\"marker\" id=\"m" + e.seq() + "\"><span>#" + e.seq() + " · " + escape(e.text())
                + "</span></div>";
        if (e.isUser()) {
            String to = e.isBoth() ? "both" : e.recipients();
            return "<div class=\"msg user\" id=\"m" + e.seq() + "\"><div class=\"meta\">#" + e.seq() + " · tu</div>"
                + "<div class=\"bubble\"><span class=\"to " + escape(to) + "\">@" + escape(to) + "</span> "
                + escape(e.text()) + "</div></div>";
        }
        String agent = e.author().equals("claude") ? "claude" : "codex";
        String meta = "#" + e.seq() + (e.ok() ? " · răspuns la #" : " · EȘUAT la #") + e.replyTo()
            + (e.note() == null ? "" : " · " + e.note());
        String body = e.ok() ? "<div class=\"md\">" + markdown(e.text()) + "</div>"
                             : "<div class=\"error\">Eroare: " + escape(e.text()) + "</div>";
        return "<div class=\"msg reply " + agent + "\" id=\"m" + e.seq() + "\">" + avatar(agent)
            + "<div class=\"body\"><div class=\"head\"><span class=\"name\">" + name(agent) + "</span><span class=\"meta\">"
            + escape(meta) + "</span></div>" + body + "</div></div>";
    }

    private static String avatar(String agent) {
        return "<div class=\"av " + agent + "\">" + (agent.equals("claude") ? "C" : "X") + "</div>";
    }

    /** "working" placeholder shown until an agent's answer arrives; the page counts the elapsed time. */
    public static String pending(String agent, int seq) {
        return "<div class=\"msg reply " + agent + " pending\" id=\"p-" + agent + "-" + seq + "\">" + avatar(agent)
            + "<div class=\"body\"><div class=\"head\"><span class=\"name\">" + name(agent) + "</span>"
            + "<span class=\"dots\"><i></i><i></i><i></i></span><span class=\"meta\">lucrează la #" + seq
            + " · <span class=\"elapsed\">0:00</span></span></div></div></div>";
    }

    /** The thread's style sheet (dark theme, bubbles, avatars, code boxes). */
    public static final String CSS = """
        :root { --bg:#0F1115; --fg:#E8EAF0; --dim:#8F96A6; --line:#222632; --line2:#2A2F3B; --code:#12151C;
                --claude:#F08A93; --codex:#8DB2F7; --both:#E0A84E; --user:#1E2330; --accent:#E0A84E; --err:#FF7A7A; }
        html,body { margin:0; background:var(--bg); color:var(--fg);
                    font:17px/1.6 "Adwaita Sans","Noto Sans","Inter","Segoe UI",sans-serif; }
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
        ::selection { background:#3A4A6A; color:#fff; }
        """;

    private ThreadHtml() {}
}
