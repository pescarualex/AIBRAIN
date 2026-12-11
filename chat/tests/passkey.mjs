// A stand-in for the phone's authenticator in the tests: an ES256 (P-256) key pair and its signatures.
//   node passkey.mjs new                 -> {"spki": b64url, "pkcs8": b64url}
//   node passkey.mjs sign PKCS8 DATA     -> DER ECDSA-SHA256 signature of DATA (b64url), as b64url
import { generateKeyPairSync, createPrivateKey, sign } from 'node:crypto';

const b64u = (buf) => Buffer.from(buf).toString('base64url');
const [cmd, a, b] = process.argv.slice(2);
if (cmd === 'new') {
  const { publicKey, privateKey } = generateKeyPairSync('ec', { namedCurve: 'P-256' });
  console.log(JSON.stringify({
    spki: b64u(publicKey.export({ type: 'spki', format: 'der' })),
    pkcs8: b64u(privateKey.export({ type: 'pkcs8', format: 'der' })),
  }));
} else if (cmd === 'sign') {
  const key = createPrivateKey({ key: Buffer.from(a, 'base64url'), format: 'der', type: 'pkcs8' });
  console.log(b64u(sign('sha256', Buffer.from(b, 'base64url'), key)));
} else {
  console.error('usage: new | sign PKCS8 DATA');
  process.exit(2);
}
