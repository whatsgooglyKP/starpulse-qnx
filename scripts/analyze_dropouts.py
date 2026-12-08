#!/usr/bin/env python3
"""Dropout analysis for StarPulse drive captures (stdlib only, no network).

Turns real drive recordings into the tables in docs/DROPOUTS.md. Nothing is
invented: every number is computed from the files you pass in, and anything the
inputs cannot show is printed as "n/m" (not measured).

Inputs (any mix, per drive):
  * capture JSONL from scripts/laptop_relay.py  (captures/drive_*.jsonl;
    lines {"capture":"laptop_relay","src":"http_starlink"|"udp_vehicle",...})
  * capture JSONL from outage_monitor on QNX    (GET :9202/capture; lines
    {"capture":"starpulse_drive","unix_ms":..,"starlink":{..}|null,"vehicle":{..}|null})
  * optional black box JSONL (GET :9202/events or /tmp/starpulse_blackbox.jsonl)
    so "flagged by outage_monitor" and detection latency come from the real
    incident lines instead of a replay of the detector
  * Drive Report JSON saved by the Android app (Generate Report -> JSON), or the
    reports.jsonl served by outage_monitor GET /reports. Reports only carry the
    app's own drop list, so before/after values and flags stay "n/m".

Usage:
  python scripts/analyze_dropouts.py \
      --drive dec5_pm=captures/drive_20261205_152914.jsonl \
      --drive dec5_pm_report=reports/StarPulse_report.json \
      --blackbox dec5_pm=starpulse_blackbox.jsonl \
      --out-md docs/dropouts_generated.md --out-json docs/dropouts_generated.json \
      --out-svg-dir docs/figures

  --drive LABEL=path[,path...]   repeatable; the same LABEL may combine a capture
                                 and its black box / report
  --blackbox LABEL=path          repeatable
  --radius-m 150                 spots within this radius count as the same place
  --coord-decimals 3             rounding for printed coordinates (3 = ~110 m)
  --trim-ends-m 500              hide this much route at both ends of each map
                                 (keeps the start/stop address off public figures)
  --tz America/New_York          display zone

Drop definition (same thresholds as the Android report, DriveAnalysis.kt):
  LINK         dish not connected, or no dish sample for > --gap-ms
  PING         pop_ping_latency_ms >= 150
  LOSS         pop_ping_drop_rate  >= 0.25
  OBSTRUCTION  currently_obstructed or fraction_obstructed >= 0.05
  runs of the same metric closer than 2 s are merged.

Replay of outage_monitor's edge detector (src/outage_monitor/main.cpp, detect())
is used only when no black box is supplied: STARLINK_DROP, SKY_OBSTRUCTION
(currently_obstructed), HIGH_PACKET_LOSS (>= 0.25), LATENCY_SPIKE (>= 150 ms).
"""
import argparse
import json
import math
import os
import statistics
import sys
from datetime import datetime, timedelta, timezone

PING_MS = 150.0
LOSS = 0.25
OBST_FRAC = 0.05
MERGE_MS = 2000
POLL_MS = 500          # starlink_rm default --interval-ms
BASE_WIN_MS = 5000     # before/after window
RECOVER_FRACTION = 0.8
RECOVER_MAX_MS = 60000
METRICS = ("LINK", "PING", "LOSS", "OBSTRUCTION")
FLAG_FOR = {"LINK": "STARLINK_DROP", "PING": "LATENCY_SPIKE", "LOSS": "HIGH_PACKET_LOSS",
            "OBSTRUCTION": "SKY_OBSTRUCTION"}
# Palette: black / white / #1A73E8 only.
BLUE, BLACK, WHITE, GREY = "#1A73E8", "#000000", "#FFFFFF", "#8A8A8A"


# ----------------------------------------------------------------- loading
def _num(v):
    return float(v) if isinstance(v, (int, float)) and not isinstance(v, bool) else None


