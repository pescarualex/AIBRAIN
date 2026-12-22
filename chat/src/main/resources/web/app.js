// AIBRAIN web chat: the thread of a project, served by `aibrain-chat --serve`.
// The server renders every entry to safe HTML (agent Markdown escaped); this page only places it.
'use strict';

const $ = (id) => document.getElementById(id);
const log = $('log'), main = $('main'), input = $('input'), send = $('send'), stopBtn = $('stopBtn'), hint = $('hint');
const touch = matchMedia('(pointer: coarse)').matches;

const S = {
  root: null,     // project root of the open thread
  last: 0,        // highest seq shown
  first: null,    // lowest seq shown (for "older")
  sig: '',        // running-agents signature from the server
  gen: 0,         // bumps on every thread switch / poll restart; stale loops stop
  busy: false,
  topic: '',   // '' = the project's main thread
  key: null,   // root, or root + '\n' + topic: the select's value, the saved choice, the draft
};

const tkey = (root, topic) => (topic ? root + '\n' + topic : root);
function splitKey(key) {
  const i = key.indexOf('\n');
  return i < 0 ? [key, ''] : [key.slice(0, i), key.slice(i + 1)];
}

// ------------------------------------------------------------------ server

async function api(path, body) {
  const opts = body === undefined ? {} : {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', 'X-AIBRAIN': '1' },
    body: JSON.stringify(body),
  };
  opts.credentials = 'same-origin';
  const r = await fetch(path, opts);
  let data = null;
  try { data = await r.json(); } catch (e) { /* not JSON */ }
  if (r.status === 401) { location.reload(); throw new Error('neautentificat'); }
  if (!r.ok) { const e = new Error((data && data.error) || ('HTTP ' + r.status)); e.status = r.status; throw e; }
  return data;
}

const q = (o) => Object.entries(o).map(([k, v]) => k + '=' + encodeURIComponent(v)).join('&');
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

// ------------------------------------------------------------------ thread

function nearBottom() { return main.scrollTop + main.clientHeight >= main.scrollHeight - 140; }
function toBottom() { main.scrollTop = main.scrollHeight; }

// Links open outside the app, code blocks get a copy button.
function prepare(el) {
  el.querySelectorAll('a[href]').forEach((a) => { a.target = '_blank'; a.rel = 'noopener noreferrer'; });
  el.querySelectorAll('pre:not(.dlines)').forEach(codeBox);
}

function codeBox(pre) {
  const code = pre.querySelector('code');
  const m = code && /language-(\S+)/.exec(code.className);
  const box = document.createElement('div'); box.className = 'code';
  const head = document.createElement('div'); head.className = 'code-head';
  const lang = document.createElement('span'); lang.textContent = m ? m[1] : '';
  const b = document.createElement('button'); b.className = 'copy'; b.textContent = 'Copiază';
  b.addEventListener('click', () => {
    copy((code || pre).textContent);
    b.textContent = 'Copiat'; setTimeout(() => { b.textContent = 'Copiază'; }, 1200);
  });
  head.append(lang, b);
  pre.replaceWith(box); box.append(head, pre);
}

// The clipboard API needs HTTPS; over plain HTTP (Tailscale) fall back to a selection copy.
function copy(text) {
  if (navigator.clipboard && window.isSecureContext) { navigator.clipboard.writeText(text).catch(() => fallbackCopy(text)); return; }
  fallbackCopy(text);
}
function fallbackCopy(text) {
  const t = document.createElement('textarea');
  t.value = text; t.setAttribute('readonly', ''); t.style.position = 'fixed'; t.style.opacity = '0';
  document.body.appendChild(t); t.select();
  try { document.execCommand('copy'); } catch (e) { /* nothing more to try */ }
  t.remove();
}

// An answer goes under its question (thread.js), so agents finishing out of order keep the thread readable.
function addEntry(e) {
  if (!e.seq) return;
  AIBRAIN.placeEntry(log, e.html, e.seq, e.replyTo, e.author, prepare);
  S.last = Math.max(S.last, e.seq);
  if (S.first == null || e.seq < S.first) S.first = e.seq;
}

