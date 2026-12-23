#!/usr/bin/env python3
"""Integration tests for the web chat (aibrain-chat --serve) with simulated CLIs.

    python3 chat/tests/test_web.py      # after `mvn package` in chat/
"""
import json
import os
from pathlib import Path
import shutil
import socket
import sqlite3
from contextlib import closing
import subprocess
import sys
import time
import unittest
import base64
import hashlib
import urllib.error
import urllib.request

sys.path.insert(0, str(Path(__file__).resolve().parent))
import test_chat  # noqa: E402  (shared harness: temp HOME, DB, mock CLIs)

CHAT_JAR = test_chat.CHAT_JAR
PASSKEY = Path(__file__).resolve().parent / "passkey.mjs"
OWNER = "eu@example.com"
RP = "pc.tail1234.ts.net"


def b64u(b):
    return base64.urlsafe_b64encode(b).rstrip(b"=").decode()


def unb64u(s):
    return base64.urlsafe_b64decode(s + "=" * (-len(s) % 4))


class Authenticator:
    """The phone's passkey, played by node: an ES256 key, its counter, the WebAuthn byte layouts."""

    def __init__(self, rp=RP, origin="https://" + RP):
        out = subprocess.run(["node", str(PASSKEY), "new"], capture_output=True, text=True, check=True, timeout=30)
        k = json.loads(out.stdout)
        self.spki, self.pkcs8 = k["spki"], k["pkcs8"]
        self.cred = os.urandom(16)
        self.rp, self.origin, self.count = rp, origin, 0

    def auth_data(self, flags=0x05, attested=False, rp=None):
        self.count += 1
        d = hashlib.sha256((rp or self.rp).encode()).digest() + bytes([flags | (0x40 if attested else 0)])
        d += self.count.to_bytes(4, "big")
        if attested:
            d += bytes(16) + len(self.cred).to_bytes(2, "big") + self.cred + b"\xa0"   # aaguid, id, (COSE key unused)
        return d

    def client(self, kind, challenge, origin=None):
        return json.dumps({"type": kind, "challenge": challenge, "origin": origin or self.origin,
                           "crossOrigin": False}).encode()

    def register(self, opts, **kw):
        return {"id": b64u(self.cred), "clientDataJSON": b64u(self.client("webauthn.create", opts["challenge"])),
                "authenticatorData": b64u(self.auth_data(attested=True, **kw)), "publicKey": self.spki, "alg": -7}

    def sign(self, opts, flags=0x05, origin=None, rp=None):
        auth = self.auth_data(flags=flags, rp=rp)
        client = self.client("webauthn.get", opts["challenge"], origin)
        data = auth + hashlib.sha256(client).digest()
        sig = subprocess.run(["node", str(PASSKEY), "sign", self.pkcs8, b64u(data)], capture_output=True, text=True,
                             check=True, timeout=30).stdout.strip()
        return {"id": b64u(self.cred), "clientDataJSON": b64u(client), "authenticatorData": b64u(auth), "signature": sig}


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *a, **k):
        return None


OPENER = urllib.request.build_opener(NoRedirect)


