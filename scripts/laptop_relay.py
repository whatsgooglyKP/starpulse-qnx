#!/usr/bin/env python3
"""StarPulse laptop relay: Pixel 10 (Wi-Fi) <-> QNX 8.0 VM (VirtualBox host-only).

Runs on the Windows laptop, which sits on both the Starlink Wi-Fi (where the
Pixel 10 is) and the VirtualBox host-only network (where the QNX VM is,
192.168.56.101 by default). Zero dependencies, Python 3.8+.

  UDP 0.0.0.0:9201  ->  <qnx-ip>:9201   Pixel 10 GPS/IMU frames -> vehicle_rm (/dev/vehicle)
  TCP 0.0.0.0:9202  ->  <qnx-ip>:9202   Pixel 10 / browser HTTP  -> outage_monitor bridge
  UDP 0.0.0.0:9203  (local)             auto-discovery: answers the app's "STARPULSE_DISCOVER"
                                        broadcast so the phone finds this laptop without an IP

Bytes are forwarded unchanged; the relay never creates or edits telemetry.

Mission Control dashboard: GET / and GET /index.html on the TCP port are served
straight from dashboard/index.html on this laptop (no QNX rebuild needed), so
right after `git pull` open  http://127.0.0.1:9202/  . Every other request,
including /starlink /vehicle /events /metrics /health /capture and GET/POST
/reports (Drive Reports from the Android app), is forwarded to QNX
outage_monitor unchanged.

Drive capture: real Pixel UDP frames and live /starlink responses flowing
through the relay are appended to captures/drive_YYYYMMDD_HHMMSS.jsonl (repo
root, git-ignored). The file is created on the first real frame; nothing is
written while idle. Disable with --no-capture.

    python scripts\\laptop_relay.py --qnx-ip 192.168.56.101

The Pixel app finds this relay by itself (leave its QNX host field blank). To type
it instead, use the Starlink Wi-Fi address printed at startup (--print-wifi-ip).
scripts\\windows\\StartStarPulse.bat adds the firewall rules; by hand, from an
Administrator cmd:
    netsh advfirewall firewall add rule name="StarPulse vehicle UDP 9201" dir=in action=allow protocol=UDP localport=9201
    netsh advfirewall firewall add rule name="StarPulse bridge HTTP 9202" dir=in action=allow protocol=TCP localport=9202
    netsh advfirewall firewall add rule name="StarPulse discovery UDP 9203" dir=in action=allow protocol=UDP localport=9203
"""

import argparse
import json
import os
import socket
import sys
import threading
import time

REPO_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
DASHBOARD_PATH = os.path.join(REPO_ROOT, "dashboard", "index.html")
CAPTURE_DIR = os.path.join(REPO_ROOT, "captures")

stats_lock = threading.Lock()
stats = {"discovery_replies": 0, "udp_rx": 0, "udp_fwd": 0, "udp_bytes": 0, "udp_last_src": None,
         "tcp_conns": 0, "tcp_fail": 0, "tcp_dashboard": 0, "tcp_bytes_up": 0, "tcp_bytes_down": 0}


def bump(key, n=1):
    with stats_lock:
        stats[key] += n


class DriveCapture:
    """Append-only JSONL log of REAL frames seen by the relay.

    The file is created lazily on the first real frame, so an idle relay never
    leaves an empty or placeholder capture behind.
    """

    STARLINK_MIN_INTERVAL_S = 0.25  # the dashboard + phone both poll /starlink

    def __init__(self, directory, enabled=True):
        self.directory = directory
        self.enabled = enabled
        self.lock = threading.Lock()
        self.fh = None
        self.path = None
        self.lines = 0
        self.last_starlink = 0.0

    def _open(self):
        os.makedirs(self.directory, exist_ok=True)
        self.path = os.path.join(self.directory, "drive_" + time.strftime("%Y%m%d_%H%M%S") + ".jsonl")
        self.fh = open(self.path, "a", encoding="utf-8")
        print(f"[capture] recording real frames to {self.path}", flush=True)

    def log(self, src, frame):
        if not self.enabled or not isinstance(frame, dict):
            return
        rec = {"capture": "laptop_relay", "src": src, "rx_unix_ms": int(time.time() * 1000), "frame": frame}
        try:
            line = json.dumps(rec, separators=(",", ":"))
            with self.lock:
                if self.fh is None:
                    self._open()
                self.fh.write(line + "\n")
                self.fh.flush()
                self.lines += 1
        except (OSError, ValueError) as e:
            self.enabled = False
            print(f"[capture] disabled: {e}", flush=True)

    def log_udp_vehicle(self, data):
        """A datagram from the Pixel is logged only if it is a JSON object."""
        if not self.enabled:
            return
        try:
            frame = json.loads(data.decode("utf-8"))
        except (UnicodeDecodeError, ValueError):
            return
        self.log("udp_vehicle", frame)

    def log_starlink_response(self, raw):
        """raw = full HTTP response bytes of GET /starlink; logged only when the dish is live."""
        if not self.enabled:
            return
        head, sep, body = raw.partition(b"\r\n\r\n")
        if not sep or not head.startswith(b"HTTP/1.") or b" 200" not in head.split(b"\r\n", 1)[0]:
            return
        try:
            frame = json.loads(body.decode("utf-8"))
        except (UnicodeDecodeError, ValueError):
            return
        if not isinstance(frame, dict) or frame.get("connected") is not True:
            return
        now = time.monotonic()
        with self.lock:
            if now - self.last_starlink < self.STARLINK_MIN_INTERVAL_S:
                return
            self.last_starlink = now
        self.log("http_starlink", frame)


