// AIBRAIN: this device's passkey (fingerprint or screen lock). The first time it is created; after
// that every few hours the chat asks for it again. The server checks the signature (Passkey.java).
'use strict';

const $ = (id) => document.getElementById(id);
const go = $('go'), msg = $('msg');

const b64u = {
  enc(buf) {
    let s = '';
    new Uint8Array(buf).forEach((b) => { s += String.fromCharCode(b); });
    return btoa(s).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
  },
  dec(s) {
    const b = atob(s.replace(/-/g, '+').replace(/_/g, '/') + '='.repeat((4 - s.length % 4) % 4));
    return Uint8Array.from(b, (c) => c.charCodeAt(0));
  },
};

function say(text, err) { msg.textContent = text; msg.classList.toggle('err', !!err); }

async function post(path, body) {
  const r = await fetch(path, {
    method: 'POST', credentials: 'same-origin',
    headers: { 'Content-Type': 'application/json', 'X-AIBRAIN': '1' }, body: JSON.stringify(body),
  });
  let data = null;
  try { data = await r.json(); } catch (e) { /* not JSON */ }
  if (!r.ok) throw new Error((data && data.error) || ('HTTP ' + r.status));
  return data;
}

async function options() {
  const r = await fetch('/api/passkey', { credentials: 'same-origin' });
  if (r.status === 401 || r.status === 403) { location.href = '/'; throw new Error('neasociat'); }
  if (!r.ok) throw new Error('HTTP ' + r.status);
  return r.json();
}

async function register(o) {
  const cred = await navigator.credentials.create({ publicKey: {
    rp: { id: o.rpId, name: 'AIBRAIN' },
    user: { id: b64u.dec(o.userId), name: o.user, displayName: 'AIBRAIN · ' + o.device },
    challenge: b64u.dec(o.challenge),
    pubKeyCredParams: [{ type: 'public-key', alg: -7 }, { type: 'public-key', alg: -8 }, { type: 'public-key', alg: -257 }],
    authenticatorSelection: { authenticatorAttachment: 'platform', userVerification: 'required', residentKey: 'discouraged' },
    attestation: 'none',
    timeout: 120000,
  } });
  const r = cred.response;
  if (!r.getPublicKey || !r.getAuthenticatorData) throw new Error('browserul nu dă cheia publică (actualizează Chrome)');
  await post('/api/passkey/register', {
    id: b64u.enc(cred.rawId),
    clientDataJSON: b64u.enc(r.clientDataJSON),
    authenticatorData: b64u.enc(r.getAuthenticatorData()),
    publicKey: b64u.enc(r.getPublicKey()),
    alg: r.getPublicKeyAlgorithm(),
  });
}

async function unlock(o) {
  const cred = await navigator.credentials.get({ publicKey: {
    rpId: o.rpId,
    challenge: b64u.dec(o.challenge),
    allowCredentials: [{ type: 'public-key', id: b64u.dec(o.credId) }],
    userVerification: 'required',
    timeout: 120000,
  } });
  const r = cred.response;
  await post('/api/passkey/unlock', {
    id: b64u.enc(cred.rawId),
    clientDataJSON: b64u.enc(r.clientDataJSON),
    authenticatorData: b64u.enc(r.authenticatorData),
    signature: b64u.enc(r.signature),
  });
}

let state = null;

async function load() {
  state = await options();
  $('device').textContent = state.device ? 'Dispozitiv: ' + state.device : '';
  if (state.register) {
    $('title').textContent = 'Protejează dispozitivul';
    $('what').textContent = 'O singură dată: chatul de pe acest dispozitiv se deschide de acum doar cu amprenta '
      + '(sau blocarea ecranului). Apoi o cere din nou la fiecare ' + state.hours + ' ore.';
    go.textContent = 'Protejează cu amprenta';
  } else {
    $('title').textContent = 'Chat blocat';
    $('what').textContent = 'Deblochează cu amprenta; rămâne deschis ' + state.hours + ' ore.';
    go.textContent = 'Deblochează cu amprenta';
  }
  go.hidden = false;
}

go.addEventListener('click', async () => {
  if (!window.PublicKeyCredential) { say('Browserul nu știe de passkey-uri (e nevoie de HTTPS și Chrome recent).', true); return; }
  go.disabled = true;
  say('');
  try {
    if (!state) await load();
    if (state.register) await register(state); else await unlock(state);
    say('Gata.');
    location.replace('/');
  } catch (e) {
    say(e.name === 'NotAllowedError' ? 'Anulat sau expirat. Mai încearcă.' : e.message, true);
    state = null;
    load().catch(() => {});   // a fresh challenge for the next try
  } finally {
    go.disabled = false;
  }
});

load().catch((e) => say(e.message, true));