// Working agents and what they have done so far.
function setRunning(running) {
  AIBRAIN.syncRunning(log, running.map((r) => ({ agent: r.agent, seq: r.seq, ms: r.elapsedMs, n: r.n, html: r.html })), prepare);
  setBusy(running.length > 0);
}

// While agents work, Stop appears next to Trimite: the agent that is free can still get a message.
function setBusy(b) {
  S.busy = b;
  stopBtn.hidden = !b;
}

// ------------------------------------------------------------------ the topic thread's branch

async function refreshBranch() {
  const bar = $('branch');
  if (!S.topic) { bar.hidden = true; return; }
  try {
    const b = await api('/api/branch?' + q({ root: S.root, topic: S.topic }));
    if (!b.branch) { bar.hidden = true; return; }
    bar.hidden = false;
    $('branchInfo').textContent = '⎇ ' + b.branch + ' · ' + (b.dirty ? b.dirty + ' fișiere necomise' : 'tot e comis')
      + ' · ' + b.ahead + ' commit-uri peste ' + b.base + (b.behind ? ', ' + b.behind + ' în urmă' : '');
    $('updateBtn').textContent = 'Aduce ' + b.base;
    $('mergeBtn').textContent = 'Merge în ' + b.base;
    $('commitBtn').disabled = !b.dirty;
    $('updateBtn').disabled = !b.behind || b.dirty > 0;
    $('mergeBtn').disabled = !b.ahead || b.dirty > 0;
  } catch (e) { bar.hidden = true; }
}

async function gitAction(path, body) {
  try {
    const r = await api(path, Object.assign({ root: S.root, topic: S.topic }, body || {}));
    showHint(r.message, false);
  } catch (e) { showHint(e.message, true); }
  refreshBranch();
}

$('commitBtn').addEventListener('click', () => {
  const m = (prompt('Mesajul commit-ului:', S.topic) || '').trim();
  if (m) gitAction('/api/commit', { message: m });
});
$('updateBtn').addEventListener('click', () => gitAction('/api/update'));
$('mergeBtn').addEventListener('click', () => {
  if (confirm($('mergeBtn').textContent + '? Se face în proiectul principal.')) gitAction('/api/merge');
});

function apply(r) {
  const stick = nearBottom();
  const opt = [...$('proj').options].find((o) => o.value === S.key);
  if (opt && r.count != null) opt.textContent = opt.textContent.replace(/ · \d+ mesaje$/, '') + ' · ' + r.count + ' mesaje';
  for (const e of r.entries) addEntry(e);
  if (r.entries.length) refreshBranch();   // a turn or a git line: the branch may have changed
  S.sig = r.sig;
  setRunning(r.running);
  AIBRAIN.syncQueued(log, r.queued || [], prepare);
  if (!(r.queued || []).length) clearQueuedHint();
  renderUsage(r.usage, r.kpis || [], r.journal || [], r.router, r.memory);
  if (stick) toBottom();
  if (!log.children.length) log.innerHTML = '<div class="empty">Niciun mesaj încă. Începe cu @claude, @codex sau @both.</div>';
  else { const empty = log.querySelector('.empty'); if (empty && log.children.length > 1) empty.remove(); }
}

async function openThread(key) {
  const gen = ++S.gen;
  [S.root, S.topic] = splitKey(key);
  S.key = key; S.last = 0; S.first = null; S.sig = '';
  localStorage.setItem('aibrain.root', key);
  log.innerHTML = '';
  input.value = localStorage.getItem('aibrain.draft.' + key) || '';
  grow(); updateHint();
  try {
    const r = await api('/api/thread?' + q({ root: S.root, topic: S.topic }));
    if (gen !== S.gen) return;
    apply(r);
    refreshBranch();
    $('older').classList.toggle('show', S.first != null && S.first > 1);
    toBottom();
    setTimeout(toBottom, 100);   // after fonts and code boxes settle
  } catch (e) {
    showHint(e.message, true);
  }
  poll(gen);
}

async function poll(gen) {
  while (gen === S.gen) {
    try {
      const r = await api('/api/thread?' + q({ root: S.root, topic: S.topic, after: S.last, sig: S.sig, wait: 1 }));
      if (gen !== S.gen) return;
      $('offline').classList.remove('show');
      apply(r);
    } catch (e) {
      if (gen !== S.gen) return;
      $('offline').classList.add('show');
      await sleep(3000);
    }
  }
}