def _lines(path):
    with open(path, "r", encoding="utf-8") as fh:
        for raw in fh:
            raw = raw.strip()
            if raw:
                try:
                    yield json.loads(raw)
                except ValueError:
                    continue


def dish_sample(doc, t_ms, tick_ms):
    """One dish reading. t_ms = when the dish was polled; tick_ms = when we saw it."""
    ob = doc.get("obstruction") if isinstance(doc.get("obstruction"), dict) else {}
    frac = _num(ob.get("fraction_obstructed"))
    if frac is None:
        frac = _num(doc.get("fraction_obstructed"))
    cur = ob.get("currently_obstructed", doc.get("currently_obstructed"))
    return {"t": t_ms, "tick": tick_ms, "connected": doc.get("connected") is True,
            "state": doc.get("state"), "ping": _num(doc.get("pop_ping_latency_ms")),
            "loss": _num(doc.get("pop_ping_drop_rate")),
            "down": _num(doc.get("downlink_mbps")), "frac": frac, "obst": cur is True}


def veh_sample(doc, t_ms):
    lat, lon = _num(doc.get("lat")), _num(doc.get("lon"))
    if lat is None or lon is None or (lat == 0 and lon == 0):
        return None
    mph = _num(doc.get("speed_mph"))
    if mph is None:
        mph = _num(doc.get("spd_mph"))
    return {"t": t_ms, "lat": lat, "lon": lon, "mph": mph}


def load_capture(path):
    dish, veh, nulls, fmt = [], [], [], None
    seen = set()
    for rec in _lines(path):
        kind = rec.get("capture")
        if kind == "starpulse_drive":
            fmt = fmt or "monitor"
            tick = int(rec.get("unix_ms") or 0)
            sl, vh = rec.get("starlink"), rec.get("vehicle")
            if isinstance(sl, dict) and sl.get("connected") is True:
                t = int(_num(sl.get("polled_at_unix_ms")) or tick)
                if t not in seen:
                    seen.add(t)
                    dish.append(dish_sample(sl, t, tick))
            elif sl is None and isinstance(vh, dict):
                nulls.append(tick)  # dish offline while the Pixel feed was live
            if isinstance(vh, dict):
                v = veh_sample(vh, tick)
                if v:
                    veh.append(v)
        elif kind == "laptop_relay":
            fmt = fmt or "relay"
            rx, frame = int(rec.get("rx_unix_ms") or 0), rec.get("frame")
            if not isinstance(frame, dict):
                continue
            if rec.get("src") == "http_starlink" and frame.get("connected") is True:
                t = int(_num(frame.get("polled_at_unix_ms")) or rx)
                if t not in seen:
                    seen.add(t)
                    dish.append(dish_sample(frame, t, rx))
            elif rec.get("src") == "udp_vehicle":
                v = veh_sample(frame, rx)
                if v:
                    veh.append(v)
    dish.sort(key=lambda s: s["t"])
    veh.sort(key=lambda s: s["t"])
    return {"kind": "capture", "format": fmt, "dish": dish, "veh": veh, "null_ticks": sorted(nulls),
            "path": os.path.basename(path)}


def load_blackbox(path):
    out = []
    for rec in _lines(path):
        if isinstance(rec, dict) and "event" in rec and "unix_ms" in rec:
            out.append({"type": rec["event"], "t": int(rec["unix_ms"]), "seq": rec.get("event_seq")})
    return out


def load_report(path):
    """Drive Report JSON (v1/v2) or reports.jsonl; returns a list of reports."""
    reps = []
    with open(path, "r", encoding="utf-8") as fh:
        text = fh.read().strip()
    docs = []
    try:
        d = json.loads(text)
        docs = d if isinstance(d, list) else [d]
    except ValueError:
        docs = [json.loads(l) for l in text.splitlines() if l.strip()]
    for d in docs:
        if not isinstance(d, dict) or "drops" not in d:
            continue
        label = str(d.get("data_label") or "")
        if "TEST DATA" in label.upper() or "NOT A REAL DRIVE" in label.upper():
            print(f"skip {os.path.basename(path)}: labeled test data", file=sys.stderr)
            continue
        reps.append(d)
    return reps


