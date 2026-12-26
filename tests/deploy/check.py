#!/usr/bin/env python3
# Is this installation working? From the public addresses of the .env, without logging in or creating anything,
# so it is safe on the real one (tests/e2e/e2e.py is not). Used by make deploy before and after a change of version.
#
#   python3 tests/deploy/check.py [--env .env]

import argparse
import base64
import http.cookiejar
import json
import os
import re
import socket
import ssl
import struct
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
WAIT_S = int(os.environ.get("CHECK_WAIT_S", "40"))
NONE = "nenhum container desta pasta"
# Cloudflare refuses the default one of Python with a 403
AGENT = "governance-iot-check"
failures = []


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *a, **k):
        return None


def get(url, follow=False, body=None):
    """Status, text and address of the answer; status 0 when nobody answered."""
    handlers = [urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar())] if follow else [NoRedirect]
    headers = {"User-Agent": AGENT}
    if not follow:
        headers["X-Requested-With"] = "XMLHttpRequest"
    if body is not None:
        headers["Content-Type"] = "application/json"
    req = urllib.request.Request(url, data=body, headers=headers)
    try:
        r = urllib.request.build_opener(*handlers).open(req, timeout=10)
    except urllib.error.HTTPError as e:
        r = e
    except OSError as e:
        return 0, str(e), url
    try:
        return r.status, r.read().decode(errors="replace"), r.geturl()
    except OSError as e:
        return 0, str(e), url


def check(what, probe):
    """probe() gives (ok, detail); tried again for a while, because what just started may still be warming up."""
    end = time.time() + WAIT_S
    while True:
        try:
            ok, detail = probe()
        except (OSError, ValueError, KeyError, struct.error) as e:
            ok, detail = False, repr(e)
        if ok or time.time() > end:
            break
        time.sleep(2)
    print(("  ok    " if ok else "  FALHA ") + what + ("" if ok else f"  [{str(detail)[:200]}]"), flush=True)
    if not ok:
        failures.append(what)


def read_exactly(sock, n):
    data = b""
    while len(data) < n:
        part = sock.recv(n - len(data))
        if not part:
            raise OSError("a conexão foi fechada")
        data += part
    return data


def mqtt_text(value):
    raw = value.encode()
    return struct.pack(">H", len(raw)) + raw


def mqtt_connect(address, jwt):
    """Return code of the broker for this JWT (0 = accepted), over TCP or WebSocket."""
    url = urllib.parse.urlsplit(address)
    secure, web = url.scheme in ("wss", "mqtts"), url.scheme in ("ws", "wss")
    port = url.port or {"wss": 443, "ws": 80, "mqtts": 8883}.get(url.scheme, 1883)
    body = mqtt_text("MQTT") + bytes([4, 0xC2]) + struct.pack(">H", 30) + mqtt_text(f"deploy-check-{os.getpid()}") \
        + mqtt_text(jwt) + mqtt_text("unused")
    size, length = len(body), b""
    while True:
        size, digit = size >> 7, size & 0x7F
        length += bytes([digit | (0x80 if size else 0)])
        if not size:
            break
    packet = b"\x10" + length + body
    with socket.create_connection((url.hostname, port), timeout=10) as raw:
        sock = ssl.create_default_context().wrap_socket(raw, server_hostname=url.hostname) if secure else raw
        if web:
            sock.sendall(f"GET {url.path or '/'} HTTP/1.1\r\nHost: {url.netloc}\r\nUser-Agent: {AGENT}\r\n"
                         "Upgrade: websocket\r\nConnection: Upgrade\r\n"
                         f"Sec-WebSocket-Key: {base64.b64encode(os.urandom(16)).decode()}\r\nSec-WebSocket-Version: 13\r\n"
                         "Sec-WebSocket-Protocol: mqtt\r\n\r\n".encode())
            head = b""
            while not head.endswith(b"\r\n\r\n"):
                head += read_exactly(sock, 1)
            if b" 101 " not in head.split(b"\r\n")[0]:
                raise OSError(head.split(b"\r\n")[0].decode(errors="replace"))
            # A zero mask is allowed and leaves the content as it is
            n = len(packet)
            size = bytes([0x80 | n]) if n < 126 else bytes([0x80 | 126]) + struct.pack(">H", n)
            sock.sendall(b"\x82" + size + b"\0\0\0\0" + packet)
            read_exactly(sock, 2)
        else:
            sock.sendall(packet)
        answer = read_exactly(sock, 4)
        if answer[0] != 0x20:
            raise OSError(f"resposta inesperada do broker: {answer!r}")
        return answer[3]


class Settings:
    def __init__(self, path):
        self.env = {}
        with open(path) as f:
            for line in f:
                k, sep, v = line.strip().partition("=")
                if sep and not k.startswith("#"):
                    self.env[k] = v
        self.secrets = self.env.get("SECRETS_DIR") or os.path.join(os.path.dirname(os.path.abspath(path)), "secrets")

    def url(self, name, default=""):
        return (self.env.get(name) or default).replace("${HOST_IP}", self.env.get("HOST_IP", "")).rstrip("/")

    def secret(self, name):
        with open(os.path.join(self.secrets, name)) as f:
            return f.read()