// After the phone sleeps the long poll may be dead: start a fresh one (the thread stays).
document.addEventListener('visibilitychange', () => {
  if (document.visibilityState === 'visible' && S.root) poll(++S.gen);
});

$('older').addEventListener('click', async () => {
  if (S.first == null) return;
  try {
    const r = await api('/api/older?' + q({ root: S.root, topic: S.topic, before: S.first }));
    const h = main.scrollHeight;
    // Placed in a detached box first (answers into their questions' slots), then put on top.
    const box = document.createElement('div');
    for (const e of r.entries) {
      if (document.getElementById('m' + e.seq)) continue;
      AIBRAIN.placeEntry(box, e.html, e.seq, e.replyTo, e.author, prepare);
      if (S.first == null || e.seq < S.first) S.first = e.seq;
    }
    const frag = document.createDocumentFragment();
    while (box.firstChild) frag.appendChild(box.firstChild);
    log.insertBefore(frag, log.firstChild);
    main.scrollTop += main.scrollHeight - h;   // keep the view where it was
    $('older').classList.toggle('show', S.first > 1 && r.entries.length > 0);
  } catch (e) { showHint(e.message, true); }
});

// Under an answer: its changes (diff, undo) and a review by the other agent.
log.addEventListener('click', async (ev) => {
  const b = ev.target.closest && ev.target.closest('button.act');
  if (!b || !S.root) return;
  const seq = Number(b.dataset.seq);
  if (b.classList.contains('unqueue')) {
    b.disabled = true;
    try { await api('/api/unqueue', { root: S.root, topic: S.topic, id: Number(b.dataset.id) }); b.closest('.queued').remove(); if (!log.querySelector('.queued')) clearQueuedHint(); }
    catch (e) { showHint(e.message, true); b.disabled = false; }
    return;
  }
  if (b.classList.contains('review-btn')) {
    input.value = b.dataset.text;
    input.dispatchEvent(new Event('input'));
    input.focus();
    input.setSelectionRange(input.value.length, input.value.length);
    return;
  }
  if (b.classList.contains('diff-btn')) {
    if (AIBRAIN.diffOpen(log, seq)) { AIBRAIN.toggleDiff(log, seq); return; }
    b.disabled = true;
    try {
      const r = await api('/api/diff?' + q({ root: S.root, topic: S.topic, seq }));
      if (!AIBRAIN.diffOpen(log, seq)) AIBRAIN.toggleDiff(log, seq, r.html, prepare);
    } catch (e) { showHint(e.message, true); } finally { b.disabled = false; }
    return;
  }
  if (b.classList.contains('rewind-btn')) {
    if (!confirm('Revin la starea proiectului de dinainte de #' + seq + '?\n\nSe anulează, de la cel mai nou, modificările'
      + ' tuturor turelor de după. Dacă una nu se poate anula, nu se schimbă nimic.')) return;
    b.disabled = true;
    try {
      const r = await api('/api/rewind', { root: S.root, topic: S.topic, seq });
      r.reverted.forEach((s) => AIBRAIN.markReverted(log, s));
      showHint('Proiectul a revenit la starea de dinainte de #' + seq + '.', false);
    } catch (e) { showHint(e.message, true); b.disabled = false; }
    return;
  }
  if (b.classList.contains('revert-btn')) {
    if (!confirm('Anulez în proiect modificările făcute de răspunsul #' + seq + '?')) return;
    b.disabled = true;
    try {
      await api('/api/revert', { root: S.root, topic: S.topic, seq });
      AIBRAIN.markReverted(log, seq);
      showHint('Modificările turului #' + seq + ' au fost anulate.', false);
    } catch (e) { showHint(e.message, true); b.disabled = false; }
  }
});

// ------------------------------------------------------------------ notifications
// Through the installed app's service worker and the browser's push service (HTTPS only).

const pushBtn = $('pushBtn');
let pushReg = null;

function b64url(s) {
  const b = atob(s.replace(/-/g, '+').replace(/_/g, '/') + '='.repeat((4 - s.length % 4) % 4));
  return Uint8Array.from(b, (c) => c.charCodeAt(0));
}

