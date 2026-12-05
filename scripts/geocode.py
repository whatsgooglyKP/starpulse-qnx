"""Laptop-side road-name helper for StarPulse QNX trip logs.

road_name(lat, lon) reverse-geocodes one GPS point with OpenStreetMap Nominatim
(https://nominatim.openstreetmap.org/reverse) and caches the answer in
data/geocode_cache.json, keyed by lat/lon rounded to 4 decimals (~11 m), so pins on
the same stretch never re-query.

Nominatim usage policy (https://operations.osmfoundation.org/policies/nominatim/):
  * at most 1 request per second
  * an identifying User-Agent (set below)
  * cache results; geocode drop and segment points only, never every sample
Show "(c) OpenStreetMap contributors" wherever these names appear.

Usage:
    python scripts/geocode.py 28.8528 -81.6851
"""
import json
import sys
import time
import urllib.parse
import urllib.request
from pathlib import Path

CACHE = Path(__file__).resolve().parents[1] / "data" / "geocode_cache.json"
UA = "StarPulseQNX/1.0 (+https://github.com/whatsgooglyKP/starpulse-qnx)"
ENDPOINT = "https://nominatim.openstreetmap.org/reverse"
_last_call = 0.0


def _load():
    return json.loads(CACHE.read_text(encoding="utf-8")) if CACHE.exists() else {}


def _save(cache):
    CACHE.parent.mkdir(parents=True, exist_ok=True)
    CACHE.write_text(json.dumps(cache, indent=2), encoding="utf-8")


def road_name(lat: float, lon: float) -> str:
    """Return "Road, Town" for a GPS point, using the local cache first.

    Falls back to "lat, lon" text when offline or when Nominatim has no name.
    """
    global _last_call
    key = f"{lat:.4f},{lon:.4f}"
    cache = _load()
    if key in cache:
        return cache[key]

    wait = 1.1 - (time.time() - _last_call)  # stay under 1 request/second
    if wait > 0:
        time.sleep(wait)

    q = urllib.parse.urlencode({"format": "jsonv2", "lat": lat, "lon": lon, "zoom": 17, "addressdetails": 1})
    req = urllib.request.Request(f"{ENDPOINT}?{q}", headers={"User-Agent": UA, "Accept-Language": "en"})
    try:
        with urllib.request.urlopen(req, timeout=10) as r:
            data = json.load(r)
    except OSError:
        return f"{lat:.5f}, {lon:.5f}"  # offline: coordinates, not cached
    finally:
        _last_call = time.time()

    addr = data.get("address", {})
    road = addr.get("road") or data.get("name")
    if not road:
        return f"{lat:.5f}, {lon:.5f}"
    town = next((addr[k] for k in ("city", "town", "village", "hamlet", "county") if addr.get(k)), "")
    name = f"{road}, {town}" if town and town != road else road

    cache[key] = name
    _save(cache)
    return name


if __name__ == "__main__":
    if len(sys.argv) != 3:
        sys.exit("usage: python scripts/geocode.py <lat> <lon>")
    print(road_name(float(sys.argv[1]), float(sys.argv[2])))
