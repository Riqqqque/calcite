"""Small source and byte checks. No server, compiler, JVM or network required."""

from pathlib import Path
import re
import struct
import tomllib
import unittest

from vectors import CALLER, PLAYER, TICKET, examples, show, string

HERE = Path(__file__).resolve().parent


class InterfaceTests(unittest.TestCase):
    def test_consumer_identity(self):
        package = tomllib.loads((HERE / 'calx.toml').read_text('utf-8'))['package']
        manifest = tomllib.loads((HERE / 'bedrock_menu.toml').read_text('utf-8'))
        self.assertEqual(CALLER, package['name'])
        self.assertEqual(CALLER, manifest['id'])
        self.assertEqual(package['version'], manifest['version'])
        self.assertEqual({'commands', 'messaging'}, set(manifest['capabilities']))
        self.assertFalse(manifest['reloadable'])
        src = (HERE / 'bedrock_menu.calx').read_text('utf-8')
        self.assertIn('@plugin(id: "' + CALLER + '"', src)
        self.assertIn('version: "' + manifest['version'] + '"', src)
        self.assertIn('api: "' + manifest['api_version'] + '"', src)
        self.assertEqual(['bedmenu'], re.findall(r'@command\("([^"]+)"', src))

    def test_schema_frozen(self):
        src = (HERE / 'bedrock_ui.calx').read_text('utf-8')
        schema = re.findall(
            r'@service_fn\(service: "bedrock_ui", version: "1\.0\.0", index: (\d+), answer: "(\w+)"\)'
            r'\s+pub struct (\w+)\s*\{([^}]*)\}', src)
        self.assertEqual(len(schema), src.count('@service_fn'))
        self.assertEqual([
            ('0', 'i32', 'BedrockFeatures', ['player:u64']),
            ('1', 'u64', 'BedrockShow', ['player:u64', 'title:String', 'body:String', 'buttons:List<String>']),
            ('2', 'i32', 'BedrockPoll', ['player:u64', 'request:u64']),
        ], [(i, a, name, [f'{k}:{v}' for k, v in re.findall(r'pub (\w+): (\S+)', fields)])
            for i, a, name, fields in schema])
        self.assertEqual({'VERIFIED': '1', 'SIMPLE_FORM': '2', 'PENDING': '-1', 'CLOSED': '-2'},
                         dict(re.findall(r'pub const BEDROCK_(\w+): i32 = (-?\d+)', src)))


class WireTests(unittest.TestCase):
    def setUp(self):
        rows = list(examples())
        self.table = {item['name']: item for item in rows}
        self.assertEqual(len(rows), len(self.table))

    def test_known_bytes(self):
        self.assertEqual(PLAYER, 0x010000010000002a)
        self.assertEqual(TICKET, 42)
        self.assertEqual(self.table['features']['frame_hex'],
                         '000000000c626564726f636b5f6d656e75'
                         '0a040006706c61796572010000010000002a00')
        self.assertEqual(self.table['show']['args_hex'],
                         '0a040006706c61796572010000010000002a'
                         '0800057469746c6500054775696465'
                         '080004626f6479000c43686f6f7365206120746970'
                         '090007627574746f6e7308000000020004576f6f64000553746f6e6500')
        self.assertEqual(self.table['show']['reply_hex'], '04000000000000002a')
        self.assertEqual(self.table['poll_pending']['args_hex'],
                         '0a040006706c61796572010000010000002a04000772657175657374000000000000002a00')
        self.assertEqual(self.table['poll_pending']['reply_hex'], '03ffffffff')
        self.assertEqual(self.table['poll_second_button']['reply_hex'], '0300000001')
        self.assertEqual(self.table['poll_expired']['reply_hex'], '03fffffffe')

    def test_modified_utf(self):
        self.assertEqual(string('\u0000').hex(), '0002c080')
        self.assertEqual(string('\U0001f5fa').hex(), '0006eda0bdedb7ba')
        self.assertIn('eda0bdedb7ba', self.table['show_supplementary']['args_hex'])
        self.assertIn('c3a9', self.table['show_supplementary']['args_hex'])
        # The wire cap covers the most expensive valid combination after encoding.
        glyph = '\U0001f5fa'
        payload = show(glyph * 16, glyph * 128, (glyph * 16,) * 8)
        self.assertLessEqual(len(payload), 2048)

    def test_envelopes(self):
        for row in self.table.values():
            with self.subTest(case=row['name']):
                frame = bytes.fromhex(row['frame_hex'])
                index, n = struct.unpack_from('<IB', frame)
                self.assertEqual(index, row['index'])
                self.assertEqual(frame[5:5+n].decode('ascii'), row['caller'])
                self.assertEqual(frame[5+n:].hex(), row['args_hex'])
                if row['expected_status']:
                    self.assertEqual(row['reply_hex'], '')
                    continue
                self.assertLessEqual(len(frame) - 5 - n, 2048)
                reply = bytes.fromhex(row['reply_hex'])
                self.assertEqual((reply[0], len(reply)), (4, 9) if index == 1 else (3, 5))


if __name__ == '__main__':
    unittest.main()
