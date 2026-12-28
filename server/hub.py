#!/usr/bin/env python3
"""RemoteThumb hub: a small relay between the phone app and `rthumb`.

  the phone app   GET  /ws      one WebSocket, opened by the phone, kept open
  rthumb          POST /cmd     one phone command, answered with the phone's result
  anyone          GET  /health  {"ok": true}

/ws and /cmd need the header "Authorization: Bearer <token>". The token is made on the first
start and kept in ~/.config/remotethumb/token. Whoever has it can control the phone.

The hub listens on 127.0.0.1 only. Put https in front of it so the phone can reach it (README).
Settings (environment): RTHUMB_PORT (8790), RTHUMB_CONFIG (~/.config/remotethumb).
"""
import asyncio
import hmac
import json
import logging
import os
import secrets
import sys
import time
import uuid

from aiohttp import WSMsgType, web

CONFIG = os.path.expanduser(os.environ.get("RTHUMB_CONFIG", "~/.config/remotethumb"))
TOKEN_FILE = os.path.join(CONFIG, "token")
PORT = int(os.environ.get("RTHUMB_PORT", "8790"))
MIN_TOKEN = 24

log = logging.getLogger("hub")


def load_token():
    """The shared token; a new random one is created on the first start."""
    try:
        with open(TOKEN_FILE) as f:
            token = f.read().strip()
            if os.name == "posix" and os.fstat(f.fileno()).st_mode & 0o077:
                log.warning("other users of this computer may read the token. Run: chmod 600 %s", TOKEN_FILE)
    except FileNotFoundError:
        os.makedirs(CONFIG, mode=0o700, exist_ok=True)
        token = secrets.token_urlsafe(32)
        fd = os.open(TOKEN_FILE, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        with os.fdopen(fd, "w") as f:
            f.write(token + "\n")
        log.info("made a new token in %s", TOKEN_FILE)
    if len(token) < MIN_TOKEN:
        sys.exit(f"The token in {TOKEN_FILE} is shorter than {MIN_TOKEN} characters. "
                 "Delete the file and start the hub again to get a strong one.")
    return token


class Hub:
    def __init__(self, token):
        self.token = token
        self.phone = None           # the phone's WebSocket
        self.phone_info = {}
        self.pending = {}           # command id -> Future

    def authed(self, request):
        h = request.headers.get("Authorization", "")
        return h.startswith("Bearer ") and hmac.compare_digest(h[7:].encode(), self.token.encode())

    def phone_up(self):
        return self.phone is not None and not self.phone.closed

    async def command(self, cmd, args, timeout):
        ws = self.phone
        if not self.phone_up():
            return {"ok": False, "error": "phone is not connected (app closed, no network, or stopped by battery saver)"}
        cid = uuid.uuid4().hex
        fut = asyncio.get_running_loop().create_future()
        self.pending[cid] = fut
        try:
            await ws.send_str(json.dumps({"t": "cmd", "id": cid, "cmd": cmd, "args": args}))
            return await asyncio.wait_for(fut, timeout)
        except asyncio.TimeoutError:
            return {"ok": False, "error": f"phone did not answer within {timeout:g}s"}
        except ConnectionError:
            return {"ok": False, "error": "the connection to the phone broke while sending; it may or may not have run"}
        finally:
            self.pending.pop(cid, None)

    # ------------------------------------------------------------ handlers

    async def ws_handler(self, request):
        if not self.authed(request):
            log.warning("phone refused: wrong or missing token")
            return web.Response(status=401)
        ws = web.WebSocketResponse(heartbeat=30, max_msg_size=16 * 1024 * 1024)      # a screenshot is the largest message
        await ws.prepare(request)
        t0 = time.monotonic()
        old, self.phone = self.phone, ws
        if old is not None and not old.closed:
            await old.close()
        log.info("phone connected")
        try:
            async for msg in ws:
                if msg.type != WSMsgType.TEXT:
                    continue
                try:
                    o = json.loads(msg.data)
                except ValueError:
                    continue
                if not isinstance(o, dict):
                    continue
                if o.get("t") == "res":
                    fut = self.pending.get(o.get("id"))
                    if fut and not fut.done():
                        fut.set_result(o)
                elif o.get("t") == "hello":
                    self.phone_info = o.get("info", {})
        finally:
            why = "replaced by a newer connection" if self.phone is not ws else (
                repr(ws.exception()) if ws.exception() else f"close code {ws.close_code}")
            if self.phone is ws:
                self.phone = None
            log.info("phone disconnected after %ds: %s", time.monotonic() - t0, why)
        return ws

    async def cmd_handler(self, request):
        if not self.authed(request):
            return web.json_response({"ok": False, "error": "wrong or missing token"}, status=401)
        try:
            body = await request.json()
            cmd, args = body["cmd"], body.get("args") or {}
            timeout = min(max(float(body.get("timeout") or 40), 1), 600)
            if not isinstance(cmd, str) or not isinstance(args, dict):
                raise TypeError
        except (ValueError, KeyError, TypeError, AttributeError):
            return web.json_response({"ok": False, "error": 'send {"cmd": "..", "args": {..}}'}, status=400)
        if cmd == "status":
            return web.json_response({"ok": True, "data": {"phone_connected": self.phone_up(), "phone": self.phone_info}})
        res = await self.command(cmd, args, timeout)
        log.info("%s: %s", cmd[:30], "ok" if res.get("ok") else "failed")    # never the args or the answer
        return web.json_response({k: v for k, v in res.items() if k not in ("t", "id")})

    async def health(self, _request):
        return web.json_response({"ok": True})

    def app(self):
        app = web.Application(client_max_size=1024 * 1024)
        app.router.add_get("/ws", self.ws_handler)
        app.router.add_post("/cmd", self.cmd_handler)
        app.router.add_get("/health", self.health)
        return app


def main():
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
    logging.getLogger("aiohttp.access").setLevel(logging.WARNING)
    hub = Hub(load_token())
    log.info("listening on http://127.0.0.1:%d, token in %s", PORT, TOKEN_FILE)
    web.run_app(hub.app(), host="127.0.0.1", port=PORT, print=None)


if __name__ == "__main__":
    main()