async function pushState() {
  const sub = pushReg && await pushReg.pushManager.getSubscription();
  pushBtn.classList.toggle('on', !!sub && Notification.permission === 'granted');
  return sub;
}

if ('serviceWorker' in navigator && 'PushManager' in window && window.isSecureContext) {
  navigator.serviceWorker.register('/sw.js').then(async (reg) => {
    pushReg = reg;
    pushBtn.hidden = false;
    const sub = await pushState();
    // Keep the server's list in step (a reinstalled server, a renewed subscription).
    if (sub && Notification.permission === 'granted') api('/api/push/subscribe', sub.toJSON()).catch(() => {});
  }).catch(() => {});
  navigator.serviceWorker.addEventListener('message', (ev) => {
    const key = ev.data && ev.data.open;
    const sel = $('proj');
    if (key && key !== S.key && [...sel.options].some((o) => o.value === key)) { sel.value = key; openThread(key); }
  });
}

pushBtn.addEventListener('click', async () => {
  if (!pushReg) return;
  try {
    const sub = await pushReg.pushManager.getSubscription();
    if (sub && Notification.permission === 'granted') {
      if (!confirm('Opresc notificările pe acest dispozitiv?')) return;
      await api('/api/push/unsubscribe', { endpoint: sub.endpoint });
      await sub.unsubscribe();
      showHint('Notificările sunt oprite pe acest dispozitiv.', false);
    } else {
      if (await Notification.requestPermission() !== 'granted') {
        showHint('Notificările nu sunt permise: activează-le din setările aplicației.', true);
        return;
      }
      const info = await api('/api/push');
      const s = sub || await pushReg.pushManager.subscribe({ userVisibleOnly: true, applicationServerKey: b64url(info.key) });
      await api('/api/push/subscribe', s.toJSON());
      await api('/api/push/test', {});
      showHint('Notificări pornite: ar trebui să vină una de test.', false);
    }
  } catch (e) {
    showHint('Notificările nu au pornit: ' + e.message, true);
  }
  pushState();
});

// ------------------------------------------------------------------ usage

function bar(share, kind) {
  const pct = Math.max(0, Math.min(100, Math.round(share * 100)));
  const level = share >= 0.9 ? ' high' : share >= 0.7 ? ' warn' : '';
  return '<div class="bar"><i class="' + kind + level + '" style="width:' + pct + '%"></i></div>';
}
function esc(s) { const d = document.createElement('div'); d.textContent = s == null ? '' : String(s); return d.innerHTML; }

