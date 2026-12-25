#!/usr/bin/env python3
# End-to-end check of a running stack (make setup), from the outside: browser login, a device's whole life
# over MQTT, telemetry read back, isolation between two farms, revocation.
#
#   pip install paho-mqtt==2.1.0
#   python3 tests/e2e/e2e.py [--env .env] [--zap-session FILE]
#
# Uses the public addresses of the .env, so it also runs behind an HTTPS proxy on a sub-path
# (SSL_CERT_FILE for a private certificate).
# Creates users, groups and a device with an "e2e-" name: run it on a disposable stack (the CI one).

import argparse
import base64
import hashlib
import hmac
import html
import http.cookiejar
import json
import os
import re
import secrets
import struct
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request

import paho.mqtt.client as mqtt

RUN = secrets.token_hex(3)
# DeviceState ordinals (event-handler)
PROVISIONING_SUCCESS, OPERATIONAL, COMMAND_COMPLETE = 5, 8, 19
failures = []


def check(ok, what, detail=""):
    print(("  ok   " if ok else "  FAIL ") + what + ("" if ok or not detail else f"  [{str(detail)[:300]}]"), flush=True)
    if not ok:
        failures.append(what)
    return ok


def need(ok, what, detail=""):
    if not check(ok, what, detail):
        sys.exit("cannot go on without the step above")


def wait_for(fn, timeout):
    end = time.time() + timeout
    while True:
        value = fn()
        if value or time.time() > end:
            return value
        time.sleep(0.5)


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *a, **k):
        return None


def send(opener, method, url, body=None, form=None, headers=None, timeout=20, raw=None):
    headers = dict(headers or {})
    data = raw
    if form is not None:
        data = urllib.parse.urlencode(form).encode()
    elif body is not None:
        data = json.dumps(body).encode()
        headers["Content-Type"] = "application/json"
    req = urllib.request.Request(url, data=data, method=method, headers=headers)
    try:
        r = opener.open(req, timeout=timeout)
    except urllib.error.HTTPError as e:
        r = e
    raw = r.read()
    try:
        return r.status, json.loads(raw), r.headers
    except ValueError:
        return r.status, raw.decode(errors="replace"), r.headers


PLAIN = urllib.request.build_opener(NoRedirect)