def containers(version):
    """Every container of this folder is up, healthy, and the ones with our images run the chosen version."""
    out = subprocess.run(["docker", "ps", "-a", "--filter", "label=com.docker.compose.project.working_dir", "--format",
                          '{{.Label "com.docker.compose.project.working_dir"}}\t{{.Names}}\t{{.Image}}\t{{.State}}\t{{.Status}}'],
                         capture_output=True, text=True, check=True).stdout
    wrong, seen = [], 0
    for line in out.splitlines():
        folder, name, image, state, status = line.split("\t")
        if folder != ROOT and not folder.startswith(ROOT + "/"):
            continue
        seen += 1
        if state != "running" or "unhealthy" in status or "health: starting" in status:
            wrong.append(f"{name}: {status}")
        tag = image.rpartition(":")[2]
        if re.fullmatch("[0-9a-f]{7}|local", tag) and re.search("(^|/)iot-", image) and tag != version:
            wrong.append(f"{name} está em {tag}")
    return seen > 0 and not wrong, "; ".join(wrong) or NONE


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--env", default=os.path.join(ROOT, ".env"))
    cfg = Settings(ap.parse_args().env)
    front, keycloak, broker = cfg.url("FRONTEND_URL"), cfg.url("DEVICE_KEYCLOAK_URL"), cfg.url("DEVICE_MQTT_URI")

    if containers("") == (False, NONE):
        sys.exit("  FALHA a stack está parada: make up")
    check("containers no ar e saudáveis, todos na versão certa", lambda: containers(cfg.env.get("IMAGE_VERSION") or "local"))

    def screen():
        code, body, _ = get(front + "/")
        return code == 200 and 'id="app"' in body, code
    check("a tela abre", screen)

    def api():
        code, body, _ = get(front + "/api/devices")
        return code == 401, (code, body)
    check("a API responde e pede login", api)

    def login():
        code, body, url = get(front + "/oauth2/authorization/keycloak", follow=True)
        return code == 200 and url.startswith(keycloak) and 'id="kc-form-login"' in body, (code, url)
    check("a tela de login abre", login)

    # An empty request: the govApi refuses it before looking for any device
    def activation():
        code, body, _ = get(cfg.url("DEVICE_API_URL") + "/provisioning/activate", body=b"{}")
        return code == 400 and body.startswith("{"), (code, body)
    check("a ativação de device chega ao govApi", activation)

    def firmware():
        code, body, _ = get(f'{cfg.url("MINIO_PUBLIC_ENDPOINT")}/{cfg.env.get("MINIO_BUCKET") or "firmware"}/deploy-check')
        return code == 403 and "<Error>" in body, (code, body)
    check("o download de firmware responde e só abre com assinatura", firmware)

    def stranger():
        code = mqtt_connect(broker, "deploy-check")
        return code in (4, 5), f"código {code}"
    check("o broker responde aos devices e recusa um desconhecido", stranger)

    # The token of the agent stays inside the machine: taken from Keycloak and used on the local ports
    def member():
        host = cfg.env.get("PUBLIC_HOST_BIND") or "127.0.0.1"
        port, path = cfg.env.get("KEYCLOAK_HOST_PORT") or "8080", (cfg.env.get("KEYCLOAK_RELATIVE_PATH") or "").rstrip("/")
        form = urllib.parse.urlencode({"grant_type": "client_credentials", "client_id": "agent-mqtt",
                                       "client_secret": cfg.secret("AGENT_MQTT_CLIENT_SECRET")}).encode()
        address = f"http://{host}:{port}{path}/realms/IOT-REALM/protocol/openid-connect/token"
        with urllib.request.build_opener(urllib.request.ProxyHandler({})).open(address, data=form, timeout=10) as r:
            jwt = json.load(r)["access_token"]
        bind = next((cfg.env[k] for k in ("MQTT_TCP_HOST_BIND", "INTERNAL_HOST_BIND", "PUBLIC_HOST_BIND") if cfg.env.get(k)), host)
        code = mqtt_connect(f"mqtt://{'127.0.0.1' if bind == '0.0.0.0' else bind}:{cfg.env.get('MQTT_TCP_HOST_PORT') or 1883}", jwt)
        return code == 0, f"código {code}"
    check("o Keycloak dá um token e o broker aceita", member)

    if keycloak.startswith("https"):
        def closed():
            answers = {p: get(keycloak + p)[0] for p in ("/admin/", "/admin/master/console/", "/realms/master", "/metrics")}
            return all(a in (400, 404) for a in answers.values()), answers
        check("a administração do Keycloak está fechada", closed)

    running = subprocess.run(["docker", "ps", "-q", "--filter", "name=iot-monitoring-grafana"], capture_output=True, text=True).stdout
    if running.strip():
        public = cfg.url("GRAFANA_PUBLIC_URL")
        base = public or f'http://127.0.0.1:{cfg.env.get("GRAFANA_HOST_PORT") or 3300}'

        def grafana():
            code, body, _ = get(base + "/api/health")
            return code == 200 and '"ok"' in body, (code, body)
        check("o Grafana responde", grafana)
        if public and cfg.env.get("GRAFANA_LOGIN") != "senha":
            def grafana_login():
                code, body, url = get(base + "/login/generic_oauth", follow=True)
                return code == 200 and url.startswith(keycloak) and 'id="kc-form-login"' in body, (code, url)
            check("o login do Grafana leva ao Keycloak", grafana_login)

    print("Tudo certo" if not failures else f"{len(failures)} falha(s)")
    sys.exit(1 if failures else 0)


if __name__ == "__main__":
    main()
