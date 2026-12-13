import os
import tempfile
import unittest
from pathlib import Path
from unittest import mock

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")

import glassvpn
import portable
from PyQt6.QtWidgets import QApplication, QInputDialog, QFileDialog, QMessageBox


class PortableMenuTests(unittest.TestCase):
    def test_export_and_import_menu_handlers(self):
        app = QApplication.instance() or QApplication([])
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            with mock.patch.object(glassvpn, "SESSION_MODE", False), \
                 mock.patch.object(glassvpn, "SETTINGS", root / "settings.json"), \
                 mock.patch.object(glassvpn, "SERVERS", root / "servers.json"):
                tray = glassvpn.Tray(app)
                settings = {
                    "subscriptions": ["https://example.com/sub?token=test"],
                    "selected": "test-server",
                    "fallback_direct": True,
                    "vpn_only": ["claude.ai"],
                    "direct_apps": ["bank.exe"],
                }
                servers = [{
                    "name": "test-server", "uuid": "00000000-0000-0000-0000-000000000001",
                    "host": "vpn.example.com", "port": 8443, "type": "grpc", "security": "reality",
                    "sni": "www.example.com", "fp": "chrome", "pbk": "public-key", "sid": "01",
                    "flow": "", "path": "", "host_header": "", "service_name": "grpc", "alpn": "",
                    "encryption": "mlkem-test", "mode": "", "spx": "/test", "sub": None, "manual": True,
                }]
                tray.settings = settings
                tray.servers = servers
                target = root / "config.gvpn"
                with mock.patch.object(QFileDialog, "getSaveFileName", return_value=(str(target), "")), \
                     mock.patch.object(QInputDialog, "getText",
                                       side_effect=[("test-password", True), ("test-password", True)]), \
                     mock.patch.object(QMessageBox, "information"):
                    tray.export_config()
                self.assertTrue(target.exists())
                self.assertNotIn(b"vpn.example.com", target.read_bytes())

                tray.settings = {"subscriptions": [], "vpn_only": [], "direct_apps": []}
                tray.servers = []
                with mock.patch.object(QFileDialog, "getOpenFileName", return_value=(str(target), "")), \
                     mock.patch.object(QInputDialog, "getText", return_value=("test-password", True)), \
                     mock.patch.object(tray, "confirm", return_value=True), \
                     mock.patch.object(tray, "apply_rules"), \
                     mock.patch.object(tray, "rebuild_menu"), \
                     mock.patch.object(tray, "notify"):
                    tray.import_config()
                self.assertEqual("test-server", tray.settings["selected"])
                self.assertEqual(servers, tray.servers)
                self.assertEqual(["claude.ai"], tray.settings["vpn_only"])


if __name__ == "__main__":
    unittest.main()