capture = DriveCapture(CAPTURE_DIR, enabled=False)


def udp_relay(listen_host, listen_port, qnx_ip, qnx_port):
    rx = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    rx.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    rx.bind((listen_host, listen_port))
    tx = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    dst = (qnx_ip, qnx_port)
    print(f"[udp] {listen_host}:{listen_port} -> {qnx_ip}:{qnx_port}", flush=True)
    while True:
        try:
            data, src = rx.recvfrom(65535)
        except OSError as e:  # Windows raises ConnectionResetError on ICMP unreachable
            print(f"[udp] recv error: {e}", flush=True)
            continue
        with stats_lock:
            stats["udp_rx"] += 1
            stats["udp_bytes"] += len(data)
            first = stats["udp_last_src"] is None
            stats["udp_last_src"] = f"{src[0]}:{src[1]}"
        if first:
            print(f"[udp] first Pixel frame from {src[0]}:{src[1]} ({len(data)} bytes)", flush=True)
        capture.log_udp_vehicle(data)
        try:
            tx.sendto(data, dst)
            bump("udp_fwd")
        except OSError as e:
            print(f"[udp] send to {dst} failed: {e}", flush=True)


TEE_LIMIT = 256 * 1024


def pump(src, dst, key, tee=None):
    try:
        while True:
            buf = src.recv(65536)
            if not buf:
                break
            dst.sendall(buf)
            bump(key, len(buf))
            if tee is not None and len(tee) < TEE_LIMIT:
                tee.extend(buf)
    except OSError:
        pass
    finally:
        try:
            dst.shutdown(socket.SHUT_WR)
        except OSError:
            pass


def read_request_head(client, limit=16384, timeout=5.0):
    """Read bytes from the client until the end of the HTTP header block."""
    client.settimeout(timeout)
    buf = b""
    try:
        while b"\r\n\r\n" not in buf and len(buf) < limit:
            chunk = client.recv(4096)
            if not chunk:
                break
            buf += chunk
    except OSError:
        pass
    client.settimeout(None)
    return buf


def parse_request_line(head):
    line = head.split(b"\r\n", 1)[0].decode("latin-1", "replace").split(" ")
    if len(line) < 2:
        return None, None
    path = line[1].split("?", 1)[0]
    while len(path) > 1 and path.endswith("/"):
        path = path[:-1]
    return line[0].upper(), path


def serve_dashboard(client, method):
    try:
        with open(DASHBOARD_PATH, "rb") as f:
            body = f.read()
        status, ctype = b"200 OK", b"text/html; charset=utf-8"
    except OSError as e:
        body = ('{"error":"dashboard_missing","detail":"%s"}' % str(e).replace('"', "'")).encode("utf-8")
        status, ctype = b"404 Not Found", b"application/json"
    hdr = (b"HTTP/1.1 " + status + b"\r\nContent-Type: " + ctype +
           b"\r\nCache-Control: no-store\r\nConnection: close\r\nContent-Length: " +
           str(len(body)).encode() + b"\r\n\r\n")
    try:
        client.sendall(hdr if method == "HEAD" else hdr + body)
        bump("tcp_dashboard")
    except OSError:
        pass
    try:
        client.shutdown(socket.SHUT_WR)
    except OSError:
        pass
    client.close()


