#!/usr/bin/env python3
"""Tests for scripts/analyze_dropouts.py (stdlib only).

    python -m unittest scripts/test_analyze_dropouts.py -v

The fixtures below are built in a temp dir ONLY to exercise the parser; they are
test inputs, not StarPulse data, and nothing here is ever quoted in docs/DROPOUTS.md.
"""
import json
import os
import re
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import analyze_dropouts as ad  # noqa: E402

T0 = 1_800_000_000_000


def dish(t, ping=30.0, loss=0.0, down=80.0, frac=0.0, obst=False, conn=True):
    return {"connected": conn, "status": "live", "state": "CONNECTED", "polled_at_unix_ms": t,
            "pop_ping_latency_ms": ping, "pop_ping_drop_rate": loss, "downlink_mbps": down,
            "obstruction": {"currently_obstructed": obst, "fraction_obstructed": frac}}


def monitor_capture(path):
    """120 s at 4 Hz: loss 0.5 for 6 s at t=20 s; dish offline 8 s at t=60 s."""
    with open(path, "w") as fh:
        for tick in range(480):
            t = T0 + tick * 250
            sec = tick * 0.25
            veh = {"connected": True, "lat": 28.0 + sec * 1e-5, "lon": -81.0, "speed_mph": 30.0}
            if 60 <= sec < 68:
                sl = None
            else:
                loss = 0.5 if 20 <= sec < 26 else 0.0
                down = 5.0 if 20 <= sec < 26 else (5.0 if 68 <= sec < 70 else 80.0)
                poll = T0 + int(sec * 2) * 500  # dish polled every 500 ms
                sl = dish(poll, loss=loss, down=down)
            fh.write(json.dumps({"capture": "starpulse_drive", "unix_ms": t + 40, "tick": tick,
                                 "starlink": sl, "vehicle": veh}) + "\n")


def relay_capture(path):
    with open(path, "w") as fh:
        for i in range(240):
            t = T0 + i * 500
            if 40 <= i < 56:
                continue  # relay logs nothing while the dish is down
            fh.write(json.dumps({"capture": "laptop_relay", "src": "http_starlink", "rx_unix_ms": t + 20,
                                 "frame": dish(t)}) + "\n")
            fh.write(json.dumps({"capture": "laptop_relay", "src": "udp_vehicle", "rx_unix_ms": t,
                                 "frame": {"lat": 28.5 + i * 1e-5, "lon": -81.5, "spd_mph": 20.0}}) + "\n")


class AnalyzeTest(unittest.TestCase):
    def test_monitor_capture_loss_and_link(self):
        with tempfile.TemporaryDirectory() as d:
            p = os.path.join(d, "c.jsonl")
            monitor_capture(p)
            res = ad.analyse_capture(ad.load_capture(p), None, 2000)
            loss = [x for x in res["drops"] if x["metric"] == "LOSS"]
            link = [x for x in res["drops"] if x["metric"] == "LINK"]
            self.assertEqual(len(loss), 1)
            self.assertEqual(len(link), 1)
            self.assertAlmostEqual(loss[0]["duration_ms"] / 1000, 6.0, delta=0.6)
            self.assertAlmostEqual(link[0]["duration_ms"] / 1000, 8.0, delta=0.6)
            self.assertEqual(loss[0]["peak"], 50.0)
            self.assertTrue(loss[0]["flagged"] and link[0]["flagged"])
            self.assertEqual(loss[0]["flag_source"], "replayed detector")
            self.assertEqual(loss[0]["detect_ms"], 40)  # tick stamp minus dish poll time
            self.assertEqual(loss[0]["before"]["down_mbps"], 80.0)
            self.assertIsNotNone(link[0]["recovery_ms"])
            self.assertIsNotNone(loss[0]["lat"])

    def test_relay_gap_is_inferred_link_drop(self):
        with tempfile.TemporaryDirectory() as d:
            p = os.path.join(d, "r.jsonl")
            relay_capture(p)
            res = ad.analyse_capture(ad.load_capture(p), None, 2000)
            link = [x for x in res["drops"] if x["metric"] == "LINK"]
            self.assertEqual(len(link), 1)
            self.assertTrue(link[0]["inferred_from_gap"])
            self.assertAlmostEqual(link[0]["duration_ms"] / 1000, 8.0, delta=0.6)
            self.assertIsNone(link[0]["detect_ms"])  # not measurable from a relay capture

    def test_blackbox_gives_real_flags(self):
        with tempfile.TemporaryDirectory() as d:
            p = os.path.join(d, "c.jsonl")
            monitor_capture(p)
            bb = [{"type": "HIGH_PACKET_LOSS", "t": T0 + 20_300, "seq": 1}]
            res = ad.analyse_capture(ad.load_capture(p), bb, 2000)
            loss = [x for x in res["drops"] if x["metric"] == "LOSS"][0]
            link = [x for x in res["drops"] if x["metric"] == "LINK"][0]
            self.assertTrue(loss["flagged"])
            self.assertEqual(loss["flag_source"], "black box")
            self.assertEqual(loss["detect_ms"], 300)
            self.assertFalse(link["flagged"])

    def test_test_data_reports_are_skipped(self):
        with tempfile.TemporaryDirectory() as d:
            p = os.path.join(d, "rep.json")
            with open(p, "w") as fh:
                json.dump({"v": 2, "data_label": "TEST DATA — not a real drive", "drops": [{"metric": "link"}]}, fh)
            self.assertEqual(ad.load_report(p), [])

    def test_report_mode_and_outputs(self):
        with tempfile.TemporaryDirectory() as d:
            rep = {"v": 2, "start_ms": T0, "stop_ms": T0 + 600000, "distance_mi": 3.0, "connected_pct": 99.0,
                   "ping_p50_ms": 30, "ping_p95_ms": 40,
                   "route": [[28.0 + i * 1e-3, -81.0] for i in range(30)],
                   "drops": [{"metric": "drop_rate", "t_ms": T0 + 5000, "duration_ms": 4000, "lat": 28.01, "lon": -81.0,
                              "place": "Test Rd", "peak": 50.0}]}
            rp = os.path.join(d, "rep.json")
            with open(rp, "w") as fh:
                json.dump(rep, fh)
            cp = os.path.join(d, "c.jsonl")
            monitor_capture(cp)
            md, js, svgs = os.path.join(d, "o.md"), os.path.join(d, "o.json"), os.path.join(d, "svg")
            rc = ad.main(["--drive", f"a={rp}", "--drive", f"b={cp}", "--out-md", md, "--out-json", js,
                          "--out-svg-dir", svgs])
            self.assertEqual(rc, 0)
            with open(md) as fh:
                text = fh.read()
            self.assertIn("| a |", text)
            self.assertIn("Repeat spots", text)
            for f in os.listdir(svgs):
                with open(os.path.join(svgs, f)) as fh:
                    svg = fh.read()
                colours = set(c.upper() for c in re.findall(r"#[0-9A-Fa-f]{6}", svg))
                self.assertTrue(colours <= {"#1A73E8", "#000000", "#FFFFFF", "#8A8A8A"}, colours)


if __name__ == "__main__":
    unittest.main()