// The router's figures, as RouterCard words them.
function kpiCard(title, sections, none, state) {
  return '<div class="card kpi' + (none ? '' : ' journal') + '"><b class="name">' + title + '</b>'
    + (state ? '<div class="state ' + (state.on ? 'on' : 'off') + '">' + esc(state.title) + '</div><div class="dim">' + esc(state.detail) + '</div>' : '')
    + (sections.length ? sections.map((s) =>
    '<div class="agent ' + s.name.toLowerCase() + '">' + esc(s.name) + '</div><div class="rows">' + s.rows.map((r) => '<div title="' + esc(r.tip).replace(/"/g, '&quot;') + '"><div class="lbl">' + esc(r.label)
      + '</div><div class="val">' + esc(r.value) + '</div></div>').join('') + '</div>').join('') : '<div class="dim">' + none + '</div>') + '</div>';
}

// The memory's card, first: its state, figures and the button that indexes now.
function memoryCard(m) {
  if (!m) return '';
  return '<div class="card kpi memory"><b class="name">Memorie AIBRAIN</b>'
    + '<div class="state ' + (m.state.on ? 'on' : 'off') + '">' + esc(m.state.title) + '</div><div class="dim">' + esc(m.state.detail) + '</div>'
    + '<div class="rows">' + m.rows.map((r) => '<div title="' + esc(r.tip).replace(/"/g, '&quot;') + '"><div class="lbl">' + esc(r.label)
      + '</div><div class="val">' + esc(r.value) + '</div></div>').join('') + '</div>'
    + '<button class="act" id="indexNow"' + (m.running ? ' disabled' : '') + '>' + (m.running ? 'Indexează…' : 'Indexează acum') + '</button></div>';
}

function renderUsage(cards, kpis, journal, state, memory) {
  const box = $('usage');
  box.innerHTML = memoryCard(memory) + cards.map((c) => {
    let h = '<div class="card ' + c.agent + '"><div class="top"><div class="av ' + c.agent + '">'
      + (c.agent === 'claude' ? 'C' : 'X') + '</div><div><b class="name">' + esc(c.name) + '</b><div class="dim">'
      + esc(c.model || '') + '</div></div></div><div class="dim">' + esc(c.session) + '</div>';
    if (c.context === undefined) return h + '<div class="dim">Niciun tur măsurat încă în acest fir.</div></div>';
    h += '<div class="lbl">Context</div><div>' + esc(c.context) + '</div>' + bar(c.contextShare > 0 ? c.contextShare : 0, c.agent);
    if (c.stale) h += '<div class="dim">Valorile de mai jos sunt ale sesiunii anterioare.</div>';
    h += '<div class="lbl">Sesiune</div><div>' + esc(c.totals) + '</div>';
    if (c.limits) {
      h += '<div class="lbl">Limite plan' + (c.plan ? ' (' + esc(c.plan) + ')' : '') + '</div>';
      for (const l of c.limits)
        h += '<div>' + esc(l.name) + ' · ' + (l.percent === null ? 'necunoscut' : l.percent + '%') + ' <span class="dim">' + esc(l.resets) + '</span></div>'
          + (l.percent === null ? '' : bar(l.percent / 100, 'plan'));
    } else {
      h += '<div class="dim" style="margin-top:8px">Limite plan: neraportate la ultimul tur</div>';
    }
    return h + '</div>';
  }).join('') + kpiCard('Router · 30 de zile', kpis, 'Niciun tur măsurat încă în acest proiect.', state)
    + (journal.length ? kpiCard('Jurnalul firului', journal) : '');
}

$('usage').addEventListener('click', async (e) => {
  const b = e.target.closest('#indexNow');
  if (!b) return;
  b.disabled = true; b.textContent = 'Indexează…';
  try { await api('/api/index', {}); } catch (err) { b.disabled = false; b.textContent = 'Indexează acum'; }
});

$('usageBtn').addEventListener('click', () => {
  const open = $('usage').classList.toggle('open');
  $('usageBtn').classList.toggle('on', open);
  localStorage.setItem('aibrain.usage', open ? '1' : '');
});

// ------------------------------------------------------------------ devices and access log

const when = (ms) => new Date(ms).toLocaleString('ro-RO', { day: 'numeric', month: 'short', hour: '2-digit', minute: '2-digit' });

async function loadDevices() {
  const box = $('devices');
  try {
    const r = await api('/api/devices');
    let h = '<div class="lbl">Dispozitive asociate</div>';
    for (const d of r.devices) {
      h += '<div class="dev"><div><b>' + esc(d.name) + '</b>' + (d.id === r.current ? '<span class="me">acesta</span>' : '')
        + '<div class="dim">' + esc(d.login || '') + ' · asociat ' + when(d.created) + ' · folosit ' + when(d.lastSeen)
        + (r.passkey ? (d.passkey ? ' · cu amprentă' : ' · fără amprentă încă') : '') + '</div></div>'
        + '<button class="btn revoke" data-id="' + esc(d.id) + '" data-name="' + esc(d.name) + '">Revocă</button></div>';
    }
    h += '<div class="dim" style="margin-top:6px">Un dispozitiv nefolosit ' + r.idleDays + ' de zile e uitat singur.'
      + (r.passkey ? ' Amprenta se cere din nou la fiecare ' + r.unlockHours + ' ore.' : '') + '</div>';
    if (r.passkey) h += '<div style="margin-top:8px"><button class="btn" id="lockBtn">Blochează acum</button></div>';
    h += '<div class="lbl">Jurnal de acces</div><div class="audit">';
    for (const a of r.audit) {
      const bad = a.action === 'refuzat' || /refuzat|refuzată|expirat/.test(a.action);
      h += '<div' + (bad ? ' class="bad"' : '') + '><span class="dim">' + esc((a.t || '').replace('T', ' ').slice(0, 16)) + '</span> '
        + esc(a.action) + (a.kind ? ' (' + esc(a.kind) + ')' : '') + (a.name ? ' · ' + esc(a.name) : '')
        + (a.from ? ' · ' + esc(a.from) : '') + (a.detail ? ' · ' + esc(a.detail) : '') + '</div>';
    }
    box.innerHTML = h + '</div>';
  } catch (e) { box.innerHTML = '<div class="dim">' + esc(e.message) + '</div>'; }
}

$('devBtn').addEventListener('click', () => {
  const open = $('devices').classList.toggle('open');
  $('devBtn').classList.toggle('on', open);
  if (open) loadDevices();
});

$('devices').addEventListener('click', async (ev) => {
  const b = ev.target.closest && ev.target.closest('button');
  if (!b) return;
  if (b.id === 'lockBtn') {
    try { await api('/api/lock', {}); } catch (e) { /* locked anyway on reload */ }
    location.reload();
    return;
  }
  if (b.classList.contains('revoke')) {
    if (!confirm('Revoc „' + b.dataset.name + '”? Pe el chatul nu mai merge până nu e asociat din nou cu un cod QR de pe PC.')) return;
    try { await api('/api/devices/revoke', { id: b.dataset.id }); } catch (e) { showHint(e.message, true); }
    loadDevices();
  }
});

// ------------------------------------------------------------------ router
// Each button sends a thread command; its answer comes as a line in the thread.

$('routerBtn').addEventListener('click', () => {
  const open = $('router').classList.toggle('open');
  $('routerBtn').classList.toggle('on', open);
});

$('router').addEventListener('click', async (ev) => {
  const b = ev.target.closest && ev.target.closest('button');
  if (!b || !S.root) return;
  let text = b.dataset.cmd;
  if (b.id === 'previewBtn') {
    const typed = input.value.trim();
    if (!typed) { showHint('Scrie întâi mesajul, apoi cere preview.', true); return; }
    text = '/router preview ' + typed;   // the message stays in the box
  }
  try { await api('/api/send', { root: S.root, topic: S.topic, text }); toBottom(); }
  catch (e) { showHint(e.message, true); }
});

// ------------------------------------------------------------------ composer

const ROUTE = /^@(claude|codex|both)\b/i;
const COMMAND = /^\/(task|accept|reject|reopen|human|wait|defect|kpi|router)(\s|$)/;   // the server runs them

function target() { const m = ROUTE.exec(input.value.trimStart()); return m ? m[1].toLowerCase() : null; }

function updateHint() {
  const t = target();
  document.querySelectorAll('.chip').forEach((c) => c.classList.toggle('sel', c.dataset.t === t));
  if (!hint.classList.contains('warn')) hint.textContent = '';
}

const QUEUED_HINT = 'În coadă: pleacă singur când agentul e liber.';

/** The queue hint goes once nothing waits any more (taken out, or gone by itself). */
function clearQueuedHint() {
  if (hint.textContent === QUEUED_HINT) { clearTimeout(showHint.t); hint.textContent = ''; hint.classList.remove('warn'); }
}

function showHint(text, warn) {
  hint.textContent = text;
  hint.classList.toggle('warn', !!warn);
  clearTimeout(showHint.t);
  showHint.t = setTimeout(() => { hint.textContent = ''; hint.classList.remove('warn'); }, 6000);
}

// At least 3 lines; grows with the text up to 6 lines, or 40% of the screen when that is more (TASK-240).
function grow() {
  const line = parseFloat(getComputedStyle(input).lineHeight) || 23;
  const pad = input.offsetHeight - input.clientHeight + 20;
  const min = 3 * line + pad, max = Math.max(6 * line + pad, innerHeight * 0.4);
  input.style.height = '0';
  input.style.height = Math.max(min, Math.min(input.scrollHeight + 2, max)) + 'px';
}

input.addEventListener('input', () => {
  grow(); updateHint();
  if (S.root) localStorage.setItem('aibrain.draft.' + S.key, input.value);
});

// The chips set the recipient: they replace an @prefix already typed, or put one in front.
document.querySelectorAll('.chip').forEach((c) => c.addEventListener('click', () => {
  const rest = input.value.replace(/^\s*@(claude|codex|both)\b[\s,:]*/i, '');
  input.value = '@' + c.dataset.t + ' ' + rest;
  input.focus();
  input.setSelectionRange(input.value.length, input.value.length);
  input.dispatchEvent(new Event('input'));
}));

// Desktop browser: Enter sends, Shift+Enter is a new line. Phone: Enter is a new line, the button sends.
input.addEventListener('keydown', (e) => {
  if (e.key === 'Enter' && !e.shiftKey && !touch && !e.isComposing) { e.preventDefault(); submit(); }
});

send.addEventListener('click', () => submit());
stopBtn.addEventListener('click', () => stop());

async function submit() {
  const text = input.value.trim();
  if (!text || !S.root) return;
  const cmd = text === '/new' || text === '/check' || text.startsWith('/check ') || text.startsWith('!') || COMMAND.test(text);
  const routed = text.replace(/^\/plan\s+/, '');
  if (!cmd && !ROUTE.test(routed)) { showHint('Începe mesajul cu @claude, @codex sau @both.', true); return; }
  if (!cmd && routed.replace(ROUTE, '').trim() === '') { showHint('Scrie și mesajul după destinatar.', true); return; }
  send.disabled = true;
  try {
    const r = await api('/api/send', { root: S.root, topic: S.topic, text });
    if (r.queued) showHint(QUEUED_HINT, false);
    input.value = ''; localStorage.removeItem('aibrain.draft.' + S.key);
    grow(); updateHint();
    toBottom();
    if (touch) input.blur();   // let the thread take the screen while the agents work
  } catch (e) {
    showHint(e.message, true);
  } finally {
    send.disabled = false;
  }
}

async function stop() {
  if (!S.root) return;
  try { await api('/api/stop', { root: S.root, topic: S.topic }); showHint('Oprit în acest fir. Răspunsurile apar ca eșuate; coada firului s-a golit.', false); }
  catch (e) { showHint(e.message, true); }
}

$('newBtn').addEventListener('click', async () => {
  if (!S.root) return;
  try { await api('/api/new', { root: S.root, topic: S.topic }); showHint('Sesiuni noi la următorul mesaj.', false); }
  catch (e) { showHint(e.message, true); }
});

// ------------------------------------------------------------------ start

$('proj').addEventListener('change', (e) => openThread(e.target.value));

/** The threads in the picker (most recent first); opens {@code want} or the saved one. */
async function loadThreads(want) {
  const threads = await api('/api/threads');
  const sel = $('proj');
  sel.innerHTML = '';
  if (!threads.length) {
    log.innerHTML = '<div class="empty">Niciun fir de chat încă. Pornește chatul o dată pe PC, în proiect '
      + '(dual-cli sau tab-ul Chat), apoi reîncarcă pagina.</div>';
    return;
  }
  for (const t of threads) {
    const o = document.createElement('option');
    o.value = tkey(t.root, t.topic); o.textContent = t.name + ' · ' + t.messages + ' mesaje';
    sel.appendChild(o);
  }
  const keys = threads.map((t) => tkey(t.root, t.topic));
  const key = keys.includes(want) ? want : keys[0];
  sel.value = key;
  if (key !== S.key) openThread(key);
}

// A new thread on another topic of this project: its own agent sessions and history.
$('topicBtn').addEventListener('click', async () => {
  if (!S.root) return;
  const topic = (prompt('Subiectul firului nou (în ' + S.root.split('/').pop() + '):') || '').trim();
  if (!topic) return;
  try {
    const t = await api('/api/topic', { root: S.root, topic });
    await loadThreads(tkey(t.root, t.topic));
    showHint('Fir nou: ' + t.topic + '. Claude și Codex pornesc aici sesiuni noi.', false);
  } catch (e) { showHint(e.message, true); }
});

(async function start() {
  if (localStorage.getItem('aibrain.usage')) { $('usage').classList.add('open'); $('usageBtn').classList.add('on'); }
  try {
    // A notification's tap opens its thread (/?root=…&topic=…), then the address is cleaned.
    const p = new URLSearchParams(location.search);
    if (p.get('root')) { localStorage.setItem('aibrain.root', tkey(p.get('root'), p.get('topic') || '')); history.replaceState(null, '', '/'); }
    await loadThreads(localStorage.getItem('aibrain.root'));
  } catch (e) {
    showHint(e.message, true);
  }
})();
