package com.aibrain.desktop;

import com.aibrain.chat.ChatEngine.Entry;
import org.commonmark.Extension;
import org.commonmark.ext.gfm.tables.TablesExtension;
import org.commonmark.parser.Parser;
import org.commonmark.renderer.html.HtmlRenderer;

import java.util.List;

/**
 * HTML for the Chat tab's WebView. Agent answers are Markdown (GitHub tables included);
 * raw HTML in them is escaped and link URLs sanitized, because the text comes from the
 * agents and is not trusted. User messages are shown as plain text.
 */
final class ChatHtml {

    private static final List<Extension> EXT = List.of(TablesExtension.create());
    private static final Parser PARSER = Parser.builder().extensions(EXT).build();
    private static final HtmlRenderer RENDERER = HtmlRenderer.builder().extensions(EXT)
        .escapeHtml(true).sanitizeUrls(true).softbreak("<br>").build();   // chat style: a newline is a line break

    static String markdown(String text) {
        return RENDERER.render(PARSER.parse(text == null ? "" : text));
    }

    static String escape(String s) {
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

    static String name(String agent) {
        return agent.equals("claude") ? "Claude" : agent.equals("codex") ? "Codex" : agent;
    }

    /** One thread entry as an HTML block. */
    static String entry(Entry e) {
        if (e.isSystem())
            return "<div class=\"marker\" id=\"m" + e.seq() + "\">#" + e.seq() + " " + escape(e.text()) + "</div>";
        if (e.isUser()) {
            String to = e.isBoth() ? "Claude + Codex" : name(e.recipients());
            return "<div class=\"msg user\" id=\"m" + e.seq() + "\"><div class=\"meta\">#" + e.seq() + " · tu → "
                + escape(to) + "</div><div class=\"text\">" + escape(e.text()) + "</div></div>";
        }
        String agent = e.author().equals("claude") ? "claude" : "codex";
        String head = "#" + e.seq() + " " + name(agent) + (e.ok() ? " · răspuns la #" : " · EȘUAT la #") + e.replyTo()
            + (e.note() == null ? "" : " · " + e.note());
        String body = e.ok() ? "<div class=\"md\">" + markdown(e.text()) + "</div>"
                             : "<div class=\"error\">Eroare: " + escape(e.text()) + "</div>";
        return "<div class=\"msg reply " + agent + "\" id=\"m" + e.seq() + "\"><div class=\"head " + agent + "\">"
            + escape(head) + "</div>" + body + "</div>";
    }

    /** "working" placeholder shown until an agent's answer arrives. */
    static String pending(String agent, int seq) {
        return "<div class=\"msg reply " + agent + " pending\" id=\"p-" + agent + "-" + seq + "\"><div class=\"head "
            + agent + "\">" + name(agent) + " lucrează la #" + seq + "…</div></div>";
    }

    /** A JavaScript string literal. */
    static String js(String s) {
        StringBuilder b = new StringBuilder("'");
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            switch (ch) {
                case '\'' -> b.append("\\'");
                case '\\' -> b.append("\\\\");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                case ' ' -> b.append("\\u2028");
                case ' ' -> b.append("\\u2029");
                case '<' -> b.append("\\x3c");   // never closes a <script> by accident
                default -> b.append(ch);
            }
        }
        return b.append('\'').toString();
    }

