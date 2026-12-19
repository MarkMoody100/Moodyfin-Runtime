"""Offline CLI checks. No real adb, APK, network or device is needed."""
from contextlib import redirect_stderr, redirect_stdout
import hashlib
from io import StringIO
from pathlib import Path
import runpy
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

if __package__:
    from . import shield
else:
    import shield

SERIAL = '192.0.2.32:5555'
APK_BYTES = b'fake debug build'
DIGEST = hashlib.sha256(APK_BYTES).hexdigest()
ARGS = ['--serial', SERIAL, '--sha256', DIGEST]
ALPHA_BYTES = b'fake alpha build'
ALPHA_DIGEST = hashlib.sha256(ALPHA_BYTES).hexdigest()
ALPHA_ARGS = ['--alpha', '--serial', SERIAL, '--sha256', ALPHA_DIGEST]
ALPHA_NAME = 'MoodyfinTV-0.1.0-alpha.1.apk'
PROBES = [
    ['get-state'],
    ['shell', 'getprop', 'ro.build.version.sdk'],
    ['shell', 'pm', 'list', 'features'],
]
LEANBACK = 'feature:android.software.leanback'
TV = 'feature:android.hardware.type.television'
READY = ['device\r\n', '26\n', f'feature:PRIVATE\n{LEANBACK}\r\n{TV}\n']
INSTALLED = 'Performing Streamed Install\nSuccess\n'
LAUNCH = ['shell', 'am', 'start', '-W', '-n', 'org.moodyfin.tv.debug/org.moodyfin.tv.MainActivity']


def reply(text, status=0):
    return subprocess.CompletedProcess(['adb'], status, text, 'PRIVATE')


class ShieldUsageTests(unittest.TestCase):
    def test_help_is_offline_and_explains_the_safe_default(self):
        script = Path(__file__).with_name('shield.py')
        expected = script.resolve().parents[1] / 'clients/tv/build/outputs/apk/debug/MoodyfinTV-debug.apk'
        self.assertEqual(expected, shield.APK)
        output = StringIO()
        with patch.object(sys, 'argv', ['shield.py', '--help']), patch('subprocess.run') as run:
            with redirect_stdout(output), self.assertRaises(SystemExit) as result:
                runpy.run_path(str(script), run_name='__main__')
        self.assertEqual(0, result.exception.code)
        run.assert_not_called()
        for word in ('--serial', '--sha256', '--alpha', '--install', '--launch', 'check-only', 'trusted', 'debug'):
            self.assertIn(word, output.getvalue())
        self.assertEqual(script.resolve().parents[1] / 'artifacts/alpha' / ALPHA_NAME, shield.ALPHA_APK)