# ----------------------------------------------------------------- analysis
def _bad(s, metric):
    if metric == "LINK":
        return not s["connected"] or (s["state"] not in (None, "CONNECTED"))
    if not s["connected"]:
        return None
    if metric == "PING":
        return None if s["ping"] is None else s["ping"] >= PING_MS
    if metric == "LOSS":
        return None if s["loss"] is None else s["loss"] >= LOSS
    if metric == "OBSTRUCTION":
        return bool(s["obst"]) or (s["frac"] is not None and s["frac"] >= OBST_FRAC)
    return None


def _peak(s, metric):
    return {"PING": s["ping"], "LOSS": None if s["loss"] is None else s["loss"] * 100.0,
            "OBSTRUCTION": None if s["frac"] is None else s["frac"] * 100.0}.get(metric)


def timeline(cap, gap_ms):
    """Dish samples plus synthetic LINK-down samples for gaps / offline ticks."""
    tl = [dict(s, synthetic=False) for s in cap["dish"]]
    for t in cap["null_ticks"]:
        tl.append({"t": t, "tick": t, "connected": False, "state": None, "ping": None, "loss": None,
                   "down": None, "frac": None, "obst": False, "synthetic": True})
    tl.sort(key=lambda s: s["t"])
    out = []
    for i, s in enumerate(tl):
        out.append(s)
        if i + 1 < len(tl) and not s["synthetic"] and not tl[i + 1]["synthetic"]:
            if tl[i + 1]["t"] - s["t"] > gap_ms:  # relay captures log nothing while the dish is down
                out.append({"t": s["t"] + POLL_MS, "tick": s["t"] + POLL_MS, "connected": False,
                            "state": None, "ping": None, "loss": None, "down": None, "frac": None,
                            "obst": False, "synthetic": True, "inferred_gap": True})
    out.sort(key=lambda s: s["t"])
    return out


def episodes(tl, metric):
    runs, cur = [], None
    for i, s in enumerate(tl):
        b = _bad(s, metric)
        if b is None:
            continue
        if b:
            if cur is None:
                cur = {"metric": metric, "i0": i, "i1": i}
            else:
                cur["i1"] = i
        elif cur is not None:
            cur["end_idx"] = i
            runs.append(cur)
            cur = None
    if cur is not None:
        cur["end_idx"] = None
        runs.append(cur)
    merged = []
    for r in runs:
        r["start"] = tl[r["i0"]]["t"]
        last = tl[r["i1"]]["t"]
        r["end"] = tl[r["end_idx"]]["t"] if r["end_idx"] is not None else last
        if merged and r["start"] - merged[-1]["end"] < MERGE_MS:
            m = merged[-1]
            m["i1"], m["end"], m["end_idx"] = r["i1"], r["end"], r["end_idx"]
        else:
            merged.append(r)
    return merged


def _median(xs):
    xs = [x for x in xs if x is not None]
    return round(statistics.median(xs), 3) if xs else None


def nearest_veh(veh, t, tol=3000):
    best = None
    for v in veh:  # captures are small; linear scan keeps this dependency free
        d = abs(v["t"] - t)
        if d <= tol and (best is None or d < best[0]):
            best = (d, v)
    return best[1] if best else None


