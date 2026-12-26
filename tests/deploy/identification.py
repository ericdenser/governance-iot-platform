#!/usr/bin/env python3
# Cloudflare answers 403 (error 1010) to Python's default identification: every request of check.py must carry its own.
# A server that does the same stands in for it.

import os
import sys
import threading
from http.server import BaseHTTPRequestHandler, HTTPServer

sys.dont_write_bytecode = True
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import check  # noqa: E402


class Edge(BaseHTTPRequestHandler):
    def answer(self):
        agent = self.headers.get("User-Agent", "")
        refused = not agent or agent.startswith("Python-urllib")
        if self.path == "/start" and not refused:
            self.send_response(302)
            self.send_header("Location", "/end")
        elif self.headers.get("Upgrade") and not refused:
            self.send_response(101)
        else:
            self.send_response(403 if refused else 200)
        self.end_headers()
        if self.headers.get("Upgrade") and not refused:
            # The broker's refusal of an unknown device, in one WebSocket frame
            self.wfile.write(b"\x82\x04" + b"\x20\x02\x00\x05")

    do_GET = do_POST = answer

    def log_message(self, *a):
        pass


server = HTTPServer(("127.0.0.1", 0), Edge)
threading.Thread(target=server.serve_forever, daemon=True).start()
base = f"127.0.0.1:{server.server_port}"
fails = 0


def ok(what, probe, expected):
    global fails
    try:
        got = probe()
    except OSError as e:
        got = str(e)
    if got == expected:
        print(f"ok    {what}")
    else:
        fails += 1
        print(f"FALHA {what}: veio {got!r}, esperado {expected!r}")


ok("identificação: página", lambda: check.get(f"http://{base}/")[0], 200)
ok("identificação: envio", lambda: check.get(f"http://{base}/", body=b"{}")[0], 200)
ok("identificação: depois de um redirecionamento", lambda: check.get(f"http://{base}/start", follow=True)[0::2], (200, f"http://{base}/end"))
# Only the stand-in on 127.0.0.1; a real installation uses wss
# nosemgrep: javascript.lang.security.detect-insecure-websocket.detect-insecure-websocket
ok("identificação: MQTT por WebSocket", lambda: check.mqtt_connect(f"ws://{base}/mqtt", "x"), 5)
sys.exit(1 if fails else 0)
