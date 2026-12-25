#!/usr/bin/env python3
"""The log screens against a running stack: every panel query works, every service is seen, no secret got in.

Usage: make monitoring-up && python3 tests/monitoring/check.py [--env .env]
"""
import argparse
import base64
import glob
import json
import os
import re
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
failed = []


def check(ok, what, detail=""):
    print(f"  {'ok  ' if ok else 'FAIL'} {what}{'' if ok else f'  {detail}'}")
    if not ok:
        failed.append(what)


class Loki:
    def __init__(self, env):
        port = env.get("GRAFANA_HOST_PORT", "3300")
        self.base = f"http://127.0.0.1:{port}/api/datasources/proxy/uid/loki/loki/api/v1/"
        self.auth = "Basic " + base64.b64encode(f"admin:{env['GRAFANA_ADMIN_PASSWORD']}".encode()).decode()

    def get(self, path, **params):
        r = urllib.request.Request(self.base + path + "?" + urllib.parse.urlencode(params))
        r.add_header("Authorization", self.auth)
        with urllib.request.urlopen(r, timeout=30) as answer:
            return json.load(answer)["data"]["result"]

    def by(self, label, query):
        return {s["metric"].get(label): s["value"][1] for s in self.get("query", query=query)}

    def lines(self, query):
        start = int((time.time() - 3600) * 1e9)
        return [v[1] for s in self.get("query_range", query=query, limit=5, start=start) for v in s["values"]]


def read_env(path):
    with open(path, encoding="utf-8") as f:
        return dict(line.strip().split("=", 1) for line in f if "=" in line and not line.startswith("#"))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--env", default=os.path.join(ROOT, ".env"))
    env = read_env(ap.parse_args().env)
    loki = Loki(env)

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
                    loki.get("query_range", query=query, limit=5)
                except urllib.error.HTTPError as e:
                    errors.append((panel["title"], e.read().decode()[:200]))
        check(not errors, board["title"], errors)

    print("no secret in the logs")
    secrets = {k: v for k, v in env.items() if re.search(r"(PASSWORD|SECRET|TOKEN|KEY)$", k) and len(v) >= 8 and "`" not in v}
    # only the name of the variable is printed
    leaked = [k for k, v in secrets.items() if loki.lines('{service=~".+"} |= `' + v + "`")]
    check(not leaked, f"none of the {len(secrets)} values of .env", leaked)
    check(not loki.lines('{service=~".+"} |~ `eyJ[A-Za-z0-9_-]{20,}`'), "no JWT")

    print(f"\n{len(failed)} failure(s)" if failed else "\nall good")
    sys.exit(bool(failed))


if __name__ == "__main__":
    main()