def analyse_capture(cap, blackbox, gap_ms):
    tl = timeline(cap, gap_ms)
    live = [s for s in tl if not s["synthetic"]]
    out = {"drops": [], "samples": {"dish_samples": len(cap["dish"]), "vehicle_frames": len(cap["veh"]),
                                   "offline_ticks": len(cap["null_ticks"]), "format": cap["format"]}}
    if tl:
        out["start_ms"], out["end_ms"] = tl[0]["t"], tl[-1]["t"]
    replay = replay_detector(tl, cap) if blackbox is None else None
    for m in METRICS:
        for r in episodes(tl, m):
            dur = max(r["end"] - r["start"], 0)
            first = tl[r["i0"]]
            seg = [s for s in tl[r["i0"]:r["i1"] + 1] if _bad(s, m)]
            pk = [_peak(s, m) for s in seg]
            pk = [p for p in pk if p is not None]
            before = [s for s in live if r["start"] - BASE_WIN_MS <= s["t"] < r["start"] and s["connected"]]
            after = [s for s in live if r["end"] <= s["t"] < r["end"] + BASE_WIN_MS and s["connected"]]
            base = [s["down"] for s in live if r["start"] - 30000 <= s["t"] < r["start"] and s["connected"]
                    and s["down"] is not None]
            rec_ms = None
            if base:
                target = RECOVER_FRACTION * statistics.median(base)
                for s in live:
                    if s["t"] >= r["end"] and s["connected"] and s["down"] is not None:
                        if s["t"] - r["end"] > RECOVER_MAX_MS:
                            break
                        if s["down"] >= target:
                            rec_ms = s["t"] - r["end"]
                            break
            v = nearest_veh(cap["veh"], r["start"])
            flag = detect_ms = None
            flag_src = "n/m"
            if blackbox is not None:
                want = FLAG_FOR[m]
                hit = [e for e in blackbox if e["type"] == want and r["start"] - 1000 <= e["t"] <= r["end"] + 2000]
                flag = bool(hit)
                flag_src = "black box"
                if hit:
                    detect_ms = min(e["t"] for e in hit) - first["t"]
            elif replay is not None:
                want = FLAG_FOR[m]
                hit = [e for e in replay if e["type"] == want and r["start"] - 1000 <= e["tick"] <= r["end"] + 2000]
                flag = bool(hit)
                flag_src = "replayed detector"
                if hit and cap["format"] == "monitor" and not first["synthetic"]:
                    detect_ms = min(e["tick"] for e in hit) - first["t"]
            out["drops"].append({
                "metric": m, "start_ms": r["start"], "duration_ms": dur,
                "open_ended": r["end_idx"] is None,
                "inferred_from_gap": bool(first.get("inferred_gap")),
                "peak": round(max(pk), 1) if pk else None,
                "lat": v["lat"] if v else None, "lon": v["lon"] if v else None,
                "mph": v["mph"] if v else None,
                "before": {"ping_ms": _median([s["ping"] for s in before]),
                           "loss_pct": _median([None if s["loss"] is None else s["loss"] * 100 for s in before]),
                           "down_mbps": _median([s["down"] for s in before])},
                "after": {"ping_ms": _median([s["ping"] for s in after]),
                          "loss_pct": _median([None if s["loss"] is None else s["loss"] * 100 for s in after]),
                          "down_mbps": _median([s["down"] for s in after])},
                "flagged": flag, "flag_source": flag_src,
                "detect_ms": detect_ms,
                "recovery_ms": rec_ms,
            })
    out["drops"].sort(key=lambda d: d["start_ms"])
    out["summary"] = summarize(out, cap, live)
    return out


def replay_detector(tl, cap):
    """Edge-triggered replay of outage_monitor detect() on the recorded dish samples."""
    ev, known, was_conn, obst_a, loss_a, lat_a = [], False, False, False, False, False
    for s in tl:
        tick = s["tick"]
        if known and was_conn and not s["connected"]:
            ev.append({"type": "STARLINK_DROP", "tick": tick})
        known, was_conn = True, s["connected"]
        o = s["connected"] and s["obst"]
        if o and not obst_a:
            ev.append({"type": "SKY_OBSTRUCTION", "tick": tick})
        obst_a = o
        l = s["connected"] and s["loss"] is not None and s["loss"] >= LOSS
        if l and not loss_a:
            ev.append({"type": "HIGH_PACKET_LOSS", "tick": tick})
        loss_a = l
        p = s["connected"] and s["ping"] is not None and s["ping"] >= PING_MS
        if p and not lat_a:
            ev.append({"type": "LATENCY_SPIKE", "tick": tick})
        lat_a = p
    return ev