def one_time_code(secret):
    digest = hmac.new(secret.encode(), struct.pack(">Q", int(time.time()) // 30), hashlib.sha1).digest()
    at = digest[-1] & 15
    return f"{(struct.unpack('>I', digest[at:at + 4])[0] & 0x7FFFFFFF) % 1000000:06d}"


class Browser:
    """One person logged in through the SPA, the way a browser does it (session cookie, CSRF token)."""

    def __init__(self, front, bff):
        self.front, self.bff = front, bff
        self.second_factor = None
        self.jar = http.cookiejar.CookieJar()
        self.opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(self.jar))

    def cookie(self, name):
        return next((c.value for c in self.jar if c.name == name), None)

    def login(self, user, password):
        _, page, _ = send(self.opener, "GET", self.front + "/oauth2/authorization/keycloak")
        page = self.submit(page, "kc-form-login", username=user, password=password)
        if page is None:
            return False
        secret = re.search(r'id="totpSecret"[^>]*value="([^"]+)"', page)
        if secret:
            self.second_factor = html.unescape(secret.group(1))
            self.submit(page, "kc-totp-settings-form", totp=one_time_code(self.second_factor),
                        totpSecret=self.second_factor, userLabel="e2e")
        self.last = page
        _, me, _ = self.api("GET", "/me")
        return isinstance(me, dict) and me.get("authenticated") is True and me.get("username") == user

    def answer_code(self, secret):
        if self.submit(self.last, "kc-otp-login-form", otp=one_time_code(secret)) is None:
            return False
        _, me, _ = self.api("GET", "/me")
        return isinstance(me, dict) and me.get("authenticated") is True

    def submit(self, page, form_id, **fields):
        """Sends a Keycloak form of the page; what comes back, or None without that form."""
        form = next((f for f in re.findall(r"<form[^>]*>", str(page)) if f'id="{form_id}"' in f), None)
        if not form:
            return None
        action = html.unescape(re.search(r'action="([^"]+)"', form).group(1))
        return str(send(self.opener, "POST", action, form=fields)[1])

    def api(self, method, path, body=None, base=None, raw=None, content_type=None):
        headers = {"X-Requested-With": "XMLHttpRequest"}
        if content_type:
            headers["Content-Type"] = content_type
        if self.cookie("XSRF-TOKEN"):
            headers["X-XSRF-TOKEN"] = self.cookie("XSRF-TOKEN")
        return send(self.opener, method, (base or self.front + "/api") + path, body, headers=headers, raw=raw)

    def upload(self, path, filename, content, metadata):
        edge = secrets.token_hex(16)
        body = (f'--{edge}\r\nContent-Disposition: form-data; name="file"; filename="{filename}"\r\n'
                "Content-Type: application/octet-stream\r\n\r\n").encode() + content + (
                f'\r\n--{edge}\r\nContent-Disposition: form-data; name="metadata"\r\n'
                f"Content-Type: application/json\r\n\r\n{json.dumps(metadata)}\r\n--{edge}--\r\n").encode()
        return self.api("POST", path, raw=body, content_type=f"multipart/form-data; boundary={edge}")


# ── protobuf by hand: the field numbers are the contract with the firmware (agent-mqtt/src/main/proto) ──

def varint(v):
    out = bytearray()
    while True:
        out.append((v & 0x7F) | (0x80 if v > 0x7F else 0))
        v >>= 7
        if not v:
            return bytes(out)


def field(n, payload):
    payload = payload.encode() if isinstance(payload, str) else payload
    return varint(n << 3 | 2) + varint(len(payload)) + payload


def number(n, v):
    return varint(n << 3) + varint(v)


def telemetry(device_id, readings, ts_ms):
    msg = field(1, device_id)
    for key, value in readings.items():
        msg += field(2, field(1, key) + varint(2 << 3 | 5) + struct.pack("<f", value))
    return msg + number(3, ts_ms // 1000) + number(4, ts_ms)


def status(mac, state, detail=None):
    msg = field(1, mac) + field(2, "e2e") + number(4, state)
    if detail:
        msg += field(5, detail)
    return msg + number(6, int(time.time()))


class Device:
    def __init__(self, cfg, device_id, client_id, secret, mac):
        self.cfg, self.id, self.client_id, self.secret, self.mac = cfg, device_id, client_id, secret, mac
        self.commands = []

    def token(self):
        code, body, _ = send(PLAIN, "POST", self.cfg.keycloak + "/realms/IOT-REALM/protocol/openid-connect/token",
                             form={"grant_type": "client_credentials", "client_id": self.client_id,
                                   "client_secret": self.secret})
        return body["access_token"] if code == 200 else None

    def connect(self, jwt, client_id=None):
        """Connected client, or None when the broker refuses."""
        done, result = threading.Event(), []

        def on_connect(client, userdata, flags, reason, props):
            result.append(not reason.is_failure)
            done.set()

        broker = self.cfg.mqtt
        c = mqtt.Client(mqtt.CallbackAPIVersion.VERSION2, client_id=client_id or self.client_id,
                        transport="websockets" if broker.scheme in ("ws", "wss") else "tcp")
        if broker.scheme in ("ws", "wss"):
            c.ws_set_options(path=broker.path or "/")
        if broker.scheme in ("wss", "mqtts"):
            c.tls_set()
        c.username_pw_set(jwt, "unused")
        c.on_connect = on_connect
        c.on_message = lambda client, userdata, m: self.commands.append(json.loads(m.payload))
        c.connect(broker.hostname, broker.port or (443 if broker.scheme == "wss" else 1883), keepalive=30)
        c.loop_start()
        done.wait(15)
        if result[:1] == [True]:
            return c
        c.loop_stop()
        return None


def publish(client, topic, payload):
    info = client.publish(topic, payload, qos=1)
    info.wait_for_publish(10)
    return info.is_published()


class Cfg:
    def __init__(self, path):
        env = {}
        with open(path) as f:
            for line in f:
                k, sep, v = line.strip().partition("=")
                if sep and not k.startswith("#"):
                    env[k] = v
        self.host = env["HOST_IP"]
        # The addresses people and devices use
        front, bff, self.keycloak, device_api, broker, self.grafana = (
            env.get(k, "").replace("${HOST_IP}", self.host).rstrip("/")
            for k in ("FRONTEND_URL", "BFF_PUBLIC_URL", "DEVICE_KEYCLOAK_URL", "DEVICE_API_URL", "DEVICE_MQTT_URI", "GRAFANA_PUBLIC_URL"))
        self.front, self.bff, self.device_api, self.mqtt = front, bff, device_api, urllib.parse.urlsplit(broker)
        self.session_cookie = env.get("APP_SESSION_COOKIE_NAME") or "SESSION"
        self.second_factor = env.get("ADMIN_SECOND_FACTOR") == "true"
        folder = env.get("SECRETS_DIR") or os.path.join(os.path.dirname(os.path.abspath(path)), "secrets")
        with open(os.path.join(folder, "IOT_ADMIN_PASSWORD")) as f:
            self.admin_password = f.read()
        with open(os.path.join(folder, "GRAFANA_ADMIN_PASSWORD")) as f:
            self.grafana_password = f.read()


def surface(cfg):
    print("what is reachable without logging in")
    code, _, headers = send(PLAIN, "GET", cfg.front + "/")
    check(code == 200, "the SPA answers", code)
    check("frame-ancestors 'none'" in headers.get("Content-Security-Policy", ""), "the SPA sends its CSP")
    code, _, _ = send(PLAIN, "GET", cfg.front + "/api/devices", headers={"X-Requested-With": "XMLHttpRequest"})
    check(code == 401, "the API asks for a login", code)
    code, _, _ = send(PLAIN, "GET", cfg.device_api + "/provisioning/activate")
    check(code == 403, "device activation only takes POST", code)
    # Behind a proxy the login is public but the administration of Keycloak is not, however the address is written
    if cfg.keycloak.startswith("https"):
        for path in ("/admin/", "/admin/master/console/", "/%61dmin/master/console/", "/realms/master", "/realms/%6Daster",
                     "/realms/master;x/protocol/openid-connect/certs", "/realms;x/master", "//realms//master",
                     "/realms/IOT-REALM/..;/master", "/realms/IOT-REALM/..%2fmaster", "/realms/IOT-REALM/protocol/..;/..;/master",
                     "/realms/IOT-REALM/protocol/%2e%2e;/%2e%2e/master", "/realms/IOT-REALM/clients-registrations/default",
                     "/realms/IOT-REALM/account", "/health", "/metrics", "/"):
            code, body, _ = send(PLAIN, "GET", cfg.keycloak + path)
            check(code in (400, 404), f"Keycloak {path} is closed", (code, body))
    try:
        send(PLAIN, "GET", f"http://{cfg.host}:8082/livez", timeout=3)
        check(False, "the govApi is not published to the network")
    except OSError:
        check(True, "the govApi is not published to the network")


def grafana(cfg, admin, user):
    print("Grafana, open to the internet only for administrators")
    code, _, _ = send(PLAIN, "GET", cfg.grafana + "/api/search")
    check(code == 401, "asks for a login", code)
    code, body, _ = send(PLAIN, "GET", cfg.grafana + "/metrics")
    check(code != 200 and "# HELP" not in str(body), "its own numbers are closed", code)
    basic = {"Authorization": "Basic " + base64.b64encode(f"conta-local:{cfg.grafana_password}".encode()).decode()}
    code, _, _ = send(PLAIN, "GET", cfg.grafana + "/api/user", headers=basic)
    check(code == 401, "the local password opens nothing", code)
    code, body, _ = send(PLAIN, "GET", cfg.grafana + "/api/frontend/settings")
    check(not re.search(r'"version": "\d', json.dumps(body)), "nobody sees its version without a login", code)
    send(admin.opener, "GET", cfg.grafana + "/login/generic_oauth")
    _, me, _ = send(admin.opener, "GET", cfg.grafana + "/api/user/orgs")
    check(isinstance(me, list) and me[0]["role"] == "Admin", "an administrator enters with the session of the platform", me)
    send(user.opener, "GET", cfg.grafana + "/login/generic_oauth")
    code, body, _ = send(user.opener, "GET", cfg.grafana + "/api/user")
    check(code == 401, "a farm user does not", (code, body))


def person(cfg, admin, name, group_id, role):
    password = secrets.token_urlsafe(16)
    code, user, _ = admin.api("POST", "/users", {"username": name, "email": name + "@example.com",
                                                 "firstName": "E2e", "lastName": name, "emailVerified": True})
    need(code == 201, f"admin creates {name}", (code, user))
    uid = user.get("id") or user.get("keycloakUserId")
    code, body, _ = admin.api("PUT", f"/users/{uid}/reset-password", {"newPassword": password, "temporary": False})
    need(code in (200, 204), f"admin sets the password of {name}", (code, body))
    code, body, _ = admin.api("PUT", f"/groups/{group_id}/users", {"keycloakUserId": uid, "role": role})
    need(code in (200, 201, 204), f"{name} joins the farm as {role}", (code, body))
    b = Browser(cfg.front, cfg.bff)
    need(b.login(name, password), f"{name} logs in")
    b.id = uid
    return b


def data(body):
    return body.get("data", body) if isinstance(body, dict) else body


def group(admin, name):
    code, body, _ = admin.api("POST", "/groups", {"name": name})
    need(code in (200, 201), f"admin creates the farm {name}", (code, body))
    return data(body)["groupId"]


def elf(machine):
    # Smallest header the upload check reads: ELF, 64-bit, little endian, executable for this machine
    return b"\x7fELF\x02\x01\x01" + bytes(9) + struct.pack("<HHI", 2, machine, 1) + secrets.token_bytes(2048)


def provisioning_firmware(admin):
    meta = {"firmwareName": f"e2e-prov-{RUN}", "initialVersion": "1.0", "isProvisioning": True,
            "deepSleepEnabled": False, "sensors": [], "targetChip": "LINUX_ARM64"}
    code, body, _ = admin.upload("/firmware/create", "gov-linux", elf(62), {**meta, "isProvisioning": False})
    check(code == 400, "a binary for another processor is refused", (code, body))
    code, body, _ = admin.upload("/firmware/create", "gov-linux", elf(183), meta)
    # One per hardware: a second run on the same stack finds the first one's
    need(code in (200, 409), "admin uploads the provisioning firmware", (code, body))


def provision(cfg, admin, group_id, name):
    code, body, _ = admin.api("POST", "/devices/register", {"deviceName": name, "groupId": group_id, "chip": "LINUX_ARM64"})
    need(code == 200, "admin registers a device in the farm", (code, body))
    token = data(body)["token"]
    _, body, _ = admin.api("GET", "/devices/pending")
    device_id = next(d["deviceId"] for d in data(body) if d["name"] == name)
    mac = "02:" + ":".join(f"{b:02X}" for b in secrets.token_bytes(5))
    activation = {"deviceId": device_id, "macAddress": mac, "provisioningToken": token, "hardwareModel": "e2e"}
    code, body, _ = send(PLAIN, "POST", cfg.device_api + "/provisioning/activate", activation)
    need(code == 200, "the device activates through the public route", (code, body))
    cred = data(body)
    code, _, _ = send(PLAIN, "POST", cfg.device_api + "/provisioning/activate", activation)
    check(code >= 400, "the activation token works only once", code)
    return Device(cfg, device_id, cred["clientId"], cred["clientSecret"], mac)


def live_events(browser, seen, stop):
    """Collects the raw SSE stream the map screen uses."""
    try:
        with browser.opener.open(browser.front + "/api/realtime/stream", timeout=40) as r:
            while not stop.is_set():
                line = r.readline()
                if not line:
                    return
                seen.append(line.decode(errors="replace"))
    except OSError as e:
        seen.append(f"closed: {e}")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--env", default=os.path.join(os.path.dirname(__file__), "..", "..", ".env"))
    ap.add_argument("--zap-session", help="writes the variables the ZAP plan needs, logged in as a plain user")
    args = ap.parse_args()
    cfg = Cfg(args.env)

    surface(cfg)

    print("people and farms")
    admin = Browser(cfg.front, cfg.bff)
    need(admin.login("admin", cfg.admin_password), "admin logs in through Keycloak")
    if cfg.second_factor:
        check(admin.second_factor is not None, "the first login of an administrator registers a second factor")
        again = Browser(cfg.front, cfg.bff)
        check(not again.login("admin", cfg.admin_password), "after that the password alone does not enter")
        # A code works only once: this one is from the next half minute
        time.sleep(31 - time.time() % 30)
        check(again.answer_code(admin.second_factor), "the password and the code do")
    farm1, farm2 = group(admin, f"e2e-farm1-{RUN}"), group(admin, f"e2e-farm2-{RUN}")
    ana = person(cfg, admin, f"e2e-ana-{RUN}", farm1, "MEMBER")
    bob = person(cfg, admin, f"e2e-bob-{RUN}", farm2, "OWNER")

    if cfg.second_factor:
        check(ana.second_factor is None, "a farm user is not asked for one")
    if cfg.grafana:
        grafana(cfg, admin, ana)

    print("a device's life")
    provisioning_firmware(admin)
    dev = provision(cfg, admin, farm1, f"e2e-dev-{RUN}")
    jwt = dev.token()
    need(jwt is not None, "the device gets its token")
    # The access projection takes up to a second to reach the broker
    conn = wait_for(lambda: dev.connect(jwt), 20)
    need(conn is not None, "the broker accepts the device")
    conn.subscribe(f"commands/{dev.client_id}/#", qos=1)
    need(publish(conn, f"status/{dev.client_id}", status(dev.mac, PROVISIONING_SUCCESS)), "it announces itself")

    def device_status():
        _, body, _ = ana.api("GET", f"/devices/{dev.id}")
        return data(body).get("status") if isinstance(body, dict) else None

    check(wait_for(lambda: device_status() == "ACTIVE", 30), "it becomes ACTIVE", device_status())

    seen, stop = [], threading.Event()
    threading.Thread(target=live_events, args=(ana, seen, stop), daemon=True).start()
    wait_for(lambda: seen, 10)

    publish(conn, f"status/{dev.client_id}", status(dev.mac, OPERATIONAL))
    values = [20.5, 21.5, 22.5]
    # The chart asks for one point a minute: one reading in each of the last minutes
    now = int(time.time() * 1000)
    for i, v in enumerate(values):
        publish(conn, f"telemetry/{dev.client_id}", telemetry(dev.client_id, {"t_e2e": v}, now - (3 - i) * 60_000))

    def series():
        code, body, _ = ana.api("GET", f"/telemetry?devices={dev.id}&minutes=15")
        text = json.dumps(body)
        return body if code == 200 and all(str(v) in text for v in values) else None

    got = wait_for(series, 40)
    check(got is not None, "every reading comes back on the chart route", ana.api("GET", f"/telemetry?devices={dev.id}&minutes=15")[:2])
    check(wait_for(lambda: any(dev.id in line for line in seen), 20), "the live stream shows the device", seen[-3:])
    stop.set()

    print("a command, there and back")
    code, body, _ = ana.api("POST", "/commands/send", {"command": "REBOOT", "targetDevices": [dev.id]})
    check(code == 200, "a member sends REBOOT", (code, body))
    check(wait_for(lambda: any(c.get("command") == "REBOOT" for c in dev.commands), 20), "the device receives it", dev.commands)
    publish(conn, f"status/{dev.client_id}", status(dev.mac, COMMAND_COMPLETE, '{"command":"REBOOT"}'))

    def command_done():
        _, body, _ = ana.api("GET", f"/devices/{dev.id}/commands")
        return "COMPLETED_SUCCESS" in json.dumps(body)

    check(wait_for(command_done, 30), "the platform records it as completed")

    print("the other farm sees nothing")
    for path in (f"/devices/{dev.id}", f"/devices/{dev.id}/events", f"/telemetry?devices={dev.id}", f"/groups/{farm1}"):
        code, _, _ = bob.api("GET", path)
        check(code == 404, f"404 on {path.split('?')[0].replace(dev.id, '{id}').replace(farm1, '{farm1}')}", code)
    _, body, _ = bob.api("GET", "/devices")
    check(dev.id not in json.dumps(body), "the device is not in its list")
    code, body, _ = bob.api("POST", "/commands/send", {"command": "REBOOT", "targetDevices": [dev.id]})
    before = len(dev.commands)
    time.sleep(3)
    check(len(dev.commands) == before, "its command never reaches the device", (code, body))

    print("people who are not admin")
    intruder = {"username": f"e2e-x-{RUN}", "email": "x@example.com"}
    # Behind a proxy the BFF has no address of its own
    direct = [(cfg.bff, "/users"), (cfg.bff, "/%75sers")] if cfg.bff != cfg.front else [(None, "/%75sers")]
    for base, path in [(None, "/users"), *direct]:
        code, _, _ = bob.api("POST", path, intruder, base=base)
        check(code == 403, f"cannot create users ({'BFF' if base else 'SPA'} {path})", code)
    code, _, _ = bob.api("GET", "/data-clients")
    check(code in (403, 404), "cannot list the data clients", code)

    print("what the broker refuses")
    check(dev.connect("not-a-token", "e2e-bad") is None, "a made-up token")
    neighbour = provision(cfg, admin, farm1, f"e2e-near-{RUN}")
    own = wait_for(lambda: neighbour.connect(neighbour.token()), 20)
    need(own is not None, "a second device connects")
    now = int(time.time() * 1000)
    publish(conn, f"telemetry/{neighbour.client_id}", telemetry(neighbour.client_id, {"t_forged": 77.25}, now - 60_000))
    publish(own, f"telemetry/{neighbour.client_id}", telemetry(neighbour.client_id, {"t_own": 33.25}, now - 60_000))

    def neighbour_series():
        return json.dumps(ana.api("GET", f"/telemetry?devices={neighbour.id}&minutes=15")[1])

    check(wait_for(lambda: "33.25" in neighbour_series(), 40), "it takes the second device's own reading")
    check("t_forged" not in neighbour_series(), "but not one the first device published in its name")
    own.loop_stop()
    own.disconnect()

    print("revocation")
    code, body, _ = admin.api("POST", f"/devices/{dev.id}/revoke")
    check(code == 200, "admin revokes the device", (code, body))
    conn.loop_stop()
    conn.disconnect()
    check(wait_for(lambda: dev.token() is None, 20), "it gets no new token")

    def refused():
        c = dev.connect(jwt)   # still valid by date: only the revocation can stop it
        if c:
            c.loop_stop()
            c.disconnect()
        return c is None

    # The broker plugin may answer from its cache (auth_opt_auth_cache_seconds 60)
    check(wait_for(refused, 90), "the token it already had no longer connects")

    if args.zap_session:
        with open(args.zap_session, "w") as f:
            f.write(f"ZAP_FRONT={cfg.front}\nZAP_SESSION={ana.cookie(cfg.session_cookie)}\n"
                    f"ZAP_DEVICE={dev.id}\nZAP_GROUP={farm1}\n")
        os.chmod(args.zap_session, 0o644)

    print(f"\n{len(failures)} failed" if failures else "\nALL PASSED")
    for f in failures:
        print("  - " + f)
    sys.exit(1 if failures else 0)


if __name__ == "__main__":
    main()
