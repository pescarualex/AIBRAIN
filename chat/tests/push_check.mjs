// The browser's side of Web Push, for the tests: written apart from WebPush.java (Node's crypto),
// so a mistake in the Java encryption or signature shows up here.
//   node push_check.mjs keys          -> {"p256dh","auth","priv"} (a new subscription's keys)
//   node push_check.mjs open < {...}  -> the decrypted payload; stdin: priv, auth, body (base64),
//                                        authorization (the request header), audience
import crypto from 'node:crypto';

const b64u = (b) => Buffer.from(b).toString('base64url');
const read = async () => { let s = ''; for await (const c of process.stdin) s += c; return JSON.parse(s); };
const hmac = (key, data) => crypto.createHmac('sha256', key).update(data).digest();

if (process.argv[2] === 'keys') {
  const ecdh = crypto.createECDH('prime256v1');
  ecdh.generateKeys();
  console.log(JSON.stringify({ p256dh: b64u(ecdh.getPublicKey()), auth: b64u(crypto.randomBytes(16)), priv: b64u(ecdh.getPrivateKey()) }));
} else {
  const q = await read();
  // VAPID: "vapid t=<jwt>, k=<server public key>"
  const m = /^vapid t=([^,]+), k=(\S+)$/.exec(q.authorization);
  if (!m) throw new Error('Authorization: ' + q.authorization);
  const [h, c, sig] = m[1].split('.');
  const k = Buffer.from(m[2], 'base64url');
  const key = crypto.createPublicKey({ key: { kty: 'EC', crv: 'P-256', x: b64u(k.subarray(1, 33)), y: b64u(k.subarray(33)) }, format: 'jwk' });
  const ok = crypto.verify('sha256', Buffer.from(h + '.' + c), { key, dsaEncoding: 'ieee-p1363' }, Buffer.from(sig, 'base64url'));
  if (!ok) throw new Error('semnătura VAPID nu se verifică');
  const claims = JSON.parse(Buffer.from(c, 'base64url'));
  if (claims.aud !== q.audience) throw new Error('aud: ' + claims.aud);
  if (!(claims.exp > Date.now() / 1000)) throw new Error('exp');
  // RFC 8291 / 8188
  const body = Buffer.from(q.body, 'base64');
  const salt = body.subarray(0, 16), idlen = body[20], asPub = body.subarray(21, 21 + idlen), sealed = body.subarray(21 + idlen);
  const ecdh = crypto.createECDH('prime256v1');
  ecdh.setPrivateKey(Buffer.from(q.priv, 'base64url'));
  const uaPub = ecdh.getPublicKey();
  const secret = ecdh.computeSecret(asPub);
  const prkKey = hmac(Buffer.from(q.auth, 'base64url'), secret);
  const ikm = hmac(prkKey, Buffer.concat([Buffer.from('WebPush: info\0'), uaPub, asPub, Buffer.from([1])]));
  const prk = hmac(salt, ikm);
  const cek = hmac(prk, Buffer.from('Content-Encoding: aes128gcm\0\x01')).subarray(0, 16);
  const nonce = hmac(prk, Buffer.from('Content-Encoding: nonce\0\x01')).subarray(0, 12);
  const d = crypto.createDecipheriv('aes-128-gcm', cek, nonce);
  d.setAuthTag(sealed.subarray(sealed.length - 16));
  let plain = Buffer.concat([d.update(sealed.subarray(0, sealed.length - 16)), d.final()]);
  let end = plain.length - 1;
  while (end >= 0 && plain[end] === 0) end--;
  if (plain[end] !== 2) throw new Error('delimitatorul ultimei înregistrări lipsește');
  process.stdout.write(plain.subarray(0, end));
}
