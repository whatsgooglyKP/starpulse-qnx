#!/usr/bin/env python3
"""Tests for the laptop relay's auto-discovery responder (stdlib only).

    python -m unittest scripts/test_laptop_relay.py -v
"""
import json
import os
import socket
import sys
import threading
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import laptop_relay as relay  # noqa: E402


class DiscoveryResponderTest(unittest.TestCase):
    def setUp(self):
        self.sock = relay.open_discovery_socket("127.0.0.1", 0)
        self.port = self.sock.getsockname()[1]
        self.stop = threading.Event()
        self.t = threading.Thread(target=relay.discovery_responder, args=(self.sock, 9202, 9201, self.stop), daemon=True)
        self.t.start()
        self.client = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.client.settimeout(2.0)

    def tearDown(self):
        self.stop.set()
        self.t.join(timeout=2)
        self.sock.close()
        self.client.close()

    def test_answers_probe_with_json_to_sender(self):
        self.client.sendto(b"STARPULSE_DISCOVER 1", ("127.0.0.1", self.port))
        data, src = self.client.recvfrom(2048)
        self.assertEqual(src[1], self.port)
        doc = json.loads(data.decode("utf-8"))
        self.assertEqual(doc["service"], "starpulse_laptop_relay")
        self.assertEqual(doc["http_port"], 9202)
        self.assertEqual(doc["udp_port"], 9201)
        self.assertEqual(doc["ip"], "127.0.0.1")  # local address on the route back to the sender

    def test_ignores_other_datagrams(self):
        self.client.settimeout(0.6)
        self.client.sendto(b'{"lat":28.5}', ("127.0.0.1", self.port))
        with self.assertRaises(socket.timeout):
            self.client.recvfrom(2048)
        # still alive afterwards
        self.client.settimeout(2.0)
        self.client.sendto(b"STARPULSE_DISCOVER", ("127.0.0.1", self.port))
        self.assertIn(b"starpulse_laptop_relay", self.client.recvfrom(2048)[0])


class HelpersTest(unittest.TestCase):
    def test_reply_shape(self):
        doc = json.loads(relay.discovery_reply("127.0.0.1", 9202, 9201))
        self.assertEqual(set(doc), {"service", "ip", "http_port", "udp_port", "dashboard"})

    def test_local_ip_toward_loopback(self):
        self.assertEqual(relay.local_ip_toward("127.0.0.1"), "127.0.0.1")

    def test_handle_rejects_non_probe(self):
        class Dummy:
            sent = []

            def sendto(self, data, addr):
                self.sent.append((data, addr))

        d = Dummy()
        self.assertFalse(relay.handle_discovery_datagram(d, b"hello", ("10.0.0.2", 5000), 9202, 9201))
        self.assertTrue(relay.handle_discovery_datagram(d, b"STARPULSE_DISCOVER 1", ("127.0.0.1", 5000), 9202, 9201))
        self.assertEqual(d.sent[-1][1], ("127.0.0.1", 5000))


if __name__ == "__main__":
    unittest.main()
