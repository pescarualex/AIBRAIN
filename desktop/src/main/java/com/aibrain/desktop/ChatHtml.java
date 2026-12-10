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

    /** "working" placeholder with the agent's latest steps; the page counts the elapsed time. */
    static String pending(String agent, int seq, java.util.List<com.aibrain.chat.ChatEngine.Step> steps) {
        return ThreadHtml.pending(agent, seq, steps);
    }

    /** Entries with each answer under its question (side by side for @both on a wide window). */
    static String thread(java.util.List<Entry> entries) { return ThreadHtml.thread(entries); }

    /** A turn's diff as HTML (files, colored lines, the undo button). */
    static String diff(int seq, String unified, com.aibrain.chat.ChatEngine.Changes ch) {
        return ThreadHtml.diff(seq, unified, ch);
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
        """ + ThreadHtml.CSS + """
        </style></head><body><div id="log"></div><script>
        """ + ThreadHtml.SCRIPT + """
        function decorate(root) {
          root.querySelectorAll('pre').forEach(function (pre) {
            if (pre.parentNode.className === 'code' || pre.className === 'dlines') return;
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
        function nearBottom() { return window.innerHeight + window.scrollY >= document.body.scrollHeight - 120; }
        function toBottom() { window.scrollTo(0, document.body.scrollHeight); }
        function add(html, force) {
          var stick = force || nearBottom();
          var t = document.createElement('div'); t.innerHTML = html;
          while (t.firstChild) { var n = t.firstChild; document.getElementById('log').appendChild(n); if (n.nodeType === 1) decorate(n); }
          if (stick) toBottom();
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
        // An entry shown once (live updates race with this tab's own turn): an answer goes into the
        // slot under its question, in place of its "working" placeholder (thread.js).
        function upsert(seq, replyTo, author, html, force) {
          var stick = force || nearBottom();
          var e = document.getElementById('empty'); if (e) e.remove();
          if (!AIBRAIN.placeEntry(document.getElementById('log'), html, seq, replyTo, author, decorate)) return;
          if (stick) toBottom();
          repaint();
        }
        // One working agent now (this tab's own turn, as soon as it starts).
        function pending(r) {
          var stick = nearBottom();
          AIBRAIN.placePending(document.getElementById('log'), r, decorate);
          if (stick) toBottom();
          repaint();
        }
        // All working agents (this tab or the phone) with their steps; finished ones lose their placeholder.
        function running(list) {
          var log = document.getElementById('log'), before = log.innerHTML.length, stick = nearBottom();
          AIBRAIN.syncRunning(log, list, decorate);
          if (log.innerHTML.length === before) return;
          if (stick) toBottom();
          repaint();
        }
        // The messages waiting in the queue, at the end of the thread.
        function queued(list) {
          var log = document.getElementById('log'), before = log.innerHTML.length, stick = nearBottom();
          AIBRAIN.syncQueued(log, list, decorate);
          if (log.innerHTML.length === before) return;
          if (stick) toBottom();
          repaint();
        }
        function clearLog(html) { var log = document.getElementById('log'); log.innerHTML = html || ''; decorate(log); repaint(); }
        document.addEventListener('click', function (e) {
          var a = e.target.closest ? e.target.closest('a') : null;
          if (a) { e.preventDefault(); if (window.app && a.href) app.open(a.href); return; }
          // Under an answer: its changes (diff, undo) and a review by the other agent (ChatPane.Bridge).
          var b = e.target.closest ? e.target.closest('button.act') : null;
          if (!b || !window.app) return;
          var log = document.getElementById('log');
          if (b.classList.contains('review-btn')) app.review(b.getAttribute('data-text'));
          else if (b.classList.contains('diff-btn')) {
            if (AIBRAIN.diffOpen(log, b.getAttribute('data-seq'))) { AIBRAIN.toggleDiff(log, b.getAttribute('data-seq')); repaint(); }
            else app.diff(b.getAttribute('data-seq'));
          }
          else if (b.classList.contains('revert-btn')) app.revert(b.getAttribute('data-seq'));
          else if (b.classList.contains('unqueue')) app.unqueue(b.getAttribute('data-id'));
          else if (b.classList.contains('rewind-btn')) app.rewind(b.getAttribute('data-seq'));
        });
        function showDiff(seq, html) {
          var log = document.getElementById('log');
          if (!AIBRAIN.diffOpen(log, seq)) AIBRAIN.toggleDiff(log, seq, html, decorate);
          repaint();
        }
        function reverted(seq) { AIBRAIN.markReverted(document.getElementById('log'), seq); repaint(); }
        </script></body></html>""";

    private ChatHtml() {}
}
