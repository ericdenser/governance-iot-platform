#!/usr/bin/env python3
"""The monitoring against a running stack: every panel and alert query works, every service is seen, no secret got in.

Usage: make monitoring-up && python3 tests/monitoring/check.py [--env .env]
"""
import argparse
import base64
import glob
import json
import os
import re
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

ROOT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..")
# What Grafana fills in before it sends a query
VARIABLES = {"$__range": "1h", "$__auto": "1m", "$nivel": "DEBUG|INFO|WARN|ERROR",
             "$codigo": "", "$device": "", "$usuario": "", "$comando": ""}
LOGGING_SERVICES = {"spa", "bff", "govapi", "agent-mqtt", "event-handler", "datalogger", "data-access", "keycloak"}
NUMBERS = ["gov_stream_delay_seconds", "gov_events_oldest_seconds", 'gov_devices{state="online"}', "gov_messages_total",
           "gov_readings_total", "gov_mqtt_auth_total", 'http_server_requests_seconds_bucket{le="1.0"}',
           'node_filesystem_avail_bytes{mountpoint="/etc/hostname"}', 'node_filesystem_avail_bytes{mountpoint="/backup"}', "node_memory_MemAvailable_bytes"]
failed = []


def check(ok, what, detail=""):
    print(f"  {'ok  ' if ok else 'FAIL'} {what}{'' if ok else f'  {detail}'}")
    if not ok:
        failed.append(what)


class Source:
    """A data source, asked through Grafana like the screens do"""

    def __init__(self, env, path):
        port = env.get("GRAFANA_HOST_PORT", "3300")
        self.base = f"http://127.0.0.1:{port}/api/{path}"
        self.auth = "Basic " + base64.b64encode(f"admin:{env['GRAFANA_ADMIN_PASSWORD']}".encode()).decode()

    def get(self, path, **params):
        r = urllib.request.Request(self.base + path + "?" + urllib.parse.urlencode(params))
        r.add_header("Authorization", self.auth)
        with urllib.request.urlopen(r, timeout=30) as answer:
            return json.load(answer)["data"]

    def by(self, label, query):
        return {s["metric"].get(label): s["value"][1] for s in self.get("query", query=query)["result"]}

    def lines(self, query):
        start = int((time.time() - 3600) * 1e9)
        return [v[1] for s in self.get("query_range", query=query, limit=5, start=start)["result"] for v in s["values"]]


def read_env(path):
    with open(path, encoding="utf-8") as f:
        env = dict(line.strip().split("=", 1) for line in f if "=" in line and not line.startswith("#"))
    folder = env.get("SECRETS_DIR") or os.path.join(os.path.dirname(os.path.abspath(path)), "secrets")
    for name in os.listdir(folder):
        with open(os.path.join(folder, name), encoding="utf-8") as f:
            env[name] = f.read()
    return env