def handle_tcp(client, qnx_ip, qnx_port):
    head = read_request_head(client)
    if not head:
        client.close()
        return
    method, path = parse_request_line(head)

    # Only the root HTML page is answered locally; everything else is relayed.
    if method in ("GET", "HEAD") and path in ("/", "/index.html"):
        serve_dashboard(client, method)
        return

    try:
        upstream = socket.create_connection((qnx_ip, qnx_port), timeout=3)
        upstream.settimeout(None)
    except OSError as e:
        bump("tcp_fail")
        print(f"[tcp] cannot reach outage_monitor at {qnx_ip}:{qnx_port}: {e}", flush=True)
        body = (b'{"connected":false,"status":"qnx_bridge_unreachable","error":"laptop relay '
                b'could not connect to QNX outage_monitor"}')
        try:
            client.sendall(b"HTTP/1.1 502 Bad Gateway\r\nContent-Type: application/json\r\n"
                           b"Access-Control-Allow-Origin: *\r\nConnection: close\r\nContent-Length: "
                           + str(len(body)).encode() + b"\r\n\r\n" + body)
        except OSError:
            pass
        client.close()
        return
    bump("tcp_conns")
    try:
        upstream.sendall(head)  # the bytes already read from the client, unchanged
        bump("tcp_bytes_up", len(head))
    except OSError:
        upstream.close()
        client.close()
        return
    tee = bytearray() if (capture.enabled and method == "GET" and path == "/starlink") else None
    t = threading.Thread(target=pump, args=(client, upstream, "tcp_bytes_up"), daemon=True)
    t.start()
    pump(upstream, client, "tcp_bytes_down", tee)
    t.join(timeout=5)
    if tee:
        capture.log_starlink_response(bytes(tee))
    client.close()
    upstream.close()


def tcp_relay(listen_host, listen_port, qnx_ip, qnx_port):
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind((listen_host, listen_port))
    srv.listen(64)
    print(f"[tcp] {listen_host}:{listen_port} -> {qnx_ip}:{qnx_port}", flush=True)
    while True:
        client, _ = srv.accept()
        threading.Thread(target=handle_tcp, args=(client, qnx_ip, qnx_port), daemon=True).start()


DISCOVERY_PROBE = b"STARPULSE_DISCOVER"
DISCOVERY_SERVICE = "starpulse_laptop_relay"
DISH_IP = "192.168.100.1"


def local_ip_toward(dest_ip, port=9):
    """Local IPv4 the OS would use to reach dest_ip (no packet is sent: UDP connect only).

    For the phone's address this is the laptop's Starlink Wi-Fi IP, never a VirtualBox /
    Hyper-V adapter, because the route to the phone goes out the Wi-Fi interface.
    """
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect((dest_ip, port))
        ip = s.getsockname()[0]
        return None if ip.startswith("0.") else ip
    except OSError:
        return None
    finally:
        s.close()


def discovery_reply(src_ip, http_port, udp_port):
    """JSON reply for one discovery probe from src_ip (the phone)."""
    return json.dumps({
        "service": DISCOVERY_SERVICE,
        "ip": local_ip_toward(src_ip),
        "http_port": http_port,
        "udp_port": udp_port,
        "dashboard": "/",
    }, separators=(",", ":")).encode("utf-8")


def handle_discovery_datagram(sock, data, src, http_port, udp_port):
    """Replies (unicast, to the sender) only to a StarPulse probe. Returns True if it replied."""
    if not data.startswith(DISCOVERY_PROBE):
        return False
    try:
        sock.sendto(discovery_reply(src[0], http_port, udp_port), src)
    except OSError as e:
        print(f"[discovery] reply to {src[0]} failed: {e}", flush=True)
        return False
    bump("discovery_replies")
    return True


def open_discovery_socket(listen_host, port):
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    try:
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
    except OSError:
        pass
    sock.bind((listen_host, port))
    return sock


def discovery_responder(sock, http_port, udp_port, stop_event=None):
    """Answers the Android app's UDP broadcast probe so it can find this laptop by itself."""
    print(f"[discovery] answering StarPulse app probes on UDP {sock.getsockname()[0]}:{sock.getsockname()[1]}", flush=True)
    sock.settimeout(0.5)
    seen = set()
    while stop_event is None or not stop_event.is_set():
        try:
            data, src = sock.recvfrom(2048)
        except socket.timeout:
            continue
        except OSError as e:  # Windows: ConnectionResetError after ICMP unreachable
            if stop_event is not None and stop_event.is_set():
                break
            print(f"[discovery] recv error: {e}", flush=True)
            continue
        if handle_discovery_datagram(sock, data, src, http_port, udp_port) and src[0] not in seen:
            seen.add(src[0])
            print(f"[discovery] phone at {src[0]} found this relay (reply from {local_ip_toward(src[0])})", flush=True)


