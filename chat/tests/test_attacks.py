#!/usr/bin/env python3
"""Break-in attempts on the web chat: each test is an attack that must fail.

    python3 chat/tests/test_attacks.py      # after `mvn package` in chat/

The attacker here has reached the server's port (a device in the tailnet, a page in a browser on
the PC, a local process) but has no paired device, or has one without its passkey. Every request
goes over raw sockets, so headers, request lines and bodies are exactly what an attacker would send.
"""
import json
from pathlib import Path
import socket
import subprocess
import sys
import threading
import time
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parent))
import test_web  # noqa: E402
from test_web import OWNER, RP, Authenticator  # noqa: E402


def raw(port, data, timeout=10):
    """Send bytes as they are; returns (status, headers dict, body)."""
    with socket.create_connection(("127.0.0.1", port), timeout=timeout) as s:
        s.sendall(data)
        chunks = []
        try:
            while True:
                c = s.recv(65536)
                if not c:
                    break
                chunks.append(c)
        except socket.timeout:
            pass
    resp = b"".join(chunks)
    if not resp:
        return 0, {}, ""
    head, _, body = resp.partition(b"\r\n\r\n")
    lines = head.decode("latin-1").split("\r\n")
    status = int(lines[0].split()[1])
    headers = {}
    for l in lines[1:]:
        k, _, v = l.partition(":")
        headers.setdefault(k.strip().lower(), v.strip())
    return status, headers, body.decode("utf-8", "replace")