    static final String PAGE = """
        <!doctype html><html><head><meta charset="utf-8"><style>
        :root { --bg:#0e1014; --fg:#e7e9ef; --dim:#8a909f; --border:#242933; --code:#151922;
                --claude:#5c1018; --codex:#0f2a5c; --user:#1b2130; --accent:#d2a24c; --err:#ff5c5c; }
        html,body { margin:0; background:var(--bg); color:var(--fg);
                    font:16px/1.55 "Inter","Cantarell","Segoe UI",sans-serif; }
        #log { padding:16px 22px 28px; }
        .msg { margin:14px 0; border:1px solid var(--border); border-radius:9px; overflow:hidden; }
        .user { margin-left:18%; background:var(--user); }
        .user .meta { color:var(--dim); font-size:13px; padding:7px 12px 0; }
        .user .text { white-space:pre-wrap; padding:4px 12px 10px; }
        .head { color:#fff; font-weight:700; font-size:14px; padding:6px 12px; }
        .head.claude { background:var(--claude); } .head.codex { background:var(--codex); }
        .reply { margin-right:6%; }
        .md { padding:2px 14px 6px; overflow-wrap:anywhere; }
        .md pre { position:relative; background:var(--code); border:1px solid var(--border); border-radius:7px;
                  padding:10px 12px; overflow-x:auto; }
        .md code { font:14px/1.45 "JetBrains Mono","Fira Code","DejaVu Sans Mono",monospace; }
        .md :not(pre) > code { background:var(--code); padding:1px 5px; border-radius:4px; }
        .md table { border-collapse:collapse; margin:8px 0; }
        .md th,.md td { border:1px solid var(--border); padding:5px 9px; text-align:left; }
        .md th { background:#171b23; }
        .md a { color:var(--accent); }
        .md blockquote { border-left:3px solid var(--border); margin:6px 0; padding-left:12px; color:var(--dim); }
        .copy { position:absolute; top:6px; right:6px; font-size:12px; color:var(--dim); background:#1d2230;
                border:1px solid var(--border); border-radius:5px; padding:2px 8px; cursor:pointer; }
        .copy:hover { color:var(--fg); }
        .error { color:var(--err); font-weight:700; white-space:pre-wrap; padding:8px 14px 10px; }
        .marker { text-align:center; color:var(--accent); font-size:13px; margin:18px 0; }
        .pending .head { opacity:.75; }
        .empty { color:var(--dim); text-align:center; margin-top:80px; }
        </style></head><body><div id="log"></div><script>
        function decorate(root) {
          root.querySelectorAll('pre').forEach(function (pre) {
            if (pre.querySelector('.copy')) return;
            var b = document.createElement('button'); b.className = 'copy'; b.textContent = 'Copiază';
            b.onclick = function () { if (window.app) app.copy(pre.querySelector('code') ? pre.querySelector('code').textContent : pre.textContent);
                                       b.textContent = 'Copiat'; setTimeout(function () { b.textContent = 'Copiază'; }, 1200); };
            pre.appendChild(b);
          });
        }
        function nearBottom() { return window.innerHeight + window.scrollY >= document.body.scrollHeight - 120; }
        function add(html, force) {
          var stick = force || nearBottom();
          var t = document.createElement('div'); t.innerHTML = html;
          while (t.firstChild) { var n = t.firstChild; document.getElementById('log').appendChild(n); if (n.nodeType === 1) decorate(n); }
          if (stick) window.scrollTo(0, document.body.scrollHeight);
          repaint();
        }
        // JavaFX WebView can leave stale or blank areas where the DOM changed. Force a full
        // relayout and repaint, keeping the scroll position; once now and once after layout settles.
        function repaintNow() {
          var y = window.scrollY, log = document.getElementById('log');
          log.style.display = 'none'; void log.offsetHeight; log.style.display = '';
          window.scrollTo(0, y);
        }
        function repaint() { repaintNow(); setTimeout(repaintNow, 60); }
        function removeId(id) { var n = document.getElementById(id); if (n) n.remove(); repaint(); }
        // Put an answer where its "working" placeholder is, so nothing jumps; append if there is none.
        function replaceId(id, html) {
          var old = document.getElementById(id);
          if (!old) { add(html, false); return; }
          var stick = nearBottom();
          var t = document.createElement('div'); t.innerHTML = html;
          while (t.firstChild) { var n = t.firstChild; old.parentNode.insertBefore(n, old); if (n.nodeType === 1) decorate(n); }
          old.remove();
          if (stick) window.scrollTo(0, document.body.scrollHeight);
          repaint();
        }
        function clearLog(html) { document.getElementById('log').innerHTML = html || ''; }
        document.addEventListener('click', function (e) {
          var a = e.target.closest ? e.target.closest('a') : null;
          if (a) { e.preventDefault(); if (window.app && a.href) app.open(a.href); }
        });
        </script></body></html>""";

    private ChatHtml() {}
}
