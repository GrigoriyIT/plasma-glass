import json
import unittest

import portable


SETTINGS = {
    "subscriptions": ["https://example.com/sub?token=test"],
    "selected": "test-server",
    "fallback_direct": True,
    "vpn_only": ["claude.ai", "ChatGPT.app"],
    "direct_apps": ["bank.exe"],
}
SERVERS = [{
    "name": "test-server", "uuid": "00000000-0000-0000-0000-000000000001",
    "host": "vpn.example.com", "port": 8443, "type": "grpc", "security": "reality",
    "sni": "www.example.com", "fp": "chrome", "pbk": "public-key", "sid": "01",
    "flow": "", "path": "", "host_header": "", "service_name": "grpc", "alpn": "",
    "encryption": "mlkem-test", "mode": "", "spx": "/test", "sub": None, "manual": True,
}]


class PortableTests(unittest.TestCase):
    def sealed(self):
        return portable.seal(SETTINGS, SERVERS, "test-password",
                             salt=bytes(range(16)), nonce=bytes(range(12)))

    def test_round_trip(self):
        settings, servers = portable.open_envelope(self.sealed(), "test-password")
        self.assertEqual(SETTINGS["subscriptions"], settings["subscriptions"])
        self.assertEqual(SETTINGS["vpn_only"], settings["vpn_only"])
        self.assertEqual(SERVERS, servers)

    def test_envelope_contains_no_plaintext_secrets(self):
        raw = self.sealed()
        for secret in (b"vpn.example.com", b"public-key", b"test-password", b"token=test"):
            self.assertNotIn(secret, raw)

    def test_wrong_password_and_tampering_are_rejected(self):
        with self.assertRaises(portable.PortableError):
            portable.open_envelope(self.sealed(), "wrong-password")
        envelope = json.loads(self.sealed())
        envelope["data"] = envelope["data"][:-4] + "AAAA"
        with self.assertRaises(portable.PortableError):
            portable.open_envelope(json.dumps(envelope).encode(), "test-password")

    def test_short_password_and_bad_shape_are_rejected(self):
        with self.assertRaises(portable.PortableError):
            portable.seal(SETTINGS, SERVERS, "short")
        with self.assertRaises(portable.PortableError):
            portable.open_envelope(b"{}", "test-password")


if __name__ == "__main__":
    unittest.main()