def haversine_m(a, b):
    r = 6371008.8
    p1, p2 = math.radians(a[0]), math.radians(b[0])
    dp, dl = p2 - p1, math.radians(b[1] - a[1])
    h = math.sin(dp / 2) ** 2 + math.cos(p1) * math.cos(p2) * math.sin(dl / 2) ** 2
    return 2 * r * math.asin(math.sqrt(h))


def route_miles(veh):
    pts = [(v["lat"], v["lon"]) for v in veh]
    return sum(haversine_m(a, b) for a, b in zip(pts, pts[1:]) if haversine_m(a, b) < 500) / 1609.344


def pct(xs, p):
    xs = sorted(xs)
    if not xs:
        return None
    k = (len(xs) - 1) * p
    lo, hi = int(math.floor(k)), int(math.ceil(k))
    return xs[lo] + (xs[hi] - xs[lo]) * (k - lo)


def summarize(res, cap, live):
    d = res["drops"]
    durs = [x["duration_ms"] / 1000.0 for x in d]
    span = (res["end_ms"] - res["start_ms"]) / 1000.0 if "end_ms" in res else None
    link_s = sum(x["duration_ms"] for x in d if x["metric"] == "LINK") / 1000.0
    by = {m: sum(1 for x in d if x["metric"] == m) for m in METRICS}
    return {"span_s": span, "drops": len(d), "by_metric": by,
            "duration_s": {"median": pct(durs, .5), "p95": pct(durs, .95), "max": max(durs) if durs else None},
            "link_down_s": link_s,
            "connected_pct": None if not span else round(100.0 * (1 - link_s / span), 2),
            "miles": round(route_miles(cap["veh"]), 2) if len(cap["veh"]) > 1 else None,
            "ping_p50_ms": _median([s["ping"] for s in live]),
            "ping_p95_ms": None if not [s for s in live if s["ping"] is not None] else
            round(pct([s["ping"] for s in live if s["ping"] is not None], .95), 1),
            "flagged": sum(1 for x in d if x["flagged"]) if d and d[0]["flagged"] is not None else None}


def analyse_reports(reps):
    drops, route = [], []
    for r in reps:
        for x in r.get("drops", []):
            drops.append({"metric": {"link": "LINK", "ping": "PING", "drop_rate": "LOSS",
                                     "obstruction": "OBSTRUCTION"}.get(x.get("metric"), str(x.get("metric")).upper()),
                          "start_ms": x.get("t_ms"), "duration_ms": x.get("duration_ms"),
                          "lat": x.get("lat"), "lon": x.get("lon"), "place": x.get("place"),
                          "peak": x.get("peak"), "obstruction_pct": x.get("obstruction_pct"),
                          "mph": None, "before": None, "after": None, "flagged": None,
                          "flag_source": "n/m", "detect_ms": None, "recovery_ms": None})
        route += [{"lat": p[0], "lon": p[1], "t": 0, "mph": None} for p in r.get("route", [])]
    drops.sort(key=lambda d: d["start_ms"] or 0)
    first = reps[0] if reps else {}
    return {"drops": drops, "route": route,
            "samples": {"format": "drive report (app's own drop list)"},
            "summary": {"drops": len(drops), "miles": first.get("distance_mi"),
                        "connected_pct": first.get("connected_pct"), "ping_p50_ms": first.get("ping_p50_ms"),
                        "ping_p95_ms": first.get("ping_p95_ms"), "reports": len(reps)},
            "start_ms": first.get("start_ms"), "end_ms": first.get("stop_ms")}


# ----------------------------------------------------------------- output
def fmt_time(ms, tz):
    if ms is None:
        return "n/m"
    return datetime.fromtimestamp(ms / 1000.0, tz).strftime("%H:%M:%S")


def fmt_dur(ms):
    if ms is None:
        return "n/m"
    s = ms / 1000.0
    return f"{s:.1f} s" if s < 60 else f"{int(s // 60)} m {int(round(s % 60))} s"


