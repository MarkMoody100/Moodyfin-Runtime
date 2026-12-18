"""Fast host-side guardrails. Run alongside, not instead of, the JVM tests."""
import pathlib
import unittest
import xml.etree.ElementTree as ET

MAIN = pathlib.Path(__file__).resolve().parents[1] / 'src/main'
JAVA = MAIN / 'java/org/moodyfin/tv'
ANDROID = '{http://schemas.android.com/apk/res/android}'


def source(name):
    path = JAVA / (name + '.java')
    return path.read_text() if path.is_file() else ''


class Boundary(unittest.TestCase):
    def test_tv_only_minimum_permissions(self):
        path = MAIN / 'AndroidManifest.xml'
        self.assertTrue(path.is_file(), 'Missing Android TV launcher')
        root = ET.parse(path)
        self.assertEqual({e.get(ANDROID+'name') for e in root.findall('uses-permission')},
                         {'android.permission.INTERNET'})
        features = {e.get(ANDROID+'name'): e.get(ANDROID+'required') for e in root.findall('uses-feature')}
        self.assertEqual(features['android.hardware.touchscreen'], 'false')
        self.assertEqual(features['android.software.leanback'], 'true')
        app = root.find('application')
        self.assertEqual(app.get(ANDROID+'allowBackup'), 'false')
        self.assertEqual(app.get(ANDROID+'fullBackupContent'), 'false')
        self.assertEqual(app.get(ANDROID+'dataExtractionRules'), '@xml/no_transfer')
        self.assertEqual(app.get(ANDROID+'usesCleartextTraffic'), 'false')
        self.assertTrue(app.get(ANDROID+'banner'))
        self.assertEqual(len(app.findall('activity')), 1)
        self.assertEqual(app.find('activity/intent-filter/category').get(ANDROID+'name'),
                         'android.intent.category.LEANBACK_LAUNCHER')
        self.assertIsNone(app.find('activity/intent-filter/data'))

    def test_no_credentials_in_storage_logs_or_media_urls(self):
        sources = '\n'.join(p.read_text() for p in JAVA.glob('*.java'))
        disable = 'androidx.media3.common.util.Log.setLogLevel(androidx.media3.common.util.Log.LOG_LEVEL_OFF);'
        self.assertIn(disable, sources)
        forbidden = r'(?i)api_key|[?&]token=|SharedPreferences|openFileOutput|\bLog\s*\.|println\(|WebView|trustManager|hostnameVerifier\('
        self.assertRegex('android.util.Log.d("test", token)', forbidden)
        self.assertNotRegex('Catalog.Entry', forbidden)
        for line in sources.replace(disable, '').splitlines():
            self.assertNotRegex(line, forbidden)
        self.assertIn('.followRedirects(false)', source('Transport'))
        self.assertIn('.followSslRedirects(false)', source('Transport'))
        self.assertIn('Authorization', source('Transport'))
        self.assertIn('FLAG_SECURE', source('MainActivity'))
        self.assertIn('TYPE_TEXT_VARIATION_PASSWORD', source('Screens'))
        self.assertIn('setSaveEnabled(false)', source('Screens'))

    def test_only_one_player_and_one_data_path(self):
        player = source('Media3Player')
        self.assertIn('implements PlayerPort', player)
        self.assertIn('ProgressiveMediaSource.Factory', player)
        self.assertIn('OkHttpDataSource.Factory', player)
        self.assertIn('release()', player)
        self.assertNotIn('setMediaItem(', player)
        self.assertNotRegex(''.join(p.read_text() for p in JAVA.glob('*.java')),
                            r'android\.media\.MediaPlayer|VideoView|\.TranscodingUrl|\.Path\b')

    def test_server_bound_layout_and_matching_movie_filter(self):
        self.assertIn('"ServerId"', source('Viewer'))
        self.assertIn('"serverId"', source('Companion'))
        self.assertIn('includeItemTypes=Movie&', source('Library'))
        self.assertIn('FutureTask', source('Library'))
        self.assertIn('activeReads', source('Transport'))

    def test_native_api_case_and_optional_routes(self):
        sources = '\n'.join(p.read_text() for p in JAVA.glob('*.java'))
        for path in ('Users/AuthenticateByName', 'Users/Me', 'UserItems/Resume', 'Items/Latest',
                     'Moodyfin/v1/', 'bootstrap', 'rows/', '/PlaybackInfo', 'Sessions/Playing',
                     '/Progress', '/Stopped', 'Sessions/Logout'):
            self.assertIn(path, sources, 'Missing route: '+path)
        for field in ('continueWatching', 'horizontalCards', 'jellyfin.continue', 'jellyfin.latest',
                      'ref', 'jellyfinId', 'library', 'rowId', 'contractMin', 'contractMax'):
            self.assertIn('"'+field+'"', source('Companion'), 'Missing contract field: '+field)


if __name__ == '__main__':
    unittest.main()
