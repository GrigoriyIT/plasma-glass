import importlib.machinery
import importlib.util
import json
import os
import tempfile
import unittest
from pathlib import Path
from unittest import mock

HERE = Path(__file__).resolve().parent


def load(name, path):
    loader = importlib.machinery.SourceFileLoader(name, str(path))
    spec = importlib.util.spec_from_loader(name, loader)
    module = importlib.util.module_from_spec(spec)
    loader.exec_module(module)
    return module


helper = load('glassvpn_linux_helper', HERE / 'glassvpn-helper')


class LinuxSessionTests(unittest.TestCase):
    def test_nft_is_a_runtime_table_with_final_drop(self):
        rules = helper.nft_rules(1000, '8.8.8.8', 443)
        self.assertTrue(rules.startswith('add table inet glassvpn_session\nflush table inet glassvpn_session\ntable inet glassvpn_session {'))
        self.assertIn('oifname "glassvpn0" accept', rules)
        self.assertIn('meta skuid 0 accept', rules)
        self.assertIn('ip daddr 8.8.8.8 tcp dport 443 meta skuid 1000 accept', rules)
        self.assertIn('counter drop', rules)

    def test_invalid_endpoint_is_rejected(self):
        for endpoint, port in [('127.0.0.1', 443), ('10.0.0.1', 443), ('8.8.8.8', 0)]:
            with self.assertRaises((ValueError, RuntimeError)):
                helper.nft_rules(1000, endpoint, port)

    def test_apply_and_clear_nft(self):
        with tempfile.TemporaryDirectory() as directory, \
             mock.patch.object(helper, 'RUN', Path(directory)), \
             mock.patch.object(helper, 'assert_nft') as verify, \
             mock.patch.object(helper.os, 'chown'), \
             mock.patch.object(helper, 'run') as command:
            helper.apply_nft(1000, '8.8.8.8', 443)
            command.assert_called_once_with('/usr/sbin/nft', '-f', str(Path(directory) / 'session.nft'))
            verify.assert_called_with(True)

    def test_cleanup_stops_xray_before_sing_box(self):
        calls = []
        with mock.patch.object(helper, 'stop_xrays', side_effect=lambda: calls.append('xray')), \
             mock.patch.object(helper, 'stop', side_effect=lambda: calls.append('sing-box')):
            helper.stop_all()
        self.assertEqual(calls, ['xray', 'sing-box'])

    def test_endpoint_comes_from_user_owned_xray_config(self):
        with tempfile.TemporaryDirectory() as directory:
            source = Path(directory) / 'sing-box.json'
            source.write_text('{}')
            source.with_name('xray.json').write_text(json.dumps({
                'outbounds': [{'tag': 'proxy', 'settings': {'vnext': [{'address': '8.8.8.8', 'port': 443}]}}],
            }))
            with mock.patch.dict(os.environ, {'SUDO_UID': str(os.getuid())}):
                self.assertEqual(helper.endpoint_from_xray(source), ('8.8.8.8', 443))

    def test_watchdog_service_has_no_persistent_firewall_load(self):
        service = (HERE / 'glassvpn-session.service').read_text()
        self.assertIn('session-watch', service)
        self.assertIn('Restart=always', service)
        self.assertNotIn('nft', service)


if __name__ == '__main__':
    unittest.main()