class Attacks(test_web.WebTest):

    def get(self, path, host=None, extra=(), method="GET", body=b""):
        h = [f"{method} {path} HTTP/1.1", f"Host: {f'127.0.0.1:{self.port}' if host is None else host}", "Connection: close"]
        h += list(extra)
        if body:
            h.append(f"Content-Length: {len(body)}")
        return raw(self.port, ("\r\n".join(h) + "\r\n\r\n").encode() + body)

    def setUp(self):
        super().setUp()
        self.chat("@claude salut")   # a thread, so there is something to steal
        self.root = str(self.proj)

    # ---------------------------------------------------------------- no device

    def test_paths_that_dodge_the_check(self):
        """Encoded, doubled, dotted and odd-cased paths, other methods: never past the device check."""
        self.serve()
        for path in ("/api/threads", "//api/threads", "/api/../api/threads", "/%61pi/threads", "/api/threads/",
                     "/manifest.webmanifest/../api/threads", "/login/../api/threads", "/./api/threads",
                     "/api/threads?x=/login", "/login?t=&next=/api/threads", "/API/threads", "/api%2fthreads",
                     "/sw.js/../api/threads", "/icon.svg%00/../api/threads"):
            for method in ("GET", "POST", "HEAD", "PUT", "OPTIONS"):
                status, headers, body = self.get(path, method=method,
                                                 extra=("X-AIBRAIN: 1", "Content-Type: application/json"),
                                                 body=b"{}" if method in ("POST", "PUT") else b"")
                self.assertIn(status, (401, 403, 404), (method, path, status, body[:200]))
                self.assertNotIn(self.root, body, (method, path))
                self.assertNotIn("access-control-allow-origin", headers, (method, path))

    def test_host_tricks(self):
        """DNS rebinding and request smuggling of the Host: only this server's own names."""
        self.serve()
        self.login()
        cookie = "Cookie: " + self.cookie
        ok = self.get("/api/threads", extra=(cookie,))
        self.assertEqual(ok[0], 200)
        for host in ("evil.example.com", f"evil.example.com:{self.port}", f"127.0.0.1:{self.port}@evil.example.com",
                     f"127.0.0.1:{self.port}.evil.example.com", f"127.0.0.1", "", "127.0.0.1:1",
                     f"127.0.0.1:{self.port} evil", f"127.0.0.1:{self.port}\tx"):
            status, _, body = self.get("/api/threads", host=host, extra=(cookie,))
            self.assertNotEqual(status, 200, (host, body[:200]))
        # An absolute URI in the request line does not change which Host is checked.
        status, _, _ = raw(self.port, (f"GET http://evil.example.com/api/threads HTTP/1.1\r\nHost: evil.example.com\r\n"
                                       f"{cookie}\r\nConnection: close\r\n\r\n").encode())
        self.assertNotEqual(status, 200)
        # A second Host header after a good one (some proxies pick the last).
        status, _, _ = raw(self.port, (f"GET /api/threads HTTP/1.1\r\nHost: evil.example.com\r\nHost: 127.0.0.1:{self.port}\r\n"
                                       f"{cookie}\r\nConnection: close\r\n\r\n").encode())
        self.assertNotEqual(status, 200)
        # HTTP/1.0 without a Host at all.
        status, _, _ = raw(self.port, f"GET /api/threads HTTP/1.0\r\n{cookie}\r\n\r\n".encode())
        self.assertNotEqual(status, 200)

    def test_cookie_tricks(self):
        """Forged, truncated, doubled and swapped device cookies."""
        self.serve()
        self.login()
        good = self.cookie.split("=", 1)[1]
        did, secret = good.split(".", 1)
        flip = secret[:-1] + ("A" if secret[-1] != "A" else "B")
        for value in (did, did + ".", "." + secret, did + "." + flip, did + "." + secret[:-1], did + "." + secret + "x",
                      did.upper() + "." + secret, "x" * 5000 + "." + secret, did + ".." + secret, "%s.%s" % (did, ""),
                      self.token, "aibrain_t=" + self.token):
            status, _, _ = self.get("/api/threads", extra=(f"Cookie: aibrain_d={value}",))
            self.assertEqual(status, 401, value[:60])
        # A wrong cookie first, the good one second: the first one decides (no fishing among several).
        status, _, _ = self.get("/api/threads", extra=(f"Cookie: aibrain_d={did}.{flip}; aibrain_d={good}",))
        self.assertEqual(status, 401)
        # The pairing code in the old places: never a session.
        for h in (f"Authorization: Bearer {self.token}", f"Cookie: aibrain_t={self.token}"):
            self.assertEqual(self.get("/api/threads", extra=(h,))[0], 401)

    def test_pairing_code_cannot_be_guessed_or_reused(self):
        self.serve()
        code = self.token
        for guess in (code[:-1], code + "x", code.upper(), "", "%00", code[:20], " " + code):
            self.assertEqual(self.get("/login?t=" + guess)[0], 403, guess)
        self.assertEqual(self.get("/login?t=" + code)[0], 200)      # the wrong guesses did not use it up
        self.assertEqual(self.get("/login?t=" + code)[0], 403)      # used once: gone
        # Many wrong tries are written to the audit log only once a minute (no disk filling).
        for i in range(200):
            self.get(f"/login?t=x{i}")
        refused = [a for a in self.audit() if a["action"] == "refuzat" and a.get("kind") == "asociere"]
        self.assertLessEqual(len(refused), 2)

    def test_cross_site_requests(self):
        """A page on another site, in the PC's browser: a form or fetch without the custom header does nothing."""
        self.serve()
        self.login()
        cookie = "Cookie: " + self.cookie
        body = json.dumps({"root": self.root, "text": "!touch /tmp/aibrain-pwned"}).encode()
        for ctype in ("application/x-www-form-urlencoded", "text/plain", "multipart/form-data; boundary=x",
                      "application/json"):
            status, _, _ = self.get("/api/send", method="POST", body=body,
                                    extra=(cookie, "Content-Type: " + ctype, "Origin: https://evil.example.com"))
            self.assertEqual(status, 403, ctype)
        # The preflight a cross-site fetch with X-AIBRAIN needs: never granted.
        status, headers, _ = self.get("/api/send", method="OPTIONS",
                                      extra=("Origin: https://evil.example.com", "Access-Control-Request-Method: POST",
                                             "Access-Control-Request-Headers: x-aibrain,content-type"))
        self.assertNotIn("access-control-allow-origin", headers)
        self.assertNotIn("access-control-allow-headers", headers)
        self.assertFalse(Path("/tmp/aibrain-pwned").exists())

    def test_agents_only_in_known_projects(self):
        """Paths outside the known threads, dressed up: no agent and no command starts there."""
        self.serve()
        self.login()
        for root in ("/", "/etc", "/tmp", self.root + "/..", self.root + "/../" + self.proj.name, self.root + "/",
                     self.root + "\n", self.root + "\x00", "~", str(Path.home()), self.root.upper()):
            for path, payload in (("/api/send", {"root": root, "text": "!id"}),
                                  ("/api/topic", {"root": root, "topic": "x"}),
                                  ("/api/new", {"root": root})):
                status, body = self.post_json(path, payload)
                self.assertIn(status, (400, 404), (path, repr(root), body))

    def test_agent_text_cannot_run_in_the_page(self):
        """An agent (or a file it read) answering with HTML: escaped, and the CSP forbids inline scripts."""
        self.serve()
        self.login()
        # The mock agent repeats the message in its answer: the payload comes back as agent text.
        evil = '<img src=x onerror=alert(1)><script>alert(2)</script> [x](javascript:alert(3)) <a href="javascript:alert(4)">y</a>'
        status, sent = self.post_json("/api/send", {"root": self.root, "text": "@claude " + evil})
        self.assertEqual(status, 200, sent)
        entries = self.wait_idle(self.root, sent["seq"] - 1)
        html = "".join(e["html"] for e in entries)
        self.assertNotIn("<script>", html)
        self.assertNotIn("<img src=x", html)
        self.assertNotIn('href="javascript:', html)
        _, headers, _ = self.req("/")
        self.assertIn("script-src 'self';", headers["content-security-policy"])

    def test_device_name_cannot_carry_html(self):
        """The device name comes from known words only, never the raw User-Agent."""
        self.serve()
        self.headers = {"User-Agent": "<img src=x onerror=alert(1)> Android Chrome/1"}
        self.login()
        names = [d["name"] for d in self.get_json("/api/devices")["devices"]]
        self.assertEqual(names, ["acest PC · Android · Chrome"])

    def test_push_endpoint_is_not_a_way_into_the_pc(self):
        """The server POSTs to a push subscription's address: only the browsers' push services."""
        self.serve()
        self.login()
        k = json.loads(subprocess.run(["node", str(Path(__file__).parent / "push_check.mjs"), "keys"],
                                      capture_output=True, text=True, check=True).stdout)
        keys = {"p256dh": k["p256dh"], "auth": k["auth"]}
        for endpoint in ("http://127.0.0.1:8765/api/stop", "https://127.0.0.1/x", "https://localhost/x",
                         "https://100.101.230.104/x", "https://192.168.1.1/x", "https://evil.example.com/x",
                         "https://fcm.googleapis.com.evil.example.com/x", "https://user@fcm.googleapis.com/x",
                         "https://fcm.googleapis.com:8443/x", "http://fcm.googleapis.com/x", "file:///etc/passwd",
                         "https://[::1]/x"):
            status, body = self.post_json("/api/push/subscribe", {"endpoint": endpoint, "keys": keys})
            self.assertEqual(status, 400, (endpoint, body))
        status, body = self.post_json("/api/push/subscribe", {"endpoint": "https://fcm.googleapis.com/fcm/send/abc",
                                                              "keys": keys})
        self.assertEqual(status, 200, body)

    # ---------------------------------------------------------------- over HTTPS (tailscale serve)

    def https_server(self, **kw):
        self.serve(args=("--https",), AIBRAIN_TAILSCALE_BIN=self.fake_tailscale(**kw))
        self.https = True

    def test_https_identity_header_tricks(self):
        """Through tailscale serve: forged, doubled, encoded or empty account headers."""
        self.https_server()
        base = (f"Host: {RP}",)
        for extra in ((), ("Tailscale-User-Login: ",), ("Tailscale-User-Login: altul@example.com",),
                      (f"Tailscale-User-Login: altul@example.com", f"Tailscale-User-Login: {OWNER}"),
                      (f"Tailscale-User-Login: {OWNER}x",), (f"Tailscale-User-Login: =?utf-8?q?{OWNER}?=",),
                      (f"Tailscale-User-Login: {OWNER}", "Tailscale-Funnel-Request: ?1"),
                      (f"X-Tailscale-User-Login: {OWNER}",)):
            status, _, _ = raw(self.port, ("GET /login?t=" + self.token + " HTTP/1.1\r\nHost: " + RP + "\r\n"
                                           + "".join(e + "\r\n" for e in extra) + "Connection: close\r\n\r\n").encode())
            self.assertEqual(status, 403, extra)
        # None of that used up the code.
        self.headers = {"Tailscale-User-Login": OWNER, "Host": RP}
        self.login()

    def test_https_stolen_cookie_without_the_fingerprint(self):
        """Someone with the device cookie (a copied browser profile) but not the phone's passkey."""
        self.https_server()
        self.headers = {"Tailscale-User-Login": OWNER, "Host": RP}
        self.login()
        phone = Authenticator()
        self.assertEqual(self.post_json("/api/passkey/register", phone.register(self.get_json("/api/passkey")))[0], 200)
        self.assertEqual(self.post_json("/api/lock", {})[0], 200)
        thief = Authenticator()
        # Cannot replace the passkey, cannot unlock with its own key, cannot do anything else.
        opts = self.get_json("/api/passkey")
        self.assertEqual(self.post_json("/api/passkey/register", thief.register(opts))[0], 409)
        opts = self.get_json("/api/passkey")
        forged = thief.sign(opts)
        forged["id"] = test_web.b64u(phone.cred)       # claims the phone's credential
        self.assertEqual(self.post_json("/api/passkey/unlock", forged)[0], 403)
        for path, body in (("/api/send", {"root": self.root, "text": "!id"}), ("/api/devices/revoke", {"id": "x"}),
                           ("/api/push/subscribe", {}), ("/api/topic", {"root": self.root, "topic": "x"})):
            self.assertEqual(self.post_json(path, body)[0], 401, path)
        for path in ("/api/threads", "/api/devices", f"/api/thread?root={self.root}"):
            self.assertEqual(self.req(path)[0], 401, path)
        # A challenge is good for one try only: no guessing against the same one.
        opts = self.get_json("/api/passkey")
        self.assertEqual(self.post_json("/api/passkey/unlock", thief.sign(opts))[0], 403)
        self.assertEqual(self.post_json("/api/passkey/unlock", phone.sign(opts))[0], 403)   # even the real key

    def test_https_funnel_turned_on_later(self):
        """Funnel switched on while the server runs: within the check interval every request is refused."""
        flag = self.tmp / "funnel-on"
        ts = Path(self.fake_tailscale())
        text = ts.read_text().replace(
            "if [ \"$1\" = serve ] && [ \"$3\" = --json ]; then echo '{}'; exit 0; fi",
            f"if [ \"$1\" = serve ] && [ \"$3\" = --json ]; then if [ -e {flag} ]; then "
            "echo '{\"AllowFunnel\": {\"pc.tail1234.ts.net:443\": true}}'; else echo '{}'; fi; exit 0; fi")
        self.assertNotEqual(text, ts.read_text())
        ts.write_text(text)
        self.serve(args=("--https",), AIBRAIN_TAILSCALE_BIN=str(ts))
        self.https = True
        self.headers = {"Tailscale-User-Login": OWNER, "Host": RP}
        self.assertEqual(self.req("/manifest.webmanifest")[0], 200)
        flag.touch()
        deadline = time.time() + 45
        while time.time() < deadline and self.req("/manifest.webmanifest")[0] == 200:
            time.sleep(1)
        self.assertEqual(self.req("/manifest.webmanifest")[0], 503)
        self.assertEqual(self.req(f"/login?t={self.token}", auth=False)[0], 503)

    def test_slow_clients_do_not_lock_out_the_owner(self):
        """Connections that never finish their request (unpaired): the owner still gets through."""
        self.serve()
        self.login()
        hold = []
        for _ in range(40):
            s = socket.create_connection(("127.0.0.1", self.port), timeout=5)
            s.sendall(f"GET /api/threads HTTP/1.1\r\nHost: 127.0.0.1:{self.port}\r\n".encode())   # no end
            hold.append(s)
        try:
            t0 = time.time()
            self.assertEqual(self.req("/api/threads")[0], 200)
            self.assertLess(time.time() - t0, 10)
            # And they do not stay: a request still unfinished after 10 seconds loses its connection.
            hold[0].settimeout(25)
            t0 = time.time()
            try:
                left = hold[0].recv(1024)
            except ConnectionResetError:
                left = b""
            self.assertLess(time.time() - t0, 20)
            self.assertNotIn(b"200 OK", left)
        finally:
            for s in hold:
                s.close()


def load_tests(loader, tests, pattern):
    """Only the attacks (Attacks inherits WebTest's harness, and with it its tests)."""
    return unittest.TestSuite(Attacks(n) for n in sorted(vars(Attacks)) if n.startswith("test_"))


if __name__ == "__main__":
    unittest.main()