def wifi_ip():
    """The laptop's address on the Starlink Wi-Fi: the interface that routes to the dish."""
    return local_ip_toward(DISH_IP)


def lan_ips():
    ips = set()
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ips.add(info[4][0])
    except OSError:
        pass
    return sorted(ip for ip in ips if not ip.startswith("127."))


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--qnx-ip", default="192.168.56.101", help="QNX VM address (default 192.168.56.101)")
    ap.add_argument("--listen", default="0.0.0.0", help="laptop bind address (default 0.0.0.0)")
    ap.add_argument("--udp-port", type=int, default=9201, help="laptop UDP port (default 9201)")
    ap.add_argument("--http-port", type=int, default=9202, help="laptop TCP port (default 9202)")
    ap.add_argument("--qnx-udp-port", type=int, default=None, help="vehicle_rm port (default = --udp-port)")
    ap.add_argument("--qnx-http-port", type=int, default=None, help="outage_monitor port (default = --http-port)")
    ap.add_argument("--no-capture", action="store_true",
                    help="do not write captures/drive_*.jsonl (real-frame drive log)")
    ap.add_argument("--stats-s", type=float, default=10.0, help="stats print period, 0 = off")
    ap.add_argument("--discovery-port", type=int, default=9203,
                    help="UDP port answering the app's auto-discovery probe (default 9203)")
    ap.add_argument("--no-discovery", action="store_true", help="do not answer auto-discovery probes")
    ap.add_argument("--print-wifi-ip", action="store_true",
                    help="print this laptop's Starlink Wi-Fi IPv4 (route to 192.168.100.1) and exit")
    a = ap.parse_args()
    if a.print_wifi_ip:
        ip = wifi_ip()
        print(ip or "")
        return 0 if ip else 1
    qu = a.qnx_udp_port or a.udp_port
    qh = a.qnx_http_port or a.http_port
    capture.enabled = not a.no_capture

    for target, args in ((udp_relay, (a.listen, a.udp_port, a.qnx_ip, qu)),
                         (tcp_relay, (a.listen, a.http_port, a.qnx_ip, qh))):
        threading.Thread(target=target, args=args, daemon=True).start()

    if not a.no_discovery:
        try:
            dsock = open_discovery_socket(a.listen, a.discovery_port)
            threading.Thread(target=discovery_responder, args=(dsock, a.http_port, a.udp_port), daemon=True).start()
        except OSError as e:
            print(f"[discovery] cannot bind UDP {a.discovery_port} ({e}); type the IP in the app instead", flush=True)

    time.sleep(0.3)
    wip = wifi_ip()
    if wip:
        print(f"Starlink Wi-Fi IP of this laptop (the app finds it by itself; or type it): {wip}", flush=True)
    else:
        print("No route to the dish (192.168.100.1): join the Starlink Wi-Fi on this laptop.", flush=True)
    ips = [ip for ip in lan_ips() if ip != wip]
    if ips:
        print("Other adapters (VirtualBox / Hyper-V, not for the phone): " + ", ".join(ips), flush=True)
    print(f"Mission Control dashboard: http://127.0.0.1:{a.http_port}/", flush=True)
    if capture.enabled:
        print(f"Drive capture: {CAPTURE_DIR}{os.sep}drive_<timestamp>.jsonl (created on first real frame)", flush=True)
    print("Ctrl+C to stop.", flush=True)
    try:
        while True:
            time.sleep(a.stats_s if a.stats_s > 0 else 3600)
            if a.stats_s > 0:
                with stats_lock:
                    s = dict(stats)
                print(f"[stats] discovery replies={s['discovery_replies']} | udp rx={s['udp_rx']} fwd={s['udp_fwd']} from={s['udp_last_src']} | "
                      f"http conns={s['tcp_conns']} fail={s['tcp_fail']} "
                      f"up={s['tcp_bytes_up']}B down={s['tcp_bytes_down']}B | "
                      f"capture lines={capture.lines}", flush=True)
    except KeyboardInterrupt:
        print("relay stopped", flush=True)
        return 0


if __name__ == "__main__":
    sys.exit(main())