def docker_door(path):
    """Asks the Docker door from the inside, like a taken over monitoring container would"""
    r = subprocess.run(["docker", "exec", "iot-monitoring-stack-watch", "wget", "-qO-", "http://docker-proxy:2375/" + path],
                       capture_output=True, text=True, timeout=30)
    return r.stdout, r.stderr


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--env", default=os.path.join(ROOT, ".env"))
    env = read_env(ap.parse_args().env)
    loki = Source(env, "datasources/proxy/uid/loki/loki/api/v1/")
    numbers = Source(env, "datasources/proxy/uid/prometheus/api/v1/")
    grafana = Source(env, "prometheus/grafana/api/v1/")

    print("every service is seen")
    expected = set(re.search(r'services="([^"]+)"', open(os.path.join(ROOT, "monitoring/stack-watch/stack-watch.sh"),
                                                        encoding="utf-8").read()).group(1).split())
    states = {}
    for _ in range(30):
        states = loki.by("container", 'last_over_time({service="stack-watch"} |= "container=" | logfmt | unwrap up [3m]) by (container)')
        if set(states) == expected and set(states.values()) == {"2"}:
            break
        time.sleep(5)
    check(set(states) == expected and set(states.values()) == {"2"}, f"{len(expected)} containers working", states)
    seen = set(loki.by("service", 'sum by (service)(count_over_time({service=~".+"}[1h]))'))
    check(LOGGING_SERVICES <= seen, "their lines arrive", LOGGING_SERVICES - seen)
    check(not loki.lines('{service=~".+",level=""}'), "every line has a level")

    print("every service gives its numbers")
    up = {}
    for _ in range(20):
        up = numbers.by("instance", "up")
        if len(up) == 8 and set(up.values()) == {"1"}:
            break
        time.sleep(5)
    check(len(up) == 8 and set(up.values()) == {"1"}, "8 sources answering", up)
    # the summaries and the timers behind these run at most once a minute
    missing = set(NUMBERS)
    for _ in range(20):
        missing = {q for q in missing if not numbers.get("query", query=q)["result"]}
        if not missing:
            break
        time.sleep(5)
    check(not missing, f"the {len(NUMBERS)} numbers behind the screens and alerts", missing)

    print("the Docker door gives no file and no password")
    ids = [c["Id"] for c in json.loads(docker_door("containers/json?all=1")[0])]
    leaks = [p for p in ("containers/iot-backup/archive?path=/secrets", f"containers/{ids[0]}/archive?path=/etc",
                         f"containers/{ids[0]}/export", "info", "images/json") if "403" not in docker_door(p)[1]]
    check(not leaks, "files of the containers are refused", leaks)
    answers = "".join(docker_door(p)[0] for p in ["containers/json?all=1", "networks"] + [f"containers/{i}/json" for i in ids])
    secrets = [k for k, v in env.items() if re.search("PASSWORD|SECRET|TOKEN|_KEY", k) and len(v) >= 8 and v in answers]
    check(len(answers) > 1000 and not secrets, f"no password in what it tells about {len(ids)} containers", secrets)

    print("every panel has a valid query")
    for path in sorted(glob.glob(os.path.join(ROOT, "monitoring/grafana/dashboards/*.json"))):
        with open(path, encoding="utf-8") as f:
            board = json.load(f)
        errors = []
        for panel in board["panels"]:
            for target in panel.get("targets", []):
                query = target["expr"]
                for name, value in VARIABLES.items():
                    query = query.replace(name, value)
                try:
                    if target["datasource"]["type"] == "prometheus":
                        numbers.get("query", query=query)
                    else:
                        loki.get("query_range", query=query, limit=5)
                except urllib.error.HTTPError as e:
                    errors.append((panel["title"], e.read().decode()[:200]))
        check(not errors, board["title"], errors)

    print("alerts")
    rules = {}
    for _ in range(24):
        rules = {r["name"]: r for g in grafana.get("rules")["groups"] for r in g["rules"]}
        if rules and all(not r["lastEvaluation"].startswith("0001") for r in rules.values()):
            break
        time.sleep(5)
    check(len(rules) == 10, "10 rules loaded", list(rules))
    firing = [name for name, r in rules.items() if r["state"] == "firing" and name != "Device sem leituras"]
    # a board turned off on the bench is not a problem of the platform
    check(not firing, "none of them fires on a healthy platform", firing)
    # a broken query does not fire (execErrState KeepLast), so each one is run here
    with open(os.path.join(ROOT, "monitoring/grafana/provisioning/alerting/rules.yml"), encoding="utf-8") as f:
        queries = re.findall(r"datasourceUid: (loki|prometheus)\n(?:.*\n)*?\s+expr: '(.*)'\n", f.read())
    broken = []
    for source, query in queries:
        try:
            (loki if source == "loki" else numbers).get("query", query=query.replace("''", "'"))
        except urllib.error.HTTPError as e:
            broken.append((query, e.read().decode()[:200]))
    check(len(queries) == 10 and not broken, "their queries are valid", broken or len(queries))

    print("no secret in the logs")
    secrets = {k: v for k, v in env.items() if re.search(r"(PASSWORD|SECRET|TOKEN|KEY)$", k) and len(v) >= 8 and "`" not in v}
    # only the name of the variable is printed
    leaked = [k for k, v in secrets.items() if loki.lines('{service=~".+"} |= `' + v + "`")]
    check(not leaked, f"none of the {len(secrets)} passwords", leaked)
    check(not loki.lines('{service=~".+"} |~ `eyJ[A-Za-z0-9_-]{20,}`'), "no JWT")

    print(f"\n{len(failed)} failure(s)" if failed else "\nall good")
    sys.exit(bool(failed))


if __name__ == "__main__":
    main()
