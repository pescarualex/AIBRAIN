package com.aibrain.desktop;

import com.aibrain.chat.ChatEngine.Entry;
import com.aibrain.chat.ThreadHtml;

/**
 * HTML for the Chat tab's WebView. Agent answers are Markdown (GitHub tables included);
 * raw HTML in them is escaped and link URLs sanitized, because the text comes from the
 * agents and is not trusted. User messages are shown as plain text.
 */
final class ChatHtml {

    static String markdown(String text) { return ThreadHtml.markdown(text); }

    static String escape(String s) { return ThreadHtml.escape(s); }

    static String name(String agent) { return ThreadHtml.name(agent); }

    /** One thread entry as an HTML block. */
    static String entry(Entry e) { return ThreadHtml.entry(e); }

    /** "working" placeholder shown until an agent's answer arrives; the page counts the elapsed time. */
    static String pending(String agent, int seq) { return ThreadHtml.pending(agent, seq); }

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
        """ + ThreadHtml.CSS + """
        </style></head><body><div id="log"></div><script>
        function decorate(root) {
          root.querySelectorAll('pre').forEach(function (pre) {
            if (pre.parentNode.className === 'code') return;
            var code = pre.querySelector('code'), lang = '';
            if (code) { var m = /language-(\\S+)/.exec(code.className); if (m) lang = m[1]; }
            var box = document.createElement('div'); box.className = 'code';
            var head = document.createElement('div'); head.className = 'code-head';
            var l = document.createElement('span'); l.textContent = lang;
            var b = document.createElement('button'); b.className = 'copy'; b.textContent = 'Copiază';
            b.onclick = function () { if (window.app) app.copy(code ? code.textContent : pre.textContent);
                                       b.textContent = 'Copiat'; setTimeout(function () { b.textContent = 'Copiază'; }, 1200); };
            head.appendChild(l); head.appendChild(b);
            pre.parentNode.insertBefore(box, pre); box.appendChild(head); box.appendChild(pre);
          });
        }
        // Elapsed time on the "working" placeholders.
        setInterval(function () {
          document.querySelectorAll('.pending .elapsed').forEach(function (el) {
            if (!el.dataset.t0) el.dataset.t0 = Date.now();
            var s = Math.floor((Date.now() - el.dataset.t0) / 1000);
            el.textContent = Math.floor(s / 60) + ':' + ('0' + s % 60).slice(-2);
          });
        }, 1000);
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
        // An entry that may already be shown (live updates race with this app's own turn): added once.
        // If its "working" placeholder is there it takes that place; otherwise it goes before the
        // placeholders still working, so they stay last.
        function upsert(id, ph, html) {
          var p = ph ? document.getElementById(ph) : null;
          if (document.getElementById(id)) { if (p) { p.remove(); repaint(); } return; }
          removeId('empty');
          // In order, placeholders kept at the bottom: the answer drops its own and goes above the rest.
          if (p) p.remove();
          var first = document.querySelector('#log .pending');
          if (!first) { add(html, false); return; }
          var stick = nearBottom();
          var t = document.createElement('div'); t.innerHTML = html;
          while (t.firstChild) { var n = t.firstChild; first.parentNode.insertBefore(n, first); if (n.nodeType === 1) decorate(n); }
          if (stick) window.scrollTo(0, document.body.scrollHeight);
          repaint();
        }
        // "Working" placeholders of turns started from the phone: shown while running, removed after.
        function remote(list) {
          var want = {};
          list.forEach(function (r) {
            want[r.id] = true;
            if (document.getElementById(r.id)) return;
            add(r.html, false);
            var n = document.getElementById(r.id);
            if (n) { n.classList.add('remote'); var el = n.querySelector('.elapsed'); if (el) el.dataset.t0 = Date.now() - r.ms; }
          });
          document.querySelectorAll('#log .pending.remote').forEach(function (n) { if (!want[n.id]) n.remove(); });
        }
        function clearLog(html) { var log = document.getElementById('log'); log.innerHTML = html || ''; decorate(log); repaint(); }
        document.addEventListener('click', function (e) {
          var a = e.target.closest ? e.target.closest('a') : null;
          if (a) { e.preventDefault(); if (window.app && a.href) app.open(a.href); }
        });
        </script></body></html>""";

    private ChatHtml() {}
}
