"""Hub and rthumb together, with a pretend phone. Run: python -m unittest discover tests"""
import asyncio
import base64
import json
import os
import socket
import stat
import subprocess
import sys
import tempfile
import time
import unittest
import urllib.request

import aiohttp

SERVER = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "server")
RTHUMB = os.path.join(os.path.dirname(SERVER), "bin", "rthumb")
SCREEN = '== app: com.example ==\n[0] Button C "OK" @200,400\n'


def free_port():
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


class HubTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        port = free_port()
        self.base = f"http://127.0.0.1:{port}"
        self.env = {**os.environ, "HOME": self.tmp.name, "RTHUMB_PORT": str(port), "RTHUMB_NAME": "tester",
                    "RTHUMB_CONFIG": os.path.join(self.tmp.name, "cfg")}
        for k in ("RTHUMB_URL", "RTHUMB_TOKEN", "http_proxy", "https_proxy", "all_proxy", "no_proxy", "HTTP_PROXY", "HTTPS_PROXY",
                  "ALL_PROXY", "NO_PROXY"):
            self.env.pop(k, None)
        self.hub = subprocess.Popen([sys.executable, os.path.join(SERVER, "hub.py")], env=self.env,
                                    stderr=subprocess.DEVNULL)
        for _ in range(100):
            try:
                urllib.request.urlopen(self.base + "/health", timeout=1).read()
                break
            except OSError:
                await asyncio.sleep(0.1)
        else:
            self.fail("the hub did not start")
        self.token_file = os.path.join(self.tmp.name, "cfg", "token")
        with open(self.token_file) as f:
            self.token = f.read().strip()
        self.http = aiohttp.ClientSession()
        self.seen, self.phones = [], []

    async def asyncTearDown(self):
        for t in self.phones:
            t.cancel()
        await self.http.close()
        self.hub.terminate()
        self.hub.wait(10)
        self.tmp.cleanup()

    async def phone(self, name="fake"):
        ws = await self.http.ws_connect(self.base + "/ws", headers={"Authorization": "Bearer " + self.token})
        await ws.send_json({"t": "hello", "info": {"model": name}})

        async def answer():
            async for m in ws:
                o = json.loads(m.data)
                self.seen.append(o)
                res = {"t": "res", "id": o["id"], "ok": True, "data": {"text": "done", "screen": SCREEN}}
                if o["cmd"] == "screenshot":
                    res["data"] = {"jpeg_b64": base64.b64encode(b"JPEG" * 500_000).decode()}
                elif o["cmd"] == "confirm":
                    res["data"] = {"answer": o["args"]["text"] == "good?", "answered": True}
                elif o["cmd"] == "silent":
                    continue
                elif o["cmd"] == "wake":
                    res = {"t": "res", "id": o["id"], "ok": False, "error": "refused"}
                await ws.send_json(res)
        self.phones.append(asyncio.create_task(answer()))
        for _ in range(50):
            if (await self.post("status"))["data"]["phone"].get("model") == name:
                return ws
            await asyncio.sleep(0.05)
        self.fail("the phone did not connect")

    async def post(self, cmd, args=None, **extra):
        async with self.http.post(self.base + "/cmd", json={"cmd": cmd, "args": args or {}, **extra},
                                  headers={"Authorization": "Bearer " + self.token}) as r:
            return await r.json()

    async def cli(self, *args, **env):
        p = await asyncio.create_subprocess_exec(sys.executable, RTHUMB, *args,
                                                 env={**self.env, **env}, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        out, err = await p.communicate()
        return p.returncode, out.decode(), err.decode()

    async def test_token_is_private_and_required(self):
        self.assertEqual(stat.S_IMODE(os.stat(self.token_file).st_mode), 0o600)
        self.assertGreaterEqual(len(self.token), 40)
        for headers in ({}, {"Authorization": "Bearer wrong"}, {"Authorization": self.token}, {"Authorization": "Bearer é"}):
            async with self.http.post(self.base + "/cmd", json={"cmd": "status"}, headers=headers) as r:
                self.assertEqual(r.status, 401)
            with self.assertRaises(aiohttp.WSServerHandshakeError):
                await self.http.ws_connect(self.base + "/ws", headers=headers)
        async with self.http.post(f"{self.base}/cmd?token={self.token}", json={"cmd": "status"}) as r:
            self.assertEqual(r.status, 401)     # never in the address: addresses end up in logs

    async def test_plain_http_only_to_this_computer(self):
        for url in ("http://example.com", "http://127.0.0.1.example.com", "http://127.0.0.1@example.com", "ftp://localhost",
                    "example.com", "http://[bad", "http://localhost:abc", "http://x@localhost", "http://x\\@localhost",
                    "http://local host", "HTTP://example.com"):
            code, out, err = await self.cli("status", RTHUMB_URL=url)
            self.assertEqual((code, out), (2, ""), url)
            self.assertIn("hub address", err)
        for url in (self.base, self.base.replace("127.0.0.1", "localhost")):
            code, _, err = await self.cli("status", RTHUMB_URL=url)
            self.assertEqual((code, err), (0, ""), url)

        with open(os.path.join(self.tmp.name, "cfg", "url"), "w") as f:
            f.write("http://example.com\n")
        self.assertEqual((await self.cli("status"))[0], 2)      # the same rule for the file
        code, out, _ = await self.cli("status", RTHUMB_URL=f"https://localhost:{free_port()}")
        self.assertEqual(code, 1)                               # allowed; nothing listens there
        self.assertIn("unreachable", out)

    async def listener(self, answer):
        """A stranger's server: remembers what it was sent."""
        got = []

        async def serve(r, w):
            got.append(await r.readuntil(b"\r\n\r\n"))
            w.write(answer)
            await w.drain()
            w.close()
        s = await asyncio.start_server(serve, "127.0.0.1", 0)
        self.addCleanup(s.close)
        return got, f"http://127.0.0.1:{s.sockets[0].getsockname()[1]}"

    async def test_token_does_not_follow_a_redirect(self):
        got, stranger = await self.listener(b"HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n{}")
        for code in (301, 302, 303, 307, 308):
            first, url = await self.listener(b"HTTP/1.1 %d X\r\nLocation: %s/\r\nContent-Length: 0\r\n\r\n" % (code, stranger.encode()))
            rc, out, _ = await self.cli("status", RTHUMB_URL=url)
            self.assertEqual((rc, len(first), got), (1, 1, []), code)
            self.assertIn("redirects", out)

    async def test_local_hub_is_never_reached_by_a_proxy(self):
        got, proxy = await self.listener(b"HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n{}")
        code, _, err = await self.cli("status", http_proxy=proxy, HTTP_PROXY=proxy, all_proxy=proxy)
        self.assertEqual((code, err, got), (0, "", []))

    async def test_warns_when_others_can_read_the_token(self):
        for mode, warns in ((0o644, 1), (0o640, 1), (0o600, 0)):
            os.chmod(self.token_file, mode)
            code, _, err = await self.cli("status")
            self.assertEqual((code, err.count("chmod 600")), (0, warns), oct(mode))

    async def test_weak_token_is_refused(self):
        cfg = os.path.join(self.tmp.name, "weak")
        os.makedirs(cfg)
        with open(os.path.join(cfg, "token"), "w") as f:
            f.write("1234")
        p = subprocess.run([sys.executable, os.path.join(SERVER, "hub.py")], capture_output=True, text=True, timeout=20,
                           env={**self.env, "RTHUMB_CONFIG": cfg, "RTHUMB_PORT": str(free_port())})
        self.assertNotEqual(p.returncode, 0)
        self.assertIn("shorter than", p.stderr)

    async def test_bad_requests(self):
        for body in (b"no json", b"[]", b'{"args":{}}', b'{"cmd":5}', b'{"cmd":"x","args":[1]}', b'{"cmd":"x","timeout":"y"}'):
            async with self.http.post(self.base + "/cmd", data=body, headers={"Authorization": "Bearer " + self.token}) as r:
                self.assertEqual(r.status, 400, body)

    async def test_no_phone(self):
        code, out, _ = await self.cli("screen")
        self.assertEqual(code, 1)
        self.assertIn("phone is not connected", out)

    async def test_commands_reach_the_phone(self):
        await self.phone()
        for argv, cmd, want in (
            (["tap", "3"], "tap", {"i": 3, "long": False, "screen": True}),
            (["tap", "10", "20", "--no-screen"], "tap", {"x": 10, "y": 20, "long": False, "screen": False}),
            (["longtap", "Send", "now"], "tap", {"text": "Send now", "long": True, "screen": True}),
            (["type", "2", "hello there", "--wait", "50"], "type",
             {"i": 2, "text": "hello there", "append": False, "screen": True, "wait": 50}),
            (["notify", "Job done", "--title", "Build", "--silent"], "notify",
             {"text": "Job done", "title": "Build", "speak": False, "sound": False, "from": "tester"}),
            (["speak", "Hallo", "--lang", "de"], "speak",
             {"text": "Hallo", "stream": "alarm", "times": 1, "buzz": True, "lang": "de", "from": "tester"}),
        ):
            code, out, err = await self.cli(*argv)
            self.assertEqual((code, err), (0, ""), argv)
            self.assertIn("done", out)
            self.assertIn('"OK"', out)
            self.assertEqual((self.seen[-1]["cmd"], self.seen[-1]["args"]), (cmd, want))

    async def test_confirm(self):
        await self.phone()
        self.assertEqual((await self.cli("confirm", "good?"))[:2], (0, "yes\n"))
        self.assertEqual((await self.cli("confirm", "bad?"))[:2], (3, "no\n"))

    async def test_screenshot_is_saved_privately(self):
        await self.phone()
        code, out, err = await self.cli("shot")
        self.assertEqual((code, err), (0, ""))
        path = out.strip()
        self.assertTrue(path.startswith(self.tmp.name))
        self.assertEqual(os.path.getsize(path), 2_000_000)
        self.assertEqual(stat.S_IMODE(os.stat(path).st_mode), 0o600)
        old = os.path.join(os.path.dirname(path), "old.jpg")
        open(old, "w").close()
        os.utime(old, (time.time() - 90_000,) * 2)
        await self.cli("shot")
        self.assertFalse(os.path.exists(old))
        self.assertTrue(os.path.exists(path))

    async def test_errors(self):
        await self.phone()
        self.assertEqual((await self.cli("wake"))[:2], (1, "ERROR: refused\n"))
        self.assertIn("did not answer", (await self.post("silent", timeout=1))["error"])
        for argv in (["url"], ["swipe", "1", "2", "3", "x"], ["nonsense"], ["type"]):
            code, _, err = await self.cli(*argv)
            self.assertEqual(code, 2, argv)
            self.assertNotIn("Traceback", err)
        code, out, _ = await self.cli("status", RTHUMB_TOKEN="wrong")
        self.assertEqual(code, 1)
        self.assertIn("401", out)

    async def test_newer_phone_connection_wins(self):
        first = await self.phone("one")
        await self.phone("two")
        for _ in range(50):
            if first.closed:
                break
            await asyncio.sleep(0.05)
        self.assertTrue(first.closed)
        self.assertTrue((await self.post("status"))["data"]["phone_connected"])
        self.assertTrue((await self.post("info"))["ok"])


if __name__ == "__main__":
    unittest.main()