def fmt(v, nd=1, unit=""):
    return "n/m" if v is None else f"{v:.{nd}f}{unit}"


def fmt_loc(d, nd):
    if d.get("place"):
        base = d["place"]
    elif d.get("lat") is None:
        return "n/m"
    else:
        base = ""
    if d.get("lat") is None:
        return base
    c = f"{d['lat']:.{nd}f}, {d['lon']:.{nd}f}"
    return f"{base} ({c})" if base else c


def drop_table(name, res, tz, nd):
    rows = ["| # | Time | Type | Location | Duration | Peak | Before (ping ms / loss % / down Mbps) | "
            "After (ping ms / loss % / down Mbps) | Flagged by outage_monitor | Detect latency | Recovery to 80% downlink |",
            "|---|---|---|---|---|---|---|---|---|---|---|"]
    for i, d in enumerate(res["drops"], 1):
        def ba(x):
            return "n/m" if not x else " / ".join(fmt(x[k], 1) for k in ("ping_ms", "loss_pct", "down_mbps"))
        flag = "n/m" if d["flagged"] is None else (("yes" if d["flagged"] else "no") + f" ({d['flag_source']})")
        note = " (open-ended)" if d.get("open_ended") else (" (gap-inferred)" if d.get("inferred_from_gap") else "")
        rows.append(f"| {i} | {fmt_time(d['start_ms'], tz)} | {d['metric']} | {fmt_loc(d, nd)} | "
                    f"{fmt_dur(d['duration_ms'])}{note} | {fmt(d['peak'])} | {ba(d['before'])} | {ba(d['after'])} | "
                    f"{flag} | {'n/m' if d['detect_ms'] is None else str(int(d['detect_ms'])) + ' ms'} | "
                    f"{'n/m' if d['recovery_ms'] is None else fmt_dur(d['recovery_ms'])} |")
    return f"### {name}\n\n" + "\n".join(rows) + "\n"


def summary_table(results):
    rows = ["| Drive | Miles | Span | Dish samples | Pixel frames | Drops | LINK / PING / LOSS / OBST | Connected % | "
            "Drop duration median / p95 / max (s) | Ping p50 / p95 (ms) |", "|" + "---|" * 10]
    for name, r in results.items():
        s, sm = r["summary"], r["samples"]
        by = s.get("by_metric") or {}
        dd = s.get("duration_s") or {}
        rows.append(f"| {name} | {fmt(s.get('miles'), 2)} | {fmt(s.get('span_s') and s['span_s'] / 60, 1, ' min')} | "
                    f"{sm.get('dish_samples', 'n/m')} | {sm.get('vehicle_frames', 'n/m')} | {s['drops']} | "
                    f"{' / '.join(str(by.get(m, 'n/m')) for m in METRICS)} | {fmt(s.get('connected_pct'), 1)} | "
                    f"{' / '.join(fmt(dd.get(k), 1) for k in ('median', 'p95', 'max'))} | "
                    f"{fmt(s.get('ping_p50_ms'), 0)} / {fmt(s.get('ping_p95_ms'), 0)} |")
    return "\n".join(rows) + "\n"


def repeat_spots(results, radius_m):
    pts = []
    for name, r in results.items():
        for i, d in enumerate(r["drops"], 1):
            if d.get("lat") is not None:
                pts.append((name, i, d))
    clusters = []
    for p in pts:
        for c in clusters:
            if haversine_m((p[2]["lat"], p[2]["lon"]), c["centre"]) <= radius_m:
                c["members"].append(p)
                n = len(c["members"])
                c["centre"] = (sum(m[2]["lat"] for m in c["members"]) / n, sum(m[2]["lon"] for m in c["members"]) / n)
                break
        else:
            clusters.append({"centre": (p[2]["lat"], p[2]["lon"]), "members": [p]})
    return [c for c in clusters if len({m[0] for m in c["members"]}) >= 2], len(clusters)


