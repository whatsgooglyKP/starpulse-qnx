#!/usr/bin/env python3
"""StarPulse laptop relay: Pixel 10 (Wi-Fi) <-> QNX 8.0 VM (VirtualBox host-only).

Runs on the Windows laptop, which sits on both the Starlink Wi-Fi (where the
Pixel 10 is) and the VirtualBox host-only network (where the QNX VM is,
192.168.56.101 by default). Zero dependencies, Python 3.8+.

  UDP 0.0.0.0:9201  ->  <qnx-ip>:9201   Pixel 10 GPS/IMU frames -> vehicle_rm (/dev/vehicle)
  TCP 0.0.0.0:9202  ->  <qnx-ip>:9202   Pixel 10 / browser HTTP  -> outage_monitor bridge

Bytes are forwarded unchanged; the relay never creates or edits telemetry.

    python scripts\\laptop_relay.py --qnx-ip 192.168.56.101

In the Pixel app, set the QNX host to the laptop's Wi-Fi IPv4 address (ipconfig).
Allow the ports once from an Administrator cmd:
    netsh advfirewall firewall add rule name="StarPulse vehicle UDP 9201" dir=in action=allow protocol=UDP localport=9201
    netsh advfirewall firewall add rule name="StarPulse bridge HTTP 9202" dir=in action=allow protocol=TCP localport=9202
"""

import argparse
import socket
import sys
import threading
import time

stats_lock = threading.Lock()
stats = {"udp_rx": 0, "udp_fwd": 0, "udp_bytes": 0, "udp_last_src": None,
         "tcp_conns": 0, "tcp_fail": 0, "tcp_bytes_up": 0, "tcp_bytes_down": 0}


def bump(key, n=1):
    with stats_lock:
        stats[key] += n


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
        try:
            tx.sendto(data, dst)
            bump("udp_fwd")
        except OSError as e:
            print(f"[udp] send to {dst} failed: {e}", flush=True)


def pump(src, dst, key):
    try:
        while True:
            buf = src.recv(65536)
            if not buf:
                break
            dst.sendall(buf)
            bump(key, len(buf))
    except OSError:
        pass
    finally:
        try:
            dst.shutdown(socket.SHUT_WR)
        except OSError:
            pass


def handle_tcp(client, qnx_ip, qnx_port):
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
    t = threading.Thread(target=pump, args=(client, upstream, "tcp_bytes_up"), daemon=True)
    t.start()
    pump(upstream, client, "tcp_bytes_down")
    t.join(timeout=5)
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
    ap.add_argument("--stats-s", type=float, default=10.0, help="stats print period, 0 = off")
    a = ap.parse_args()
    qu = a.qnx_udp_port or a.udp_port
    qh = a.qnx_http_port or a.http_port

    for target, args in ((udp_relay, (a.listen, a.udp_port, a.qnx_ip, qu)),
                         (tcp_relay, (a.listen, a.http_port, a.qnx_ip, qh))):
        threading.Thread(target=target, args=args, daemon=True).start()

    time.sleep(0.3)
    ips = lan_ips()
    if ips:
        print("Set the Pixel 10 app's QNX host to one of: " + ", ".join(ips), flush=True)
    print("Ctrl+C to stop.", flush=True)
    try:
        while True:
            time.sleep(a.stats_s if a.stats_s > 0 else 3600)
            if a.stats_s > 0:
                with stats_lock:
                    s = dict(stats)
                print(f"[stats] udp rx={s['udp_rx']} fwd={s['udp_fwd']} from={s['udp_last_src']} | "
                      f"http conns={s['tcp_conns']} fail={s['tcp_fail']} "
                      f"up={s['tcp_bytes_up']}B down={s['tcp_bytes_down']}B", flush=True)
    except KeyboardInterrupt:
        print("relay stopped", flush=True)
        return 0


if __name__ == "__main__":
    sys.exit(main())
