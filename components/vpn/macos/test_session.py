import importlib.machinery
import importlib.util
import json
import os
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest import mock

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]


def load(name, path):
    loader = importlib.machinery.SourceFileLoader(name, str(path))
    spec = importlib.util.spec_from_loader(name, loader)
    module = importlib.util.module_from_spec(spec)
    loader.exec_module(module)
    return module


helper = load('glassvpn_helper', HERE / 'glassvpn-helper')
client = load('glassvpn_client', ROOT / 'components/vpn/glassvpn.py')


class SessionTests(unittest.TestCase):
    def test_runtime_pf_blocks_physical_output_and_allows_tun(self):
        rules = helper.pf_rules(501, '8.8.8.8', 443)
        self.assertIn('pass out quick on utun225 all no state', rules)
        self.assertIn('to 8.8.8.8 port 443 user 501', rules)
        self.assertTrue(rules.rstrip().endswith('block drop out quick all'))
        self.assertNotIn('load anchor', rules)

    def test_pf_rejects_invalid_transport(self):
        for endpoint, port in [('127.0.0.1', 443), ('8.8.8.8', 0), ('8.8.8.8', 65536)]:
            with self.assertRaises((ValueError, RuntimeError)):
                helper.pf_rules(501, endpoint, port)

    def test_pf_parser_accepts_session_rules(self):
        if not Path('/sbin/pfctl').exists():
            self.skipTest('macOS PF is required')
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'anchor'
            path.write_text(helper.pf_rules(501, '8.8.8.8', 443))
            result = subprocess.run(['/sbin/pfctl', '-n', '-a', helper.ANCHOR, '-f', str(path)],
                                    capture_output=True, text=True)
            self.assertEqual(result.returncode, 0, result.stderr)

    def test_persistent_anchor_has_no_boot_rule_load(self):
        stock = '''scrub-anchor "com.apple/*"
nat-anchor "com.apple/*"
rdr-anchor "com.apple/*"
dummynet-anchor "com.apple/*"
anchor "com.apple/*"
load anchor "com.apple" from "/etc/pf.anchors/com.apple"
'''
        with tempfile.TemporaryDirectory() as directory:
            base = Path(directory)
            pf = base / 'pf.conf'
            pf.write_text(stock)
            with mock.patch.object(helper, 'PF_CONF', pf), \
                 mock.patch.object(helper, 'PF_BACKUP', base / 'backup'), \
                 mock.patch.object(helper, 'PF_ANCHOR', base / 'anchor'), \
                 mock.patch.object(helper, 'RUN', base), \
                 mock.patch.object(helper, 'run'), \
                 mock.patch.object(helper.os, 'chown'):
                helper.ensure_main_anchor()
            patched = pf.read_text()
            self.assertLess(patched.index('\nanchor "glassvpn.session" quick'),
                            patched.index('\nanchor "com.apple/*"'))
            self.assertNotIn('load anchor "glassvpn.session"', patched)
            self.assertEqual((base / 'backup').read_text(), stock)

    def test_custom_pf_is_not_overwritten(self):
        with tempfile.TemporaryDirectory() as directory:
            pf = Path(directory) / 'pf.conf'
            pf.write_text('block all\n')
            with mock.patch.object(helper, 'PF_CONF', pf):
                with self.assertRaises(RuntimeError):
                    helper.ensure_main_anchor()
            self.assertEqual(pf.read_text(), 'block all\n')

    def test_endpoint_comes_only_from_valid_xray_transport(self):
        with tempfile.TemporaryDirectory() as directory:
            source = Path(directory) / 'sing-box.json'
            source.write_text('{}')
            source.with_name('xray.json').write_text(json.dumps({
                'outbounds': [{'tag': 'proxy', 'settings': {'vnext': [{'address': '8.8.8.8', 'port': 443}]}}],
            }))
            with mock.patch.dict(os.environ, {'SUDO_UID': str(os.getuid())}):
                self.assertEqual(helper.endpoint_from_xray(source), ('8.8.8.8', 443))

    def test_cleanup_stops_xray_even_if_sing_box_fails(self):
        calls = []

        def xray():
            calls.append('xray')

        def singbox():
            calls.append('sing-box')
            raise RuntimeError('test')

        with mock.patch.object(helper, 'stop_xrays', side_effect=xray), \
             mock.patch.object(helper, 'stop', side_effect=singbox):
            with self.assertRaises(RuntimeError):
                helper.stop_all()
        self.assertEqual(calls, ['xray', 'sing-box'])

    def test_fallback_blocks_only_vpn_only(self):
        server = client.parse_vless(
            'vless://00000000-0000-0000-0000-000000000000@192.0.2.1:443?type=tcp&security=none#test')
        config = client.build_config(server, [], '192.0.2.1', vpn_only=['example.com'], guard=True)
        rule = next(r for r in config['route']['rules'] if r.get('domain_suffix') == ['example.com'])
        self.assertEqual(rule['action'], 'reject')
        self.assertEqual(config['route']['final'], 'direct')

    def test_default_rules_migrate_once(self):
        settings = {'vpn_only': ['custom.example']}
        client.migrate_default_rules(settings)
        self.assertIn('custom.example', settings['vpn_only'])
        for domain in ('claudeusercontent.com', 'oaistatic.com', 'notion.com'):
            self.assertIn(domain, settings['vpn_only'])
        previous = list(settings['vpn_only'])
        client.migrate_default_rules(settings)
        self.assertEqual(previous, settings['vpn_only'])

    def test_client_shutdown_releases_session_after_core_failure(self):
        source = (ROOT / 'components/vpn/glassvpn.py').read_text()
        self.assertIn('finally:\n            if SESSION_MODE:\n                helper_session_stop()', source)


if __name__ == '__main__':
    unittest.main()
