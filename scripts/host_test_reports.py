#!/usr/bin/env python3
"""Host test for outage_monitor POST/GET /reports (and the laptop relay in front of it).

    python3 scripts/host_test_reports.py <path-to-outage_monitor> [--relay]

Starts outage_monitor on a Linux/host build (any build that runs here), posts reports and
checks validation, bounds, persistence across a restart and, with --relay, that
scripts/laptop_relay.py forwards the POST. Uses throw-away files; posts only labeled TEST
payloads and never touches real drive data.
"""
import json
import os
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request

PORT, RELAY = 19512, 19513


def req(port, method, path, body=None, headers=None):
    data = body if isinstance(body, bytes) else (body.encode() if body is not None else None)
    r = urllib.request.Request(f"http://127.0.0.1:{port}{path}", data=data, method=method, headers=headers or {})
    try:
        with urllib.request.urlopen(r, timeout=5) as resp:
            return resp.status, resp.read().decode()
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode()


def report(i, **kw):
    o = {"v": 1, "id": f"test-{i}", "start_ms": 1796483100000 + i * 1000, "stop_ms": 1796484200000 + i * 1000,
         "distance_mi": 13.1, "connected_pct": 95.3, "drop_count": 7, "ping_p50_ms": 36, "ping_p95_ms": 44,
         "route": [[28.9, -81.68], [28.91, -81.67]], "findings": ["TEST finding"], "next_drive": ["TEST check"],
         "worst": {"score": 149, "points": [[28.9, -81.68], [28.91, -81.67]]}, "data_label": "TEST DATA"}
    o.update(kw)
    return json.dumps(o, separators=(",", ":"))


def start(binary, tmp):
    args = [binary, "--http-port", str(PORT), "--starlink", tmp + "/none", "--vehicle", tmp + "/none",
            "--log", tmp + "/bb.jsonl", "--no-capture", "--reports", tmp + "/reports.jsonl"]
    p = subprocess.Popen(args, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    time.sleep(0.6)
    return p


def check(name, cond):
    print(("PASS " if cond else "FAIL ") + name)
    if not cond:
        check.failed += 1


check.failed = 0


def main():
    binary = sys.argv[1]
    use_relay = "--relay" in sys.argv
    tmp = tempfile.mkdtemp(prefix="sp_reports_")
    om = start(binary, tmp)
    relay = None
    port = PORT
    try:
        if use_relay:
            root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
            relay = subprocess.Popen([sys.executable, os.path.join(root, "scripts", "laptop_relay.py"), "--qnx-ip", "127.0.0.1",
                                      "--http-port", str(RELAY), "--udp-port", "19514", "--qnx-http-port", str(PORT),
                                      "--qnx-udp-port", "19515", "--no-capture", "--stats-s", "0"],
                                     stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            time.sleep(0.8)
            port = RELAY
        s, b = req(port, "GET", "/reports")
        check("empty list at start (no seeded rows)", s == 200 and json.loads(b) == [])
        s, b = req(port, "POST", "/reports", report(1))
        check("valid report accepted (201)", s == 201 and json.loads(b)["ok"] is True)
        s, b = req(port, "GET", "/reports")
        check("GET returns the stored report", s == 200 and [r["id"] for r in json.loads(b)] == ["test-1"])
        s, _ = req(port, "POST", "/reports", report(1, drop_count=9))
        s2, b2 = req(port, "GET", "/reports")
        check("same id replaces (no duplicate)", len(json.loads(b2)) == 1 and json.loads(b2)[0]["drop_count"] == 9)
        for bad, why in [("not json", "invalid_json"), ("[1,2]", "invalid_json"), (report(2, id=""), "bad_id"),
                         (report(2, start_ms=5), "bad_session_times"), (report(2, connected_pct=140), "bad_number"),
                         (report(2, route=[[99, 0]]), "bad_route"), (report(2, route=[[1, 1]] * 401), "bad_route"),
                         (json.dumps(json.loads(report(2)), indent=2), "must_be_single_line_json")]:
            s, b = req(port, "POST", "/reports", bad)
            check(f"rejects {why}", s == 400 and why in b)
        s, _ = req(port, "POST", "/reports", "x" * 70000)
        check("rejects oversize body (413)", s == 413)
        for i in range(10, 70):
            req(port, "POST", "/reports", report(i))
        s, b = req(port, "GET", "/reports")
        ids = [r["id"] for r in json.loads(b)]
        check("list bounded to newest 50", len(ids) == 50 and ids[-1] == "test-69")
        s, b = req(port, "GET", "/metrics")
        check("/metrics reports reports_count", json.loads(b).get("reports_count") == 50)
        if not use_relay:
            om.terminate(); om.wait()
            om = start(binary, tmp)
            s, b = req(port, "GET", "/reports")
            ids2 = [r["id"] for r in json.loads(b)]
            check("reports persist across restart (JSON-lines file)", ids2 == ids)
    finally:
        for p in (om, relay):
            if p:
                p.terminate()
    sys.exit(1 if check.failed else 0)


if __name__ == "__main__":
    main()