class ShieldTests(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.apk = Path(folder.name) / 'MoodyfinTV-debug.apk'
        self.apk.write_bytes(APK_BYTES)
        apk_patch = patch.object(shield, 'APK', self.apk)
        apk_patch.start()
        self.addCleanup(apk_patch.stop)
        self.alpha = Path(folder.name) / ALPHA_NAME
        self.alpha.write_bytes(ALPHA_BYTES)
        alpha_patch = patch.object(shield, 'ALPHA_APK', self.alpha)
        alpha_patch.start()
        self.addCleanup(alpha_patch.stop)
        run_patch = patch('subprocess.run')
        self.run_adb = run_patch.start()
        self.addCleanup(run_patch.stop)

    def invoke(self, args):
        output = StringIO()
        with redirect_stdout(output), redirect_stderr(output):
            try:
                status = shield.main(args)
            except SystemExit as exit_result:
                status = exit_result.code
        self.output = output.getvalue()
        for private in (SERIAL, DIGEST, ALPHA_DIGEST, str(self.apk), str(self.alpha), 'PRIVATE'):
            self.assertNotIn(private, self.output)
        return status

    def assert_commands(self, commands):
        calls = self.run_adb.call_args_list
        self.assertEqual([['adb', '-s', SERIAL, *cmd] for cmd in commands],
                         [call.args[0] for call in calls])
        for call in calls:
            self.assertGreater(call.kwargs['timeout'], 0)
            self.assertLessEqual(call.kwargs['timeout'], 180)
            self.assertFalse(call.kwargs.get('shell'))
            self.assertEqual(subprocess.DEVNULL, call.kwargs['stdin'])
            self.assertTrue(call.kwargs['capture_output'])

    def test_default_only_probes_selected_device(self):
        self.run_adb.side_effect = [reply(line) for line in READY]
        self.assertEqual(0, self.invoke([*ARGS[:3], DIGEST.upper()]))
        self.assertIn('check-only', self.output)
        self.assert_commands(PROBES)

    def test_alpha_requires_its_own_artifact_and_explicit_digest(self):
        self.assertEqual(2, self.invoke(ALPHA_ARGS[:3]))
        self.assertEqual(2, self.invoke(ALPHA_ARGS + ['--launch']))
        self.assertEqual(1, self.invoke(ARGS + ['--alpha', '--install']))
        self.alpha.unlink()
        self.assertEqual(1, self.invoke(ALPHA_ARGS + ['--install']))
        self.run_adb.assert_not_called()

    def test_alpha_check_only_does_not_require_debug_build(self):
        self.apk.unlink()
        self.run_adb.side_effect = [reply(line) for line in READY]
        self.assertEqual(0, self.invoke(ALPHA_ARGS))
        self.assertIn('check-only', self.output)
        self.assertIn('alpha', self.output)
        self.assert_commands(PROBES)

    def test_alpha_install_and_launch_use_selected_bytes_and_component(self):
        def fake_adb(command, **kwargs):
            if command[3] == 'install':
                self.snapshot = Path(command[-1])
                self.assertEqual(ALPHA_NAME, self.snapshot.name)
                self.assertEqual(ALPHA_BYTES, self.snapshot.read_bytes())
                return reply(INSTALLED)
            if command[3:5] == ['shell', 'am']:
                return reply('Status: ok')
            self.alpha.write_bytes(b'changed after verification')
            return reply(READY[PROBES.index(command[3:])])

        self.run_adb.side_effect = fake_adb
        self.assertEqual(0, self.invoke(ALPHA_ARGS + ['--install', '--launch']))
        launch = [*LAUNCH[:-1], 'org.moodyfin.tv/org.moodyfin.tv.MainActivity']
        self.assert_commands(PROBES + [['install', '-r', str(self.snapshot)], launch])
        self.assertFalse(self.snapshot.exists())
        self.assertNotIn('debug', self.output)

    def test_each_invalid_probe_blocks_install_and_launch(self):
        invalid = [
            ('state', ['', 'unauthorized', 'offline', 'device\nPRIVATE']),
            ('API', ['', '25', '+26', '2_6', '26 PRIVATE', '1' * 5000]),
            ('features', ['', TV, LEANBACK, f'{TV}\n{LEANBACK}_only', f'{LEANBACK}\nnot-{TV}']),
        ]
        for index, (step, samples) in enumerate(invalid):
            for sample in samples:
                with self.subTest(step=step, sample=sample[:40]):
                    self.run_adb.reset_mock()
                    self.run_adb.side_effect = [reply(line) for line in READY[:index] + [sample]]
                    self.assertEqual(1, self.invoke(ARGS + ['--install', '--launch']))
                    self.assertIn(step, self.output)
                    self.assert_commands(PROBES[:index + 1])

    def test_transport_errors_are_redacted_and_stop_the_workflow(self):
        for failure in (FileNotFoundError('PRIVATE'), subprocess.TimeoutExpired(['adb', SERIAL], 1),
                        reply('device', status=1)):
            with self.subTest(failure=failure):
                self.run_adb.reset_mock()
                self.run_adb.side_effect = [failure]
                self.assertEqual(1, self.invoke(ARGS + ['--install']))
                self.assertIn('adb', self.output)
                self.assert_commands(PROBES[:1])

    def test_install_uses_verified_bytes_even_if_build_is_replaced(self):
        def fake_adb(command, **kwargs):
            if command[3] == 'install':
                self.snapshot = Path(command[-1])
                self.assertEqual(self.apk.name, self.snapshot.name)
                self.assertEqual(APK_BYTES, self.snapshot.read_bytes())
                return reply(INSTALLED)
            self.apk.write_bytes(b'changed after verification')
            return reply(READY[PROBES.index(command[3:])])

        self.run_adb.side_effect = fake_adb
        self.assertEqual(0, self.invoke(ARGS + ['--install']))
        self.assertIn('installed', self.output)
        self.assertNotIn('check-only', self.output)
        self.assert_commands(PROBES + [['install', '-r', str(self.snapshot)]])
        self.assertFalse(self.snapshot.exists())

    def test_failed_install_never_retries_or_launches(self):
        for failure in (reply(''), reply('Not Success'), reply('Failure [INSTALL_FAILED_VERSION_DOWNGRADE]'),
                        reply('Success', status=1), subprocess.TimeoutExpired(['adb', SERIAL], 120)):
            with self.subTest(failure=failure):
                self.run_adb.reset_mock()
                self.run_adb.side_effect = [reply(line) for line in READY] + [failure]
                self.assertEqual(1, self.invoke(ARGS + ['--install', '--launch']))
                self.assertIn('install', self.output)
                snapshot = self.run_adb.call_args.args[0][-1]
                self.assert_commands(PROBES + [['install', '-r', snapshot]])
                self.assertFalse(Path(snapshot).exists())

    def test_launch_requires_positive_activity_result_after_install(self):
        for response, expected in [('Starting: Intent { PRIVATE }\nStatus: ok\nComplete\n', 0),
                                   ('', 1), ('Error: PRIVATE', 1), ('Status: timeout', 1)]:
            with self.subTest(response=response):
                self.run_adb.reset_mock()
                self.run_adb.side_effect = [reply(line) for line in [*READY, INSTALLED, response]]
                self.assertEqual(expected, self.invoke(ARGS + ['--install', '--launch']))
                self.assertIn('installed', self.output)
                self.assertIn('launch', self.output)
                snapshot = self.run_adb.call_args_list[3].args[0][-1]
                self.assert_commands(PROBES + [['install', '-r', snapshot], LAUNCH])

    def test_requires_unambiguous_operator_intent(self):
        for args in (ARGS[:2], ARGS[2:], ARGS + ['--launch'], ARGS + ['--inst'],
                     ARGS + ['--serial', 'other'], ARGS + ['--sha256', '0' * 64],
                     ARGS + ['--password', 'PRIVATE'], ['--serial', '', *ARGS[2:]],
                     ['--serial', 'bad value', *ARGS[2:]], ['--serial=-d', *ARGS[2:]],
                     [*ARGS[:3], 'PRIVATE'], [*ARGS[:3], 'g' * 64]):
            with self.subTest(args=args):
                self.assertEqual(2, self.invoke(args))
                self.run_adb.assert_not_called()

    def test_rejects_bad_local_artifact_before_contact(self):
        for contents in (None, b'', b'wrong build'):
            with self.subTest(contents=contents):
                if contents is None:
                    self.apk.unlink()
                else:
                    self.apk.write_bytes(contents)
                trusted = hashlib.sha256(b'').hexdigest() if contents == b'' else DIGEST
                self.assertEqual(1, self.invoke([*ARGS[:3], trusted, '--install']))
                self.assertIn('APK', self.output)
                self.run_adb.assert_not_called()


if __name__ == '__main__':
    unittest.main()