class WebTest(unittest.TestCase):
    setUp = test_chat.ChatTest.setUp
    tearDown = test_chat.ChatTest.tearDown
    chat = test_chat.ChatTest.chat
    sql = test_chat.ChatTest.sql

    servers = None

    def serve(self, args=("--bind", "127.0.0.1"), port=None, **env):
        if port is None:
            with socket.socket() as s:
                s.bind(("127.0.0.1", 0))
                port = s.getsockname()[1]
        self.token_file = self.tmp / "web-token"
        p = subprocess.Popen(["java", "-jar", str(CHAT_JAR), "--serve", *args, "--port", str(port)],
                             env=dict(self.env, AIBRAIN_WEB_TOKEN_FILE=str(self.token_file), **env),
                             stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
        self.addCleanup(self.stop_server, p)
        url = None
        self.banner = []
        deadline = time.time() + 60
        while time.time() < deadline:
            line = p.stdout.readline()
            if not line:
                break
            self.banner.append(line.rstrip("\n"))
            if "/login?t=" in line:
                url = line.strip()
                break
        self.assertIsNotNone(url, "serverul nu a afișat linkul:\n" + "\n".join(self.banner))
        self.url = url
        self.port = port
        self.base = f"http://127.0.0.1:{port}"
        self.token = url.split("t=", 1)[1]   # the one-time pairing code
        self.cookie = None
        self.headers = {}
        return p

    def fake_tailscale(self, serves_port=None, funnel=False, whois=None):
        """A tailscale command that knows this PC as pc.tail1234.ts.net, logged in as OWNER.
        whois: {ip: (login, node name)}; funnel: Funnel on for the HTTPS port."""
        status = json.dumps({"Self": {"DNSName": "pc.tail1234.ts.net.", "UserID": 42},
                             "User": {"42": {"LoginName": OWNER}}})
        serve = f"https://pc.tail1234.ts.net (tailnet only)\n|-- / proxy http://127.0.0.1:{serves_port}" if serves_port else ""
        serve_json = json.dumps({"AllowFunnel": {"pc.tail1234.ts.net:443": True}} if funnel else {})
        lines = ["#!/bin/sh",
                 f"if [ \"$1\" = status ]; then echo '{status}'; exit 0; fi",
                 f"if [ \"$1\" = serve ] && [ \"$3\" = --json ]; then echo '{serve_json}'; exit 0; fi",
                 f"if [ \"$1\" = serve ]; then printf '%s\\n' '{serve}'; exit 0; fi"]
        for ip, (login, node) in (whois or {}).items():
            w = json.dumps({"Node": {"ComputedName": node, "Name": node + ".tail1234.ts.net."},
                            "UserProfile": {"LoginName": login}})
            lines.append(f"if [ \"$1\" = whois ] && [ \"$3\" = {ip} ]; then echo '{w}'; exit 0; fi")
        lines.append("exit 1")
        bin_ = self.tmp / "bin" / "tailscale"
        bin_.write_text("\n".join(lines) + "\n")
        bin_.chmod(0o755)
        return str(bin_)

    @staticmethod
    def stop_server(p):
        p.terminate()
        p.stdout.close()
        try:
            p.wait(10)
        except subprocess.TimeoutExpired:
            p.kill()

    def req(self, path, body=None, headers=None, auth=True):
        h = {"X-AIBRAIN": "1", "Content-Type": "application/json"} if body is not None else {}
        h.update(getattr(self, "headers", None) or {})
        if auth and self.cookie:
            h["Cookie"] = self.cookie
        h.update(headers or {})
        data = json.dumps(body).encode() if body is not None else None
        r = urllib.request.Request(self.base + path, data=data, headers=h, method="POST" if body is not None else "GET")
        try:
            with OPENER.open(r, timeout=60) as resp:
                return resp.status, {k.lower(): v for k, v in resp.headers.items()}, resp.read().decode()
        except urllib.error.HTTPError as e:
            with e:
                return e.code, {k.lower(): v for k, v in e.headers.items()}, e.read().decode()

    def login(self):
        status, headers, body = self.req(f"/login?t={self.token}", auth=False)
        # A page that moves on to / by itself. The cookie is Lax, so it goes along with pages opened
        # from other apps (the QR scanner, the installed app's icon), which are cross-site navigations.
        self.assertEqual(status, 200)
        self.assertIn('http-equiv="refresh" content="0;url=/"', body)
        cookie = headers["set-cookie"]
        self.assertIn("HttpOnly", cookie)
        self.assertIn("SameSite=Lax", cookie)
        self.assertIn(f"Max-Age={30 * 86400}", cookie)
        self.cookie = cookie.split(";", 1)[0]
        self.assertTrue(self.cookie.startswith("aibrain_d="), self.cookie)
        self.assertNotIn(self.token, self.cookie)           # the device's own token, not the pairing code
        if getattr(self, "https", False):
            return
        # Every page load renews it: the device stays paired while it is used.
        status, headers, _ = self.req("/")
        self.assertEqual(status, 200)
        self.assertIn("SameSite=Lax", headers["set-cookie"])

    def get_json(self, path):
        status, _, body = self.req(path)
        self.assertEqual(status, 200, body)
        return json.loads(body)

    def post_json(self, path, body):
        status, _, text = self.req(path, body)
        return status, json.loads(text)

    def wait_idle(self, root, after, timeout=60, topic=""):
        """Long-poll like the page until no agent is running; returns all entries after `after`."""
        entries, sig, end = [], "", time.time() + timeout
        last = after
        while time.time() < end:
            from urllib.parse import quote
            r = self.get_json(f"/api/thread?root={quote(root)}&topic={quote(topic)}&after={last}&sig={quote(sig)}&wait=1")
            entries += r["entries"]
            # Ca în pagină, avansăm numai până la ultimul mesaj livrat. Totalul poate fi mai nou.
            if r["entries"]:
                last = r["entries"][-1]["seq"]
            sig = r["sig"]
            if not r["running"] and not r["queued"]:
                return entries
        self.fail("agenții nu au terminat")

    # ---------------------------------------------------------------- tests

    def audit(self):
        f = self.token_file.parent / "web-audit.log"
        return [json.loads(l) for l in f.read_text().splitlines()] if f.exists() else []

    def test_access_needs_a_paired_device(self):
        self.serve()
        self.assertEqual(self.req("/api/threads")[0], 401)
        status, _, body = self.req("/")
        self.assertEqual(status, 401)
        self.assertIn("codul QR", body)
        self.assertEqual(self.req("/login?t=gresit", auth=False)[0], 403)
        self.assertEqual(self.req("/api/threads", headers={"Cookie": "aibrain_d=gresit"})[0], 401)
        # The pairing code is not a session: neither as a bearer token nor as the old cookie.
        self.assertEqual(self.req("/api/threads", headers={"Authorization": "Bearer " + self.token})[0], 401)
        self.assertEqual(self.req("/api/threads", headers={"Cookie": "aibrain_t=" + self.token})[0], 401)
        self.assertGreaterEqual(len(self.token), 40)
        # The manifest and icon are public (no thread data in them).
        self.assertEqual(self.req("/manifest.webmanifest")[0], 200)
        self.login()
        devices = self.token_file.parent / "web-devices.json"
        self.assertEqual(oct(devices.stat().st_mode & 0o777), "0o600")
        self.assertNotIn(self.cookie.split("=", 1)[1].split(".", 1)[1], devices.read_text())   # only a hash is kept
        # The code is used up: a second device cannot pair with the same link.
        self.assertEqual(self.req(f"/login?t={self.token}", auth=False)[0], 403)
        status, headers, page = self.req("/")
        self.assertEqual(status, 200)
        self.assertIn('<script src="/app.js">', page)
        self.assertIn(".bubble", page)                       # the thread CSS is in the page
        self.assertNotIn("/*THREAD_CSS*/", page)
        csp = headers["content-security-policy"]
        self.assertIn("script-src 'self'", csp)
        self.assertNotIn("unsafe-inline' ;", csp)
        self.assertNotIn("script-src 'self' 'unsafe-inline'", csp)
        self.assertEqual(self.req("/app.js")[0], 200)
        actions = [a["action"] for a in self.audit()]
        self.assertIn("asociere", actions)
        self.assertIn("refuzat", actions)

    def test_host_must_be_the_servers_own(self):
        """DNS rebinding: a page on another name that points at this server is refused."""
        self.serve()
        self.login()
        self.assertEqual(self.req("/api/threads")[0], 200)
        self.assertEqual(self.req("/api/threads", headers={"Host": "rau.example.com"})[0], 421)
        self.assertEqual(self.req("/api/threads", headers={"Host": f"rau.example.com:{self.port}"})[0], 421)
        self.assertEqual(self.req("/api/threads", headers={"Host": f"localhost:{self.port}"})[0], 200)

    def test_local_server_refuses_proxied_requests(self):
        """A local server behind a proxy (tailscale serve without --https) would let the whole tailnet in."""
        self.serve()
        self.login()
        for h in ({"X-Forwarded-For": "100.64.0.9"}, {"Tailscale-User-Login": OWNER}, {"Forwarded": "for=1.2.3.4"}):
            self.assertEqual(self.req("/api/threads", headers=h)[0], 403, h)

    def test_bind_only_localhost_or_tailscale(self):
        for bind in ("lan", "0.0.0.0", "192.168.1.10", "::"):
            r = subprocess.run(["java", "-jar", str(CHAT_JAR), "--serve", "--bind", bind, "--port", "1"],
                               env=dict(self.env, AIBRAIN_WEB_TOKEN_FILE=str(self.tmp / "t")),
                               stdin=subprocess.DEVNULL, capture_output=True, text=True, timeout=60)
            self.assertNotEqual(r.returncode, 0, bind)
            self.assertTrue("lan nu mai există" in r.stderr or "doar localhost sau o adresă Tailscale" in r.stderr,
                            bind + ": " + r.stderr[-300:])

    def test_url_only_with_https(self):
        r = subprocess.run(["java", "-jar", str(CHAT_JAR), "--serve", "--bind", "127.0.0.1", "--port", "1",
                            "--url", "https://rau.example.com"],
                           env=dict(self.env, AIBRAIN_WEB_TOKEN_FILE=str(self.tmp / "t")),
                           stdin=subprocess.DEVNULL, capture_output=True, text=True, timeout=60)
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("--url merge doar cu --https", r.stderr)

    def test_https_refuses_to_start_with_funnel_on(self):
        r = subprocess.run(["java", "-jar", str(CHAT_JAR), "--serve", "--https", "--port", "1"],
                           env=dict(self.env, AIBRAIN_WEB_TOKEN_FILE=str(self.tmp / "t"),
                                    AIBRAIN_TAILSCALE_BIN=self.fake_tailscale(funnel=True)),
                           stdin=subprocess.DEVNULL, capture_output=True, text=True, timeout=60)
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("Funnel e pornit", r.stderr)

    def test_https_needs_the_owners_tailscale_account(self):
        self.serve(args=("--https",), AIBRAIN_TAILSCALE_BIN=self.fake_tailscale())
        self.https = True
        # Not through tailscale serve (no account header), another account, through Funnel: refused.
        self.assertEqual(self.req(f"/login?t={self.token}", auth=False)[0], 403)
        self.assertEqual(self.req("/manifest.webmanifest", headers={"Tailscale-User-Login": "altul@example.com"})[0], 403)
        self.assertEqual(self.req("/manifest.webmanifest", headers={"Tailscale-User-Login": OWNER,
                                                                    "Tailscale-Funnel-Request": "?1"})[0], 403)
        self.headers = {"Tailscale-User-Login": OWNER.upper(), "Host": RP}
        self.assertEqual(self.req("/manifest.webmanifest")[0], 200)
        # The code was not used up by the refused tries.
        self.login()
        kinds = {a.get("kind") for a in self.audit() if a["action"] == "refuzat"}
        self.assertTrue({"identitate", "cont", "funnel"} <= kinds, kinds)

    def test_passkey_over_https(self):
        """Over HTTPS a device works only with its passkey: registered once, then an unlock every few hours."""
        self.serve(args=("--https",), AIBRAIN_TAILSCALE_BIN=self.fake_tailscale())
        self.https = True
        self.headers = {"Tailscale-User-Login": OWNER, "Host": RP}
        self.login()
        # Paired but no passkey yet: the page sends to /unlock, the API says locked.
        status, headers, _ = self.req("/")
        self.assertEqual((status, headers.get("location")), (302, "/unlock"))
        status, _, body = self.req("/api/threads")
        self.assertEqual(status, 401)
        self.assertTrue(json.loads(body)["locked"])
        self.assertEqual(self.post_json("/api/send", {"root": "/", "text": "!id"})[0], 401)
        status, _, page = self.req("/unlock")
        self.assertEqual(status, 200)
        self.assertIn('<script src="/unlock.js">', page)
        opts = self.get_json("/api/passkey")
        self.assertTrue(opts["register"])
        self.assertEqual(opts["rpId"], RP)
        phone = Authenticator()
        # A passkey for another site: refused; each try uses up its challenge.
        bad = phone.register(opts, rp="rau.example.com")
        self.assertEqual(self.post_json("/api/passkey/register", bad)[0], 400)
        opts = self.get_json("/api/passkey")
        self.assertEqual(self.post_json("/api/passkey/register", phone.register(opts))[0], 200)
        # A second passkey for the same device: refused.
        status, body = self.post_json("/api/passkey/register", phone.register(opts))
        self.assertEqual(status, 409, body)
        self.assertEqual(self.req("/api/threads")[0], 200)        # unlocked for a few hours
        # Lock: the next request needs the fingerprint again.
        self.assertEqual(self.post_json("/api/lock", {})[0], 200)
        self.assertEqual(self.req("/api/threads")[0], 401)
        opts = self.get_json("/api/passkey")
        self.assertFalse(opts["register"])
        self.assertEqual(opts["credId"], b64u(phone.cred))
        for kw in ({"flags": 0x01}, {"origin": "https://rau.example.com"}, {"rp": "rau.example.com"}):
            status, body = self.post_json("/api/passkey/unlock", phone.sign(opts, **kw))
            self.assertEqual(status, 403, (kw, body))
            opts = self.get_json("/api/passkey")
        forged = phone.sign(opts)
        forged["signature"] = Authenticator().sign(opts)["signature"]   # another key's signature
        self.assertEqual(self.post_json("/api/passkey/unlock", forged)[0], 403)
        opts = self.get_json("/api/passkey")
        good = phone.sign(opts)
        self.assertEqual(self.post_json("/api/passkey/unlock", good)[0], 200)
        self.assertEqual(self.req("/api/threads")[0], 200)
        # A replayed unlock (same challenge, same counter) does nothing.
        self.assertEqual(self.post_json("/api/lock", {})[0], 200)
        self.get_json("/api/passkey")
        self.assertEqual(self.post_json("/api/passkey/unlock", good)[0], 403)
        actions = [a["action"] for a in self.audit()]
        for a in ("passkey refuzat", "passkey înregistrat", "deblocare refuzată", "deblocat", "blocat"):
            self.assertIn(a, actions)

    def test_devices_list_and_revoke(self):
        self.serve()
        self.login()
        r = self.get_json("/api/devices")
        self.assertEqual(len(r["devices"]), 1)
        self.assertEqual(r["current"], r["devices"][0]["id"])
        self.assertIn("asociere", [a["action"] for a in r["audit"]])
        # Revoke itself: the cookie stops working at once.
        status, _ = self.post_json("/api/devices/revoke", {"id": r["current"]})
        self.assertEqual(status, 200)
        self.assertEqual(self.req("/api/threads")[0], 401)
        self.assertIn("revocat", [a["action"] for a in self.audit()])
        self.assertEqual(json.loads((self.token_file.parent / "web-devices.json").read_text())["devices"], [])

    def test_idle_device_is_forgotten(self):
        p = self.serve()
        self.login()
        cookie = self.cookie
        self.stop_server(p)
        devices = self.token_file.parent / "web-devices.json"
        data = json.loads(devices.read_text())
        for d in data["devices"]:
            d["lastSeen"] -= 31 * 86400 * 1000
        devices.write_text(json.dumps(data))
        self.serve()
        self.cookie = cookie
        self.assertEqual(self.req("/api/threads")[0], 401)
        self.assertIn("expirat", [a["action"] for a in self.audit()])

    def test_commands_from_the_phone_are_logged(self):
        self.chat("@claude salut")
        self.serve()
        self.login()
        root = str(self.proj)
        status, body = self.post_json("/api/send", {"root": root, "text": "!echo urmă"})
        self.assertEqual(status, 200, body)
        status, body = self.post_json("/api/send", {"root": root, "text": "/check echo ok"})
        self.assertEqual(status, 200, body)
        log = self.audit()
        cmd = [a for a in log if a["action"] == "comandă"]
        self.assertEqual(len(cmd), 1, log)
        self.assertIn("!echo urmă", cmd[0]["detail"])
        self.assertIn("Simbo", cmd[0]["detail"])
        self.assertIn("device", cmd[0])
        self.assertIn("verificare", [a["action"] for a in log])

    def test_new_token_forgets_every_device(self):
        p = self.serve()
        self.login()
        cookie = self.cookie
        self.stop_server(p)
        r = subprocess.run(["java", "-jar", str(CHAT_JAR), "--serve", "--bind", "127.0.0.1", "--port", "1", "--new-token"],
                           env=dict(self.env, AIBRAIN_WEB_TOKEN_FILE=str(self.token_file)),
                           stdin=subprocess.DEVNULL, capture_output=True, text=True, timeout=60)
        self.assertNotEqual(r.returncode, 0)                 # port 1 is not ours, but the devices were forgotten first
        self.serve()
        self.cookie = cookie
        self.assertEqual(self.req("/api/threads")[0], 401)

    def test_https_behind_tailscale_serve(self):
        ts = self.fake_tailscale()
        self.serve(args=("--https",), AIBRAIN_TAILSCALE_BIN=ts)
        # Listens on localhost only; the link is the MagicDNS name over HTTPS.
        self.assertTrue(self.url.startswith("https://pc.tail1234.ts.net/login?t="), self.url)
        self.assertIn("ascult pe 127.0.0.1:", "\n".join(self.banner))
        self.assertIn(f"sudo tailscale serve --bg {self.port}", "\n".join(self.banner))   # not set up yet
        self.headers = {"Tailscale-User-Login": OWNER, "Host": RP}
        status, headers, _ = self.req(f"/login?t={self.token}", auth=False)
        self.assertEqual(status, 200)
        self.assertIn("; Secure", headers["set-cookie"])
        for icon in ("/icon-192.png", "/icon-512.png"):
            # Public, like the manifest (but only for the owner's account).
            r = urllib.request.Request(self.base + icon, headers=self.headers)
            with urllib.request.urlopen(r, timeout=30) as resp:
                self.assertEqual(resp.headers["Content-Type"], "image/png")
                self.assertEqual(resp.read()[:8], b"\x89PNG\r\n\x1a\n")
        manifest = json.loads(self.req("/manifest.webmanifest")[2])
        self.assertEqual({i["sizes"] for i in manifest["icons"]}, {"192x192", "512x512"})

    def test_https_no_warning_when_serve_points_here(self):
        with socket.socket() as s:
            s.bind(("127.0.0.1", 0))
            port = s.getsockname()[1]
        self.serve(args=("--https",), port=port, AIBRAIN_TAILSCALE_BIN=self.fake_tailscale(serves_port=port))
        self.assertNotIn("sudo tailscale serve", "\n".join(self.banner))
        self.assertIn("Instalează aplicația", "\n".join(self.banner))

    def test_https_without_tailscale_fails(self):
        r = subprocess.run(["java", "-jar", str(CHAT_JAR), "--serve", "--https", "--port", "1"],
                           env=dict(self.env, AIBRAIN_WEB_TOKEN_FILE=str(self.tmp / "t"),
                                    AIBRAIN_TAILSCALE_BIN=str(self.tmp / "nu-exista")),
                           capture_output=True, text=True, timeout=60)
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("MagicDNS", r.stderr + r.stdout)

    def test_only_existing_threads(self):
        self.chat("@claude propune o soluție")
        self.serve()
        self.login()
        threads = self.get_json("/api/threads")
        self.assertEqual([t["root"] for t in threads], [str(self.proj)])
        self.assertEqual(threads[0]["name"], "Simbo")
        self.assertEqual(threads[0]["messages"], 2)
        other = self.tmp / "Other"
        (other / ".git").mkdir(parents=True)
        status, body = self.post_json("/api/send", {"root": str(other), "text": "@claude rulează ceva"})
        self.assertEqual(status, 404, body)
        self.assertEqual(self.sql("SELECT count(*) FROM chat_threads"), [(1,)])
        self.assertEqual(self.req(f"/api/thread?root={other}")[0], 404)

    def test_send_needs_header_and_recipient(self):
        self.chat("@claude salut")
        self.serve()
        self.login()
        root = str(self.proj)
        status, _, _ = self.req("/api/send", {"root": root, "text": "@claude x"}, headers={"X-AIBRAIN": "0"})
        self.assertEqual(status, 403)
        status, body = self.post_json("/api/send", {"root": root, "text": "fără destinatar"})
        self.assertEqual(status, 400)
        self.assertIn("@claude", body["error"])
        self.assertEqual(self.sql("SELECT count(*) FROM chat_messages"), [(2,)])

    def test_both_turn_live(self):
        self.chat("@claude salut")
        self.serve(MOCK_DELAY_CLAUDE="2", MOCK_DELAY_CODEX="1")
        self.login()
        root = str(self.proj)
        first = self.get_json(f"/api/thread?root={root}")
        self.assertEqual([e["seq"] for e in first["entries"]], [1, 2])
        self.assertEqual(first["running"], [])
        status, body = self.post_json("/api/send", {"root": root, "text": "@both propune <script>alert(1)</script> **ceva**"})
        self.assertEqual(status, 200, body)
        self.assertEqual(body["seq"], 3)
        now = self.get_json(f"/api/thread?root={root}&after=2")
        self.assertEqual(sorted(r["agent"] for r in now["running"]), ["claude", "codex"])
        self.assertIn('id="p-claude-3"', next(r["html"] for r in now["running"] if r["agent"] == "claude"))
        # Codex works: a message to it waits in the queue (taken out again here).
        status, body = self.post_json("/api/send", {"root": root, "text": "@codex încă unul"})
        self.assertEqual(status, 200, body)
        self.assertEqual(body["seq"], 0)
        self.assertEqual(self.post_json("/api/unqueue", {"root": root, "id": body["queued"]})[0], 200)
        entries = self.wait_idle(root, 2)
        by_seq = {e["seq"]: e for e in entries}
        self.assertEqual(sorted(by_seq), [3, 4, 5])
        self.assertEqual({by_seq[4]["author"], by_seq[5]["author"]}, {"claude", "codex"})
        self.assertEqual(by_seq[4]["author"], "codex")       # the faster one is stored first
        for e in (by_seq[4], by_seq[5]):
            self.assertEqual(e["replyTo"], 3)
            self.assertNotIn("<script>", e["html"])
            self.assertIn("&lt;script&gt;", e["html"])
            self.assertIn("<strong>ceva</strong>", e["html"])
        self.assertIn("&lt;script&gt;", by_seq[3]["html"])   # the user message is plain text
        usage = self.get_json(f"/api/thread?root={root}&after=5")["usage"]
        claude = next(c for c in usage if c["agent"] == "claude")
        self.assertEqual(claude["session"], "sesiune activă")
        self.assertIn("5 ore", [l["name"] for l in claude["limits"]])
        self.assertIn("tururi", claude["totals"])

    def test_free_agent_takes_a_message(self):
        """@both: Codex answers fast, Claude still works; Codex can get the next message meanwhile."""
        self.chat("@claude salut")
        self.serve(MOCK_DELAY_CLAUDE="12", MOCK_DELAY_CODEX="1")
        self.login()
        root = str(self.proj)
        status, body = self.post_json("/api/send", {"root": root, "text": "@both pornim"})
        self.assertEqual(status, 200, body)
        self.assertEqual(body["seq"], 3)
        end = time.time() + 20
        while time.time() < end:
            r = self.get_json(f"/api/thread?root={root}&after=2")
            if [x["agent"] for x in r["running"]] == ["claude"]:
                break
            time.sleep(0.3)
        else:
            self.fail("codex nu a terminat primul")
        # Codex is free: it takes the next message while Claude keeps working.
        status, body = self.post_json("/api/send", {"root": root, "text": "@codex răspuns pentru tine"})
        self.assertEqual(status, 200, body)
        seq = body["seq"]
        self.assertGreater(seq, 0)
        now = self.get_json(f"/api/thread?root={root}&after=2")
        self.assertEqual(sorted(r["agent"] for r in now["running"]), ["claude", "codex"])
        # Busy agents: messages wait in the queue, in order; nothing is stored yet.
        ids = []
        for text in ("@claude grăbește-te", "@both amândoi", "@codex după"):
            status, body = self.post_json("/api/send", {"root": root, "text": text})
            self.assertEqual(status, 200, body)
            self.assertEqual(body["seq"], 0)
            ids.append(body["queued"])
        q = self.get_json(f"/api/thread?root={root}&after=2")["queued"]
        self.assertEqual([m["id"] for m in q], ids)
        self.assertIn("în coadă · pleacă când e liber Claude", q[0]["html"])
        self.assertIn("✕ Scoate", q[0]["html"])
        self.assertIn("grăbește-te", q[0]["html"])
        self.assertEqual(self.sql("SELECT count(*) FROM chat_messages WHERE author='user'"), [(3,)])
        # Taken out: gone; a second time, not there.
        self.assertEqual(self.post_json("/api/unqueue", {"root": root, "id": ids[2]})[0], 200)
        self.assertEqual(self.post_json("/api/unqueue", {"root": root, "id": ids[2]})[0], 404)
        # The rest goes by itself, in order, when Claude is free.
        entries = self.wait_idle(root, 2, timeout=60)
        users = [t for (t,) in self.sql("SELECT text FROM chat_messages WHERE author='user' ORDER BY seq")]
        self.assertEqual(users[-3:], ["răspuns pentru tine", "grăbește-te", "amândoi"])
        replies = [(a, r) for (a, r) in self.sql("SELECT author, reply_to FROM chat_messages WHERE author!='user' ORDER BY seq")]
        by_text = dict(self.sql("SELECT text, seq FROM chat_messages WHERE author='user'"))
        self.assertIn(("claude", by_text["grăbește-te"]), replies)
        self.assertIn(("claude", by_text["amândoi"]), replies)
        self.assertIn(("codex", by_text["amândoi"]), replies)
        self.assertIn(("codex", seq), replies)
        self.assertNotIn("după", users)
        self.assertEqual(self.sql("SELECT count(*) FROM chat_messages WHERE status!='ok'"), [(0,)])
        self.assertEqual(self.get_json(f"/api/thread?root={root}&after=2")["queued"], [])

    def test_live_steps_and_answer_slots(self):
        """While agents work the thread shows their steps; answers go under their question, @both side by side."""
        self.chat("@claude salut")
        self.serve(MOCK_DELAY_CLAUDE="6", MOCK_DELAY_CODEX="6")
        self.login()
        root = str(self.proj)
        status, body = self.post_json("/api/send", {"root": root, "text": "@both verifică"})
        self.assertEqual(status, 200, body)
        seq = body["seq"]
        time.sleep(1.5)
        now = self.get_json(f"/api/thread?root={root}&after=2")
        by = {r["agent"]: r for r in now["running"]}
        self.assertEqual(sorted(by), ["claude", "codex"])
        self.assertGreaterEqual(by["claude"]["n"], 2)
        self.assertIn("citește", by["claude"]["html"])
        self.assertIn("README.md", by["claude"]["html"])
        self.assertIn("rg -n cache src", by["codex"]["html"])
        user = next(e for e in now["entries"] if e["seq"] == seq)
        self.assertIn(f'class="turn pair" id="t-{seq}"', user["html"])
        self.assertIn(f'id="s-claude-{seq}"', user["html"])
        self.assertIn(f'id="s-codex-{seq}"', user["html"])
        entries = self.wait_idle(root, seq, timeout=60)
        replies = {e["author"]: e for e in entries if e.get("replyTo") == seq}
        self.assertIn("3 pași", replies["claude"]["html"])
        self.assertIn('class="steps-done"', replies["codex"]["html"])
        # The shared page script is served (CSP: scripts only from the server).
        status, _, js = self.req("/thread.js")
        self.assertEqual(status, 200)
        self.assertIn("placeEntry", js)

    def test_turn_diff_review_and_revert(self):
        """An answer shows its changes; the diff opens; undo restores the files and tells the agents."""
        import subprocess
        def git(*args):
            r = subprocess.run(["git", *args], cwd=self.proj, capture_output=True, text=True, timeout=60)
            self.assertEqual(r.returncode, 0, r.stderr)
            return r.stdout
        shutil.rmtree(self.proj / ".git")
        git("init", "-q"); git("config", "user.email", "t@example.com"); git("config", "user.name", "t")
        original = "proiect vechi: été\n".encode("latin-1")   # not UTF-8: undo must keep the bytes
        (self.proj / "README.md").write_bytes(original)
        git("add", "-A"); git("commit", "-qm", "start")
        self.chat("@claude salut")
        self.serve(MOCK_EDIT_CLAUDE="README.md")
        self.login()
        root = str(self.proj)
        status, body = self.post_json("/api/send", {"root": root, "text": "@claude scrie în README"})
        self.assertEqual(status, 200, body)
        seq = body["seq"]
        entries = self.wait_idle(root, seq)
        reply = next(e for e in entries if e.get("replyTo") == seq)
        self.assertIn("Modificări: 1 fișier · +1 −0", reply["html"])
        self.assertIn("Cere review lui Codex", reply["html"])
        saved = self.home / ".aibrain/turns" / str(self.sql("SELECT id FROM chat_threads")[0][0]) / f"{reply['seq']}.diff"
        self.assertIn(f"diff-ul turului e în {saved}", reply["html"])
        # The diff is saved with the answer: git gc and an emptied snapshot store change nothing.
        git("gc", "-q", "--prune=now")
        shutil.rmtree(self.proj / ".git/aibrain-objects")
        d = self.get_json(f"/api/diff?root={root}&seq={reply['seq']}")
        self.assertIn("README.md", d["html"])
        self.assertIn("+claude: scrie în README", d["html"])
        self.assertIn("revert-btn", d["html"])
        self.assertIn("claude: scrie în README".encode(), (self.proj / "README.md").read_bytes())
        status, body = self.post_json("/api/revert", {"root": root, "seq": reply["seq"]})
        self.assertEqual(status, 200, body)
        # The undo line names the answer, so every open screen marks it.
        marker = self.get_json(f"/api/thread?root={root}&after={body['seq'] - 1}")["entries"][0]
        self.assertIn(f'data-reverts="{reply["seq"]}"', marker["html"])
        self.assertEqual((self.proj / "README.md").read_bytes(), original)
        status, body = self.post_json("/api/revert", {"root": root, "seq": reply["seq"]})
        self.assertEqual(status, 409)
        self.assertIn("deja anulate", body["error"])
        # The agents learn about it with the next message.
        status, body = self.post_json("/api/send", {"root": root, "text": "@claude continuă"})
        self.assertEqual(status, 200, body)
        self.wait_idle(root, body["seq"])
        last = [json.loads(l) for l in self.log.read_text().splitlines()][-1]
        self.assertIn("Utilizatorul a anulat modificările", last["stdin"])

    @unittest.skipUnless(shutil.which("node"), "node lipsește (verifică criptarea notificărilor)")
    def test_push_notification_when_an_agent_finishes(self):
        """A subscribed browser gets an encrypted, VAPID-signed notification for each answer; gone ones are dropped."""
        import base64, http.server, threading
        check = str(Path(__file__).with_name("push_check.mjs"))
        got, lock = [], threading.Lock()

        class Push(http.server.BaseHTTPRequestHandler):
            def do_POST(self):
                body = self.rfile.read(int(self.headers["Content-Length"]))
                with lock:
                    got.append((self.path, dict(self.headers), body))
                self.send_response(410 if self.path == "/gone" else 201)
                self.send_header("Content-Length", "0")
                self.end_headers()

            def log_message(self, *a):
                pass

        push = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Push)
        threading.Thread(target=push.serve_forever, daemon=True).start()
        self.addCleanup(push.server_close)
        self.addCleanup(push.shutdown)
        origin = f"http://127.0.0.1:{push.server_address[1]}"

        def keys():
            return json.loads(subprocess.run(["node", check, "keys"], capture_output=True, text=True, check=True).stdout)

        self.chat("@claude salut")
        self.env["AIBRAIN_WEB_PUSH_LOOPBACK"] = "1"   # the test push service listens on localhost
        first = self.serve()
        self.login()
        root = str(self.proj)
        info = self.get_json("/api/push")
        self.assertEqual(info["count"], 0)
        k = keys()
        status, body = self.post_json("/api/push/subscribe",
                                      {"endpoint": origin + "/sub/1", "keys": {"p256dh": k["p256dh"], "auth": k["auth"]}})
        self.assertEqual(status, 200, body)
        gone = keys()
        self.post_json("/api/push/subscribe", {"endpoint": origin + "/gone", "keys": {"p256dh": gone["p256dh"], "auth": gone["auth"]}})
        self.assertEqual(self.get_json("/api/push")["count"], 2)
        # Bad subscriptions are refused.
        status, _ = self.post_json("/api/push/subscribe", {"endpoint": "ftp://x/y", "keys": {"p256dh": k["p256dh"], "auth": k["auth"]}})
        self.assertEqual(status, 400)
        status, _ = self.post_json("/api/push/subscribe", {"endpoint": origin + "/x", "keys": {"p256dh": "AAAA", "auth": k["auth"]}})
        self.assertEqual(status, 400)
        # Key and subscriptions: only the user can read them.
        key_file = self.token_file.parent / "web-push-key"
        self.assertEqual(oct(key_file.stat().st_mode & 0o777), "0o600")
        self.assertEqual(oct((self.token_file.parent / "web-push-subscriptions.json").stat().st_mode & 0o777), "0o600")

        status, body = self.post_json("/api/send", {"root": root, "text": "@claude gata?"})
        self.assertEqual(status, 200, body)
        self.wait_idle(root, body["seq"])
        end = time.time() + 20
        while time.time() < end and len(got) < 2:
            time.sleep(0.1)
        mine = [g for g in got if g[0] == "/sub/1"]
        self.assertEqual(len(mine), 1, got)
        _, headers, raw = mine[0]
        self.assertEqual(headers["Content-Encoding"], "aes128gcm")
        self.assertIn("TTL", headers)
        opened = subprocess.run(["node", check, "open"], capture_output=True, text=True, input=json.dumps({
            "priv": k["priv"], "auth": k["auth"], "body": base64.b64encode(raw).decode(),
            "authorization": headers["Authorization"], "audience": origin}))
        self.assertEqual(opened.returncode, 0, opened.stderr)
        note = json.loads(opened.stdout)
        self.assertEqual(note["title"], f"Claude a terminat · {self.proj.name}")
        self.assertIn("claude răspunde la: gata?", note["body"])
        self.assertEqual(note["root"], root)
        # The push service said 410 for the other one: it is forgotten.
        end = time.time() + 10
        while time.time() < end and self.get_json("/api/push")["count"] != 1:
            time.sleep(0.1)
        self.assertEqual(self.get_json("/api/push")["count"], 1)
        # The server's key survives a restart (subscriptions are bound to it).
        status, _, page = self.req("/sw.js", auth=False)
        self.assertEqual(status, 200)
        self.assertIn("showNotification", page)
        before = self.get_json("/api/push")["key"]
        first.terminate()
        first.wait(30)
        self.serve()
        self.login()
        self.assertEqual(self.get_json("/api/push")["key"], before)
        self.assertEqual(self.get_json("/api/push")["count"], 1)

    def test_topic_threads_work_apart_from_the_main_one(self):
        """A topic thread has its own worktree: its turns do not overlap the main thread's, undo does not wait."""
        def git(*args):
            r = subprocess.run(["git", *args], cwd=self.proj, capture_output=True, text=True, timeout=60)
            self.assertEqual(r.returncode, 0, r.stderr)
        shutil.rmtree(self.proj / ".git")
        git("init", "-q"); git("config", "user.email", "t@example.com"); git("config", "user.name", "t")
        (self.proj / "README.md").write_text("proiect\n")
        git("add", "-A"); git("commit", "-qm", "start")
        self.chat("@claude salut")
        self.serve(MOCK_EDIT_CLAUDE="A.txt", MOCK_EDIT_CODEX="B.txt", MOCK_DELAY_CLAUDE="1", MOCK_DELAY_CODEX="4")
        self.login()
        root = str(self.proj)
        self.assertEqual(self.post_json("/api/topic", {"root": root, "topic": "ui"})[0], 200)
        status, main = self.post_json("/api/send", {"root": root, "text": "@claude pe firul principal"})
        self.assertEqual(status, 200, main)
        status, ui = self.post_json("/api/send", {"root": root, "topic": "ui", "text": "@codex pe firul ui"})
        self.assertEqual(status, 200, ui)
        entries = self.wait_idle(root, main["seq"])
        reply = next(e for e in entries if e.get("replyTo") == main["seq"])
        self.assertNotIn("⚠", reply["html"])
        # Codex still works in the ui worktree: undoing the main thread's turn does not wait for it.
        status, body = self.post_json("/api/revert", {"root": root, "seq": reply["seq"]})
        self.assertEqual(status, 200, body)
        self.assertFalse((self.proj / "A.txt").exists())
        self.wait_idle(root, 0, topic="ui")
        self.assertEqual({r[0] for r in self.sql("SELECT overlap FROM chat_changes")}, {0})
        workdir = self.sql("SELECT workdir FROM chat_threads WHERE topic='ui'")[0][0]
        self.assertTrue((Path(workdir) / "B.txt").exists())
        self.assertFalse((self.proj / "B.txt").exists())

    def test_broken_push_key_keeps_the_server_up(self):
        self.chat("@claude salut")
        self.tmp.joinpath("web-push-key").write_text("nu e o cheie")
        self.serve()
        self.login()
        status, _, body = self.req("/api/push")
        self.assertEqual(status, 503, body)
        self.assertEqual(self.get_json(f"/api/thread?root={self.proj}")["count"], 2)

    def test_topic_thread_branch_commit_merge(self):
        """A topic thread's branch: status, commit, merge into the project; a conflict leaves the project as it was."""
        def git(*args, cwd=None):
            r = subprocess.run(["git", *args], cwd=cwd or self.proj, capture_output=True, text=True, timeout=60)
            self.assertEqual(r.returncode, 0, r.stderr)
            return r.stdout
        shutil.rmtree(self.proj / ".git")
        git("init", "-q", "-b", "main"); git("config", "user.email", "t@example.com"); git("config", "user.name", "t")
        (self.proj / "README.md").write_text("proiect\n")
        git("add", "-A"); git("commit", "-qm", "start")
        self.chat("@claude salut")
        self.serve(MOCK_EDIT_CLAUDE="README.md")
        self.login()
        root = str(self.proj)
        self.assertEqual(self.get_json(f"/api/branch?root={root}"), {})          # the main thread: no branch
        self.assertEqual(self.post_json("/api/topic", {"root": root, "topic": "ui"})[0], 200)
        b = self.get_json(f"/api/branch?root={root}&topic=ui")
        self.assertEqual((b["base"], b["dirty"], b["ahead"], b["behind"]), ("main", 0, 0, 0))
        status, body = self.post_json("/api/send", {"root": root, "topic": "ui", "text": "@claude schimbă"})
        self.assertEqual(status, 200, body)
        self.wait_idle(root, 0, topic="ui")
        self.assertEqual(self.get_json(f"/api/branch?root={root}&topic=ui")["dirty"], 1)
        self.assertEqual((self.proj / "README.md").read_text(), "proiect\n")      # the project is untouched
        status, body = self.post_json("/api/merge", {"root": root, "topic": "ui"})
        self.assertEqual(status, 409)
        self.assertIn("commit", body["error"])
        status, body = self.post_json("/api/commit", {"root": root, "topic": "ui", "message": "ui: schimbare"})
        self.assertEqual(status, 200, body)
        self.assertIn("ui: schimbare", body["message"])
        b = self.get_json(f"/api/branch?root={root}&topic=ui")
        self.assertEqual((b["dirty"], b["ahead"]), (0, 1))
        status, body = self.post_json("/api/merge", {"root": root, "topic": "ui"})
        self.assertEqual(status, 200, body)
        self.assertIn("claude: schimbă", (self.proj / "README.md").read_text())
        self.assertIn("ui: schimbare", git("log", "--oneline"))
        # The git lines are in the thread, and the agents get them.
        lines = [e["html"] for e in self.get_json(f"/api/thread?root={root}&topic=ui")["entries"]]
        self.assertTrue(any("Commit " in h for h in lines) and any("am făcut merge" in h for h in lines))
        # A conflict: the project changed the same line meanwhile.
        status, body = self.post_json("/api/send", {"root": root, "topic": "ui", "text": "@claude iar"})
        self.wait_idle(root, 0, topic="ui")
        self.post_json("/api/commit", {"root": root, "topic": "ui", "message": "ui: iar"})
        with open(self.proj / "README.md", "a") as f:
            f.write("schimbat în main\n")
        git("commit", "-qam", "main schimbat")
        status, body = self.post_json("/api/merge", {"root": root, "topic": "ui"})
        self.assertEqual(status, 409)
        self.assertIn("conflicte", body["error"])
        self.assertEqual(git("status", "--porcelain"), "")                       # nothing half-merged
        self.assertFalse((self.proj / ".git/MERGE_HEAD").exists())
        status, body = self.post_json("/api/update", {"root": root, "topic": "ui"})
        self.assertEqual(status, 200, body)
        self.assertIn("README.md", body["message"])                               # the conflict, in the worktree
        workdir = self.sql("SELECT workdir FROM chat_threads WHERE topic='ui'")[0][0]
        self.assertIn("<<<<<<<", (Path(workdir) / "README.md").read_text())
        self.assertNotIn("<<<<<<<", (self.proj / "README.md").read_text())

    def test_rewind_to_before_a_message(self):
        """↺ Revino: every later turn's changes are undone, newest first; a stuck one undoes nothing."""
        def git(*args):
            r = subprocess.run(["git", *args], cwd=self.proj, capture_output=True, text=True, timeout=60)
            self.assertEqual(r.returncode, 0, r.stderr)
        shutil.rmtree(self.proj / ".git")
        git("init", "-q"); git("config", "user.email", "t@example.com"); git("config", "user.name", "t")
        (self.proj / "README.md").write_text("proiect\n")
        git("add", "-A"); git("commit", "-qm", "start")
        self.chat("@claude salut")
        self.serve(MOCK_EDIT_CLAUDE="README.md", MOCK_EDIT_CODEX="B.txt")
        self.login()
        root = str(self.proj)
        asked, replies, states = [], [], []
        for text in ("@claude unu", "@claude doi", "@claude trei", "@claude patru"):
            states.append((self.proj / "README.md").read_text())
            status, body = self.post_json("/api/send", {"root": root, "text": text})
            self.assertEqual(status, 200, body)
            entries = self.wait_idle(root, body["seq"])
            asked.append(body["seq"])
            replies.append(next(e for e in entries if e.get("replyTo") == body["seq"]))
        self.assertIn(f'class="act rewind-btn" data-seq="{asked[1]}"', replies[1]["html"])
        self.assertIn(f"↺ Revino înainte de #{asked[1]}", replies[1]["html"])
        # The last one undone on its own: the rewind skips it.
        self.assertEqual(self.post_json("/api/revert", {"root": root, "seq": replies[3]["seq"]})[0], 200)
        status, body = self.post_json("/api/rewind", {"root": root, "seq": asked[1]})
        self.assertEqual(status, 200, body)
        self.assertEqual(body["reverted"], [replies[1]["seq"], replies[2]["seq"]])
        self.assertEqual((self.proj / "README.md").read_text(), states[1])
        marker = self.get_json(f"/api/thread?root={root}&after={body['seq'] - 1}")["entries"][0]
        self.assertIn(f'data-reverts="{replies[1]["seq"]} {replies[2]["seq"]}"', marker["html"])
        self.assertIn(f"de dinainte de #{asked[1]}", marker["html"])
        reverted = dict(self.sql("SELECT seq, reverted FROM chat_changes"))
        self.assertEqual([reverted[r["seq"]] for r in replies], [0, 1, 1, 1])
        status, body = self.post_json("/api/rewind", {"root": root, "seq": asked[1]})
        self.assertEqual(status, 409)
        self.assertIn("nicio modificare de anulat", body["error"])
        # Two more turns (README by Claude, B.txt by Codex); the user then edits Claude's line.
        status, c5 = self.post_json("/api/send", {"root": root, "text": "@claude cinci"})
        self.wait_idle(root, c5["seq"])
        status, c6 = self.post_json("/api/send", {"root": root, "text": "@codex șase"})
        self.wait_idle(root, c6["seq"])
        b_txt = (self.proj / "B.txt").read_text()
        readme = (self.proj / "README.md").read_text().replace("cinci", "CINCI de mână")
        (self.proj / "README.md").write_text(readme)
        status, body = self.post_json("/api/rewind", {"root": root, "seq": c5["seq"]})
        self.assertEqual(status, 409)
        self.assertIn("puse la loc", body["error"])
        self.assertEqual((self.proj / "B.txt").read_text(), b_txt)          # Codex's turn is back
        self.assertEqual((self.proj / "README.md").read_text(), readme)
        self.assertEqual(self.sql("SELECT count(*) FROM chat_changes WHERE seq > ? AND reverted=1", c5["seq"]), [(0,)])

    def test_plan_from_the_page(self):
        """A plan message is tagged; its answer has "Aprobă planul", which writes the approval."""
        self.chat("@claude salut")
        self.serve()
        self.login()
        root = str(self.proj)
        status, body = self.post_json("/api/send", {"root": root, "text": "/plan @claude cum facem?"})
        self.assertEqual(status, 200, body)
        entries = self.wait_idle(root, 2)
        user = next(e for e in entries if e["seq"] == body["seq"])
        self.assertIn('<span class="plan-tag">plan</span>', user["html"])
        reply = next(e for e in entries if e.get("replyTo") == body["seq"])
        self.assertIn("PLANUL: 1. citesc", reply["html"])
        self.assertIn("· plan", reply["html"])
        self.assertIn(f'data-text="@claude Aprobat: implementează planul din răspunsul #{reply["seq"]}."', reply["html"])
        self.assertIn(">Aprobă planul</button>", reply["html"])
        # A usual answer has no approval.
        self.assertNotIn("Aprobă planul", self.get_json(f"/api/thread?root={root}")["entries"][1]["html"])

    def test_checks_from_the_page(self):
        """/check and !cmd from the page: a check shows as running, then its line; Stop ends it."""
        def git(*args):
            r = subprocess.run(["git", *args], cwd=self.proj, capture_output=True, text=True, timeout=60)
            self.assertEqual(r.returncode, 0, r.stderr)
        shutil.rmtree(self.proj / ".git")
        git("init", "-q"); git("config", "user.email", "t@example.com"); git("config", "user.name", "t")
        (self.proj / "README.md").write_text("proiect\n")
        git("add", "-A"); git("commit", "-qm", "start")
        self.chat("@claude salut")
        self.serve(MOCK_EDIT_CLAUDE="README.md")
        self.login()
        root = str(self.proj)
        status, body = self.post_json("/api/send", {"root": root, "text": "/check sleep 2; echo rupt; exit 1"})
        self.assertEqual(status, 200, body)
        self.assertGreater(body["seq"], 0)
        status, sent = self.post_json("/api/send", {"root": root, "text": "@claude schimbă"})
        self.assertEqual(status, 200, sent)
        # While the check runs, the thread says so (and the page keeps waiting for it).
        seen = None
        for _ in range(60):
            r = self.get_json(f"/api/thread?root={root}&after=0")
            seen = [x for x in r["running"] if x["agent"] == "check"]
            if seen:
                break
            time.sleep(0.2)
        self.assertTrue(seen, "verificarea nu apare ca în curs")
        self.assertIn("verificare după #", seen[0]["html"])
        self.assertIn('id="p-check-', seen[0]["html"])
        entries = self.wait_idle(root, sent["seq"])
        line = [e for e in entries if "check-line" in e["html"]]
        self.assertEqual(len(line), 1, [e["html"][:80] for e in entries])
        html = line[0]["html"]
        self.assertIn("❌ pică (cod 1)", html)
        self.assertIn("<pre>rupt</pre>", html)
        self.assertIn("Trimite eroarea lui Claude", html)
        self.assertIn("Trimite eroarea lui Codex", html)
        self.assertIn(f"@claude Verificarea de la #{line[0]['seq']} pică.", html)
        # By hand: answered at once, its line when it ends.
        status, body = self.post_json("/api/send", {"root": root, "text": "!echo de mână"})
        self.assertEqual((status, body), (200, {"seq": 0}))
        entries = self.wait_idle(root, line[0]["seq"])
        self.assertIn("Comanda echo de mână: <b class=\"verdict\">✅ cod 0</b>", entries[-1]["html"])
        self.assertIn("<details class=\"check-out\" open>", entries[-1]["html"])
        status, body = self.post_json("/api/send", {"root": root, "text": "!"})
        self.assertEqual(status, 400)
        # Stop ends a check like an agent.
        status, body = self.post_json("/api/send", {"root": root, "text": "!sleep 30"})
        time.sleep(1.5)
        self.assertEqual(self.post_json("/api/stop", {})[0], 200)
        entries = self.wait_idle(root, entries[-1]["seq"], timeout=15)
        self.assertIn("❌ oprită (oprit de utilizator)", entries[-1]["html"])

    def test_threads_by_topic(self):
        """The picker lists every thread; a new topic of a known project; messages stay in their thread."""
        self.chat("@claude salut")
        self.serve()
        self.login()
        root = str(self.proj)
        threads = self.get_json("/api/threads")
        self.assertEqual([(t["root"], t["topic"], t["name"]) for t in threads], [(root, "", self.proj.name)])
        status, body = self.post_json("/api/topic", {"root": root, "topic": " cache  nou "})
        self.assertEqual(status, 200, body)
        self.assertEqual(body["topic"], "cache nou")
        status, body = self.post_json("/api/send", {"root": root, "topic": "cache nou", "text": "@claude pe alt fir"})
        self.assertEqual(status, 200, body)
        self.assertEqual(body["seq"], 1)
        entries = self.wait_idle(root, 0, topic="cache nou")
        self.assertEqual([e["author"] for e in entries], ["user", "claude"])
        names = [t["name"] for t in self.get_json("/api/threads")]
        self.assertEqual(names, [f"{self.proj.name} · cache nou", self.proj.name])   # most recent first
        r = self.get_json(f"/api/thread?root={root}&topic=cache%20nou")
        self.assertEqual(r["count"], 2)
        self.assertEqual(self.get_json(f"/api/thread?root={root}")["count"], 2)
        # La secunda zero, timpul UTC salvat de Java nu conține câmpul secundelor.
        # Verificăm ambele ordine și departajarea prin id la același moment.
        minut, ulterior = "2026-12-23T06:35Z", "2026-12-23T06:35:02Z"
        for principal, nou, ordine in [(minut, ulterior, ["cache nou", ""]),
                                       (ulterior, minut, ["", "cache nou"]),
                                       (minut, minut, ["cache nou", ""])]:
            with self.subTest(principal=principal, nou=nou):
                with closing(sqlite3.connect(self.db)) as db:
                    db.executemany("UPDATE chat_threads SET updated_at=? WHERE topic=?",
                                   [(principal, ""), (nou, "cache nou")])
                    db.commit()
                self.assertEqual([t["topic"] for t in self.get_json("/api/threads")], ordine)

        # Unknown topic or project: refused; a topic needs a project that already has a thread.
        status, _, _ = self.req(f"/api/thread?root={root}&topic=altul")
        self.assertEqual(status, 404)
        status, _ = self.post_json("/api/topic", {"root": str(self.tmp), "topic": "x"})
        self.assertEqual(status, 404)
        status, _ = self.post_json("/api/topic", {"root": root, "topic": "   "})
        self.assertEqual(status, 400)

    def test_wait_idle_uses_delivered_sequence(self):
        """Mesajul 4 apare în bază între citirea listei și cea a totalului."""
        from unittest.mock import patch
        from urllib.parse import parse_qs, urlsplit

        def pagina(path):
            after = int(parse_qs(urlsplit(path).query)["after"][0])
            self.assertIn(after, (2, 3))
            return {"entries": [{"seq": after + 1}], "count": 4, "sig": "m0",
                    "running": ["claude"] if after == 2 else [], "queued": []}

        with patch.object(self, "get_json", side_effect=pagina):
            self.assertEqual(self.wait_idle(str(self.proj), 2), [{"seq": 3}, {"seq": 4}])

    def test_stop_and_new(self):
        self.chat("@claude salut")
        self.serve(MOCK_DELAY_CLAUDE="40")
        self.login()
        root = str(self.proj)
        status, body = self.post_json("/api/send", {"root": root, "text": "@claude ceva lung"})
        self.assertEqual(status, 200, body)
        seq = body["seq"]
        status, body = self.post_json("/api/send", {"root": root, "text": "@claude în coadă"})
        self.assertEqual(status, 200, body)
        self.assertTrue(body["queued"])
        # Așteptăm primul pas al procesului simulat și confirmăm că al doilea mesaj încă așteaptă.
        sig = ""
        deadline = time.monotonic() + 30
        while time.monotonic() < deadline:
            state = self.get_json(f"/api/thread?root={root}&after={seq}&sig={sig}&wait=1")
            self.assertEqual([q["id"] for q in state["queued"]], [body["queued"]])
            if any(r["agent"] == "claude" and r["seq"] == seq and r["n"] > 0 for r in state["running"]):
                break
            sig = state["sig"]
        else:
            self.fail("Claude nu a raportat niciun pas înainte de Stop")
        status, _ = self.post_json("/api/stop", {})
        self.assertEqual(status, 200)
        entries = self.wait_idle(root, 2, timeout=30)
        reply = entries[-1]
        self.assertEqual(reply["author"], "claude")
        self.assertEqual(reply["replyTo"], seq)
        self.assertEqual([e["seq"] for e in entries], [seq, seq + 1])
        self.assertIn("EȘUAT", reply["html"])
        self.assertIn("oprit de utilizator", reply["html"])
        self.assertEqual(self.sql("SELECT count(*) FROM chat_messages WHERE text='în coadă'"), [(0,)])   # Stop emptied the queue
        status, body = self.post_json("/api/send", {"root": root, "text": "/new"})
        self.assertEqual(status, 200, body)
        self.assertEqual(self.sql("SELECT author FROM chat_messages WHERE seq=?", body["seq"]), [("system",)])

    def test_older_pages(self):
        self.chat("@claude unu", "@codex doi", "@claude trei")
        self.serve()
        self.login()
        root = str(self.proj)
        older = self.get_json(f"/api/older?root={root}&before=3")
        self.assertEqual([e["seq"] for e in older["entries"]], [1, 2])
        self.assertEqual(self.get_json(f"/api/older?root={root}&before=1")["entries"], [])
        self.assertEqual(self.req(f"/api/older?root={root}&before=x")[0], 400)


if __name__ == "__main__":
    unittest.main(verbosity=1)
