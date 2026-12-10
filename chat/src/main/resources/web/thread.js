// Where entries and "working" placeholders go in the thread. Shared by the web page (served as
// /thread.js) and the desktop Chat tab (inlined in its WebView page), so both show the same thing.
//
// A user message comes with a block of slots under it, one per recipient (s-<agent>-<seq>); an
// answer and, while the agent works, its placeholder (p-<agent>-<seq>) go into that slot. With
// @both the two slots stand side by side on a wide screen. Entries without a slot are appended.
var AIBRAIN = (function () {
  'use strict';

  function find(root, id) {
    return root.ownerDocument && root.isConnected ? root.ownerDocument.getElementById(id) : root.querySelector('#' + id);
  }

  function build(html, prepare) {
    var t = document.createElement('div');
    t.innerHTML = html;
    var out = [];
    while (t.firstChild) { var n = t.firstChild; t.removeChild(n); out.push(n); }
    if (prepare) out.forEach(function (n) { if (n.nodeType === 1) prepare(n); });
    return out;
  }

  function answered(slot) { return !!(slot && slot.querySelector('.reply:not(.pending)')); }

  /** Place one entry once; returns false when it is already shown. */
  function placeEntry(log, html, seq, replyTo, author, prepare) {
    if (find(log, 'm' + seq)) return false;
    var slot = replyTo != null ? find(log, 's-' + author + '-' + replyTo) : null;
    var nodes = build(html, prepare);
    if (slot && !answered(slot)) {
      while (slot.firstChild) slot.removeChild(slot.firstChild);   // its placeholder
      nodes.forEach(function (n) { slot.appendChild(n); });
    } else {
      var p = replyTo != null ? find(log, 'p-' + author + '-' + replyTo) : null;
      if (p) p.remove();
      nodes.forEach(function (n) { log.appendChild(n); });
    }
    // An undo line (from any screen): the answer it undid shows it too.
    nodes.forEach(function (n) {
      var r = n.getAttribute && n.getAttribute('data-reverts');
      if (r) r.split(' ').forEach(function (s) { markReverted(log, s); });
    });
    return true;
  }

  function clock(ms) {
    var s = Math.max(0, Math.floor(ms / 1000));
    return Math.floor(s / 60) + ':' + ('0' + (s % 60)).slice(-2);
  }

  /**
   * Show or refresh the placeholder of one working agent: r = {agent, seq, ms, n, html}, n being
   * the number of steps (the placeholder is rebuilt only when it changes).
   */
  function placePending(log, r, prepare) {
    var id = 'p-' + r.agent + '-' + r.seq;
    var slot = find(log, 's-' + r.agent + '-' + r.seq);
    if (answered(slot)) return;
    var old = find(log, id);
    if (old && old.getAttribute('data-n') === String(r.n)) return;
    var el = build(r.html, prepare)[0];
    var t0 = Date.now() - (r.ms || 0);
    var els = el.querySelectorAll('.elapsed');
    for (var i = 0; i < els.length; i++) { els[i].setAttribute('data-t0', t0); els[i].textContent = clock(r.ms || 0); }
    if (old) old.parentNode.replaceChild(el, old);
    else if (slot) slot.appendChild(el);
    else log.appendChild(el);
  }

  /** The working agents now: placeholders for them, none left for agents that finished. */
  function syncRunning(log, list, prepare) {
    var want = {};
    list.forEach(function (r) { want['p-' + r.agent + '-' + r.seq] = true; placePending(log, r, prepare); });
    var ps = log.querySelectorAll('.pending');
    for (var i = 0; i < ps.length; i++) if (!want[ps[i].id]) ps[i].remove();
  }

  /** Open the diff of answer #seq under its buttons, or close it when open; true when it opened. */
  function toggleDiff(log, seq, html, prepare) {
    var box = find(log, 'd-' + seq);
    if (box) { box.remove(); return false; }
    var m = find(log, 'm' + seq);
    var acts = m && m.querySelector('.acts');
    if (!acts) return false;
    acts.parentNode.insertBefore(build(html, prepare)[0], acts.nextSibling);
    return true;
  }

  function diffOpen(log, seq) { return !!find(log, 'd-' + seq); }

  /** After the turn's changes were undone: the button says so, the diff box too. */
  function markReverted(log, seq) {
    var m = find(log, 'm' + seq);
    var btn = m && m.querySelector('.diff-btn');
    if (btn && !btn.classList.contains('reverted')) {
      btn.classList.add('reverted');
      btn.textContent = btn.textContent.replace(/ \u26a0$/, '') + ' · anulate';
    }
    // Nothing left to undo there.
    var gone = m ? m.querySelectorAll('.revert-btn, .rewind-btn') : [];
    for (var i = 0; i < gone.length; i++) gone[i].remove();
    var box = find(log, 'd-' + seq);
    var head = box && box.querySelector('.diff-head');
    if (head) head.innerHTML = '<span class="dim">Modificările acestui tur au fost anulate.</span>';
  }

  /** Elapsed time on the placeholders, once a second. */
  function tick() {
    var els = document.querySelectorAll('.pending .elapsed');
    for (var i = 0; i < els.length; i++) {
      var t0 = Number(els[i].getAttribute('data-t0'));
      if (!t0) { t0 = Date.now(); els[i].setAttribute('data-t0', t0); }
      els[i].textContent = clock(Date.now() - t0);
    }
  }
  setInterval(tick, 1000);

  /** The waiting messages (q = [{id, html}]): at the end of the thread, in order; gone ones removed. */
  function syncQueued(log, q, prepare) {
    var want = {};
    q.forEach(function (m) {
      want['q-' + m.id] = true;
      var el = find(log, 'q-' + m.id);
      var fresh = build(m.html, prepare)[0];
      if (!el || el.outerHTML !== fresh.outerHTML) { if (el) el.remove(); el = fresh; }
      log.appendChild(el);
    });
    var qs = log.querySelectorAll('.queued');
    for (var i = 0; i < qs.length; i++) if (!want[qs[i].id]) qs[i].remove();
  }

  return { placeEntry: placeEntry, placePending: placePending, syncRunning: syncRunning, syncQueued: syncQueued, clock: clock,
           toggleDiff: toggleDiff, diffOpen: diffOpen, markReverted: markReverted };
})();