def repeat_table(results, radius_m, nd):
    rep, total = repeat_spots(results, radius_m)
    head = f"{total} distinct drop spots (radius {radius_m:g} m); {len(rep)} seen on 2+ drives.\n\n"
    if not rep:
        return head
    rows = ["| Spot (centre) | Drives | Drops there |", "|---|---|---|"]
    for c in rep:
        names = sorted({m[0] for m in c["members"]})
        rows.append(f"| {c['centre'][0]:.{nd}f}, {c['centre'][1]:.{nd}f} | {', '.join(names)} | "
                    f"{', '.join(f'{m[0]} #{m[1]}' for m in c['members'])} |")
    return head + "\n".join(rows) + "\n"


def svg_map(name, res, trim_m, w=720, h=520, pad=28):
    route = res.get("route") or []
    pts = [(p["lat"], p["lon"]) for p in route]
    drops = [d for d in res["drops"] if d.get("lat") is not None]
    if len(pts) > 2 and trim_m > 0:
        acc, a = 0.0, 0
        while a + 1 < len(pts) and acc < trim_m:
            acc += haversine_m(pts[a], pts[a + 1]); a += 1
        acc, b = 0.0, len(pts) - 1
        while b - 1 > a and acc < trim_m:
            acc += haversine_m(pts[b], pts[b - 1]); b -= 1
        pts = pts[a:b + 1]
    allp = pts + [(d["lat"], d["lon"]) for d in drops]
    if not allp:
        return None
    lat0 = sum(p[0] for p in allp) / len(allp)
    kx = math.cos(math.radians(lat0))
    xs = [p[1] * kx for p in allp]
    ys = [p[0] for p in allp]
    minx, maxx, miny, maxy = min(xs), max(xs), min(ys), max(ys)
    span = max(maxx - minx, maxy - miny, 1e-6)
    sc = (min(w, h) - 2 * pad) / span

    def xy(lat, lon):
        return pad + (lon * kx - minx) * sc, h - pad - (lat - miny) * sc
    out = [f'<svg xmlns="http://www.w3.org/2000/svg" width="{w}" height="{h}" viewBox="0 0 {w} {h}" '
           f'role="img" aria-label="Drop locations, {name}">',
           f'<rect width="{w}" height="{h}" fill="{WHITE}"/>']
    if len(pts) > 1:
        d = " ".join(f"{x:.1f},{y:.1f}" for x, y in (xy(*p) for p in pts))
        out.append(f'<polyline points="{d}" fill="none" stroke="{BLACK}" stroke-width="2"/>')
    for i, dr in enumerate(res["drops"], 1):
        if dr.get("lat") is None:
            continue
        x, y = xy(dr["lat"], dr["lon"])
        out.append(f'<circle cx="{x:.1f}" cy="{y:.1f}" r="9" fill="{BLUE}" stroke="{WHITE}" stroke-width="1.5"/>')
        out.append(f'<text x="{x:.1f}" y="{y + 3.5:.1f}" font-family="Arial" font-size="10" font-weight="700" '
                   f'text-anchor="middle" fill="{WHITE}">{i}</text>')
    km = 1.0
    bar = km * 1000 / 111320.0 * sc
    if bar > w * 0.6:
        km, bar = 0.5, 500 / 111320.0 * sc
    out.append(f'<line x1="{pad}" y1="{h - 10}" x2="{pad + bar:.1f}" y2="{h - 10}" stroke="{BLACK}" stroke-width="3"/>')
    out.append(f'<text x="{pad + bar + 6:.1f}" y="{h - 6}" font-family="Arial" font-size="11" fill="{BLACK}">{km:g} km</text>')
    out.append(f'<text x="{pad}" y="16" font-family="Arial" font-size="12" font-weight="700" fill="{BLACK}">'
               f'{name}: {len(res["drops"])} drops ({sum(1 for d in res["drops"] if d.get("lat") is not None)} with a position; '
               f'numbers match the table){"; route ends trimmed" if len(pts) > 1 else "; no route in this input"}</text>')
    out.append("</svg>")
    return "\n".join(out)


# ----------------------------------------------------------------- main
def parse_pairs(items, what):
    out = {}
    for it in items or []:
        if "=" not in it:
            sys.exit(f"{what} must be LABEL=path[,path]: {it}")
        k, v = it.split("=", 1)
        out.setdefault(k, []).extend(p for p in v.split(",") if p)
    return out


def get_tz(name):
    try:
        from zoneinfo import ZoneInfo
        return ZoneInfo(name)
    except Exception:
        return timezone(timedelta(hours=-5), "EST")


def is_report(path):
    """A capture's first line is a JSON object with a "capture" key; anything else is a report."""
    with open(path, "r", encoding="utf-8") as fh:
        for line in fh:
            if line.strip():
                try:
                    return not (isinstance(json.loads(line), dict) and "capture" in json.loads(line))
                except ValueError:
                    return True
    return False


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    ap.add_argument("--drive", action="append", required=True, metavar="LABEL=path[,path]")
    ap.add_argument("--blackbox", action="append", metavar="LABEL=path")
    ap.add_argument("--gap-ms", type=int, default=2000)
    ap.add_argument("--radius-m", type=float, default=150)
    ap.add_argument("--coord-decimals", type=int, default=3)
    ap.add_argument("--trim-ends-m", type=float, default=500)
    ap.add_argument("--tz", default="America/New_York")
    ap.add_argument("--out-md")
    ap.add_argument("--out-json")
    ap.add_argument("--out-svg-dir")
    a = ap.parse_args(argv)
    tz = get_tz(a.tz)
    drives, bbs = parse_pairs(a.drive, "--drive"), parse_pairs(a.blackbox, "--blackbox")
    results = {}
    for label, paths in drives.items():
        bb = None
        for p in bbs.get(label, []):
            bb = (bb or []) + load_blackbox(p)
        caps = [p for p in paths if not is_report(p)]
        reps = [p for p in paths if is_report(p)]
        if caps:
            cap = {"kind": "capture", "format": None, "dish": [], "veh": [], "null_ticks": [], "path": ""}
            for p in caps:
                c = load_capture(p)
                cap["format"] = cap["format"] or c["format"]
                for k in ("dish", "veh", "null_ticks"):
                    cap[k] += c[k]
            cap["dish"].sort(key=lambda s: s["t"]); cap["veh"].sort(key=lambda s: s["t"])
            cap["null_ticks"].sort()
            r = analyse_capture(cap, bb, a.gap_ms)
            r["route"] = [{"lat": v["lat"], "lon": v["lon"]} for v in cap["veh"][::5]]
            results[label] = r
        elif reps:
            allr = []
            for p in reps:
                allr += load_report(p)
            if allr:
                results[label] = analyse_reports(allr)
    if not results:
        sys.exit("no usable drives")
    md = ["<!-- generated by scripts/analyze_dropouts.py; every value is computed from the input files -->\n",
          "## Summary\n", summary_table(results)]
    for name, r in results.items():
        md.append(drop_table(name, r, tz, a.coord_decimals))
    md += ["## Repeat spots\n", repeat_table(results, a.radius_m, a.coord_decimals)]
    text = "\n".join(md)
    if a.out_md:
        with open(a.out_md, "w", encoding="utf-8") as fh:
            fh.write(text)
    else:
        print(text)
    if a.out_json:
        with open(a.out_json, "w", encoding="utf-8") as fh:
            json.dump({k: {kk: vv for kk, vv in v.items() if kk != "route"} for k, v in results.items()}, fh, indent=1)
    if a.out_svg_dir:
        os.makedirs(a.out_svg_dir, exist_ok=True)
        for name, r in results.items():
            s = svg_map(name, r, a.trim_ends_m)
            if s:
                with open(os.path.join(a.out_svg_dir, f"dropouts_{name}.svg"), "w", encoding="utf-8") as fh:
                    fh.write(s)
    return 0


if __name__ == "__main__":
    sys.exit(main())
