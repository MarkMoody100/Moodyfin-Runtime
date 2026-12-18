"""Run a fresh, loopback-only Jellyfin 12.4 fixture. Never accepts a server URL."""
import argparse
import hashlib
import http.client
import json
import os
from pathlib import Path
import secrets
import shutil
import subprocess
import tempfile
import time
from urllib.parse import urlencode
from zipfile import ZipFile

IMAGE = 'jellyfin/jellyfin@sha256:7da5184caa38c553f219f6772476540081f392a68049e2b68c923f6daf877f8e'
ROOT = Path(__file__).resolve().parents[1]
PACKAGE = ROOT / 'server/artifacts/Moodyfin_0.1.0.0.zip'
PLUGIN = '5a56e5a2-1262-4007-95c7-2ca9cb95c097'
API = '/Moodyfin/v1'
SETTINGS = API + '/admin/settings'
LATEST = API + '/rows/jellyfin.latest'


def check(condition, message):
    if not condition:
        raise RuntimeError(message)


def docker(*args):
    return subprocess.check_output(['docker', *args], text=True, timeout=120).strip()


def install(folder):
    digest = hashlib.sha256(PACKAGE.read_bytes()).hexdigest()
    check(digest == PACKAGE.with_suffix('.zip.sha256').read_text().split()[0], 'ZIP digest mismatch')
    expected = {f'Moodyfin.{part}.dll' for part in ('Application', 'Plugin', 'JellyfinCompat')}
    with ZipFile(PACKAGE) as archive:
        check(set(archive.namelist()) == expected and len(archive.namelist()) == 3, 'Unexpected ZIP layout')
        folder.mkdir(parents=True)
        for name in expected:
            (folder / name).write_bytes(archive.read(name))
    print('ZIP checked:', digest, flush=True)


class Host:
    def __init__(self, root):
        self.root = root
        self.container = None
        self.password = secrets.token_urlsafe(24)
        self.accounts = {}
        self.prefix = ''

    def stop(self):
        if self.container:
            docker('stop', '--time', '20', self.container)
            self.container = None

    def start(self):
        self.container = docker(
            'run', '-d', '--rm', '--user', f'{os.getuid()}:{os.getgid()}',
            '--cap-drop', 'ALL', '--security-opt', 'no-new-privileges', '--dns', '127.0.0.1',
            '-v', f'{self.root}/config:/config', '-v', f'{self.root}/media:/media:ro',
            '--tmpfs', '/cache:rw,mode=1777', '-p', '127.0.0.1::8096', IMAGE)
        self.port = int(docker('port', self.container, '8096').split(':')[-1])
        deadline = time.monotonic() + 90
        while time.monotonic() < deadline:
            try:
                status, _, data = self.call('/System/Info/Public', expect=None)
                # The startup responder also returns HTTP 200, with degraded health.
                if status == 200 and isinstance(data, dict) and 'Version' in data and self.call('/health', expect=None)[2] == b'Healthy':
                    check(data['Version'] == '12.4.0', 'Unexpected fixture version')
                    return data
            except (OSError, http.client.HTTPException):
                pass
            time.sleep(0.4)
        raise RuntimeError('Disposable host failed readiness check')

    def call(self, path, actor='', body=None, *, method=None, expect=(200, 204), headers=None):
        # No redirect following, proxy variables, reusable credentials or remote input.
        auth = f'MediaBrowser Client="Test", Device="Fixture", DeviceId="fixture-{actor}", Version="1"'
        if actor in self.accounts:
            auth += f', Token="{self.accounts[actor]["AccessToken"]}"'
        request_headers = {'Authorization': auth, **(headers or {})}
        method = method or ('POST' if body is not None else 'GET')
        if body is not None:
            request_headers['Content-Type'] = 'application/json'
        connection = http.client.HTTPConnection('127.0.0.1', self.port, timeout=12)
        try:
            connection.request(method, self.prefix + path, None if body is None else json.dumps(body), request_headers)
            response = connection.getresponse()
            raw = response.read(4 * 1024 * 1024)
            if expect is not None:
                check(response.status in expect, f'{method} {path.split("?")[0]} returned {response.status}, expected {expect}')
            data = json.loads(raw) if raw and 'json' in response.getheader('Content-Type', '') else raw
            return response.status, response.headers, data
        finally:
            connection.close()

    def get(self, path, actor='admin'):
        return self.call(path, actor)[2]

    def login(self, actor):
        self.accounts.pop(actor, None)
        self.accounts[actor] = self.call('/Users/AuthenticateByName', actor, {'Username': actor, 'Pw': self.password})[2]
        return self.accounts[actor]['User']

    def seed(self):
        self.call('/Startup/Configuration', body={'UICulture': 'en-US', 'ServerName': 'Isolated fixture',
                                                  'MetadataCountryCode': 'US', 'PreferredMetadataLanguage': 'en'})
        self.call('/Startup/User')
        self.call('/Startup/User', body={'Name': 'admin', 'Password': self.password})
        self.call('/Startup/RemoteAccess', body={'EnableRemoteAccess': True})
        self.call('/Startup/Complete', method='POST')
        self.login('admin')
        for actor in ('viewer', 'restricted'):
            query = urlencode({'name': actor, 'collectionType': 'movies', 'paths': '/media/' + actor})
            self.call('/Library/VirtualFolders?' + query, 'admin', {'LibraryOptions': {
                'EnableRealtimeMonitor': False, 'EnableInternetProviders': False,
                'EnableChapterImageExtraction': False, 'AutomaticRefreshIntervalDays': 0}})
        tv = urlencode({'name': 'shows', 'collectionType': 'tvshows', 'paths': '/media/shows'})
        self.call('/Library/VirtualFolders?' + tv, 'admin', {'LibraryOptions': {'EnableRealtimeMonitor': False}})
        self.call('/Library/Refresh', 'admin', method='POST', expect=(200, 204))
        deadline = time.monotonic() + 75
        while len(self.movies('admin')) < 4 or len(self.get('/Items?recursive=true&includeItemTypes=Episode')['Items']) < 2:
            check(time.monotonic() < deadline, 'Fixture catalog did not index all four movies')
            time.sleep(0.5)
        folders = {row['Name']: row['ItemId'] for row in self.get('/Library/VirtualFolders')}
        for actor in ('viewer', 'restricted'):
            user = self.call('/Users/New', 'admin', {'Name': actor, 'Password': self.password})[2]
            policy = dict(user['Policy'], EnableAllFolders=False, EnabledFolders=[folders[actor]] + ([folders['shows']] if actor == 'viewer' else []),
                          IsAdministrator=False, EnableMediaPlayback=True)
            self.call(f'/Users/{user["Id"]}/Policy', 'admin', policy)
            self.login(actor)
        first, second = self.movies('viewer'), self.movies('restricted')
        check(len(first) == len(second) == 2 and first.isdisjoint(second), 'Native visibility is not disjoint')
        print('PASS: wizard, two libraries, two scoped viewers and admin', flush=True)

    def movies(self, actor):
        return {item['Id'] for item in self.get('/Items?recursive=true&includeItemTypes=Movie', actor)['Items']}

    def native(self):
        actor = 'viewer'
        me = self.get('/Users/Me', actor)
        check(me['Policy']['EnableMediaPlayback'] and not me['Policy']['IsDisabled'], 'Native playback disabled')
        items = self.get('/Items/Latest?groupItems=false&includeItemTypes=Movie&limit=20&enableUserData=true&enableImages=false&fields=PlayAccess', actor)
        check(len(items) == 2 and all(i.get('PlayAccess') == 'Full' for i in items), 'Native latest not playable')
        item = items[0]['Id']
        detail = self.get('/Items/' + item, actor)
        check(detail.get('PlayAccess') == 'Full', 'Native detail lacks play access')
        profile = {'Name': 'TV', 'MaxStreamingBitrate': 20000000, 'MaxStaticBitrate': 20000000,
                   'DirectPlayProfiles': [{'Type': 'Video', 'Container': 'mp4,mkv', 'VideoCodec': 'h264', 'AudioCodec': 'aac'}],
                   'TranscodingProfiles': [], 'CodecProfiles': [], 'SubtitleProfiles': [], 'ContainerProfiles': []}
        info = self.call(f'/Items/{item}/PlaybackInfo', actor, {
            'DeviceProfile': profile, 'StartTimeTicks': 0, 'MaxStreamingBitrate': 20000000,
            'MaxAudioChannels': 2, 'SubtitleStreamIndex': -1, 'AutoOpenLiveStream': False,
            'EnableDirectPlay': True, 'EnableDirectStream': False, 'EnableTranscoding': False})[2]
        source = info['MediaSources'][0]
        check(source['SupportsDirectPlay'], 'Direct playback not authorized')
        session = {'ItemId': item, 'MediaSourceId': source['Id'], 'PlaySessionId': info['PlaySessionId']}
        url = f'/Videos/{item}/stream?static=true&mediaSourceId={source["Id"]}&playSessionId={info["PlaySessionId"]}'
        data = self.call(url, actor, headers={'Range': 'bytes=0-1023'}, expect=(206,))[2]
        check(len(data) == 1024 and b'ftyp' in data, 'Missing MP4 header')
        for event, ticks in [('', 0), ('/Progress', 950000000), ('/Stopped', 950000000)]:
            self.call('/Sessions/Playing' + event, actor, dict(session, PositionTicks=ticks,
                      CanSeek=True, PlayMethod='DirectPlay', IsPaused=event == '/Progress', Failed=False))
        resume = self.get('/UserItems/Resume?includeItemTypes=Movie,Episode&limit=20&enableUserData=true&enableImages=false&fields=PlayAccess', actor)
        check(any(i['Id'] == item and i['UserData']['PlaybackPositionTicks'] == 950000000 for i in resume['Items']), 'Resume position not preserved')
        print('PASS: native latest, detail, direct negotiation, MP4 range, progress, stop and 95s resume', flush=True)

    def revoke_during_save(self):
        # Kestrel sends 100 Continue when the authorized controller first reads the body.
        # Use that as the synchronization point, not a guessed network delay.
        actor = 'editor'
        user = self.call('/Users/New', 'admin', {'Name': actor, 'Password': self.password})[2]
        policy_url = f'/Users/{user["Id"]}/Policy'
        self.call(policy_url, 'admin', dict(user['Policy'], IsAdministrator=True))
        self.login(actor)
        _, headers, before = self.call(SETTINGS, actor)
        order = list(reversed(before['values']['rowOrder']))
        payload = json.dumps({'values': {'rowOrder': order}}).encode()
        connection = http.client.HTTPConnection('127.0.0.1', self.port, timeout=10)
        try:
            connection.putrequest('PATCH', self.prefix + SETTINGS)
            token = self.accounts[actor]['AccessToken']
            connection.putheader('Authorization', f'MediaBrowser Client="Test", Device="Fixture", DeviceId="fixture-editor", Version="1", Token="{token}"')
            connection.putheader('If-Match', headers['ETag'])
            connection.putheader('Idempotency-Key', secrets.token_hex(16))
            connection.putheader('Content-Type', 'application/json')
            connection.putheader('Content-Length', str(len(payload)))
            connection.putheader('Expect', '100-continue')
            connection.endheaders()
            interim = b''
            while not interim.endswith(b'\r\n\r\n') and len(interim) < 4096:
                chunk = connection.sock.recv(1)
                check(chunk, 'Connection closed before upload')
                interim += chunk
            check(interim.startswith(b'HTTP/1.1 100 '), 'Controller did not admit the initial request')
            self.call(policy_url, 'admin', dict(user['Policy'], IsAdministrator=False))
            self.call(SETTINGS, actor, expect=(401, 403))
            connection.send(payload)
            status = connection.getresponse().status
        finally:
            connection.close()
        unchanged = self.get(SETTINGS) == before
        check(status in (401, 403) and unchanged, f'Demotion during save: HTTP {status}, unchanged={unchanged}')
        print('PASS: in-flight administrator demotion prevents mutation', flush=True)

    def catalog(self):
        params = '&enableImages=false&enableUserData=true&fields=PlayAccess,Overview'
        movies = '/Items?recursive=true&includeItemTypes=Movie&sortBy=SortName&sortOrder=Ascending'
        first, second = [self.get(movies + f'&startIndex={page}&limit=1' + params, 'viewer') for page in (0, 1)]
        check(first['TotalRecordCount'] == 2 and first['Items'][0]['Id'] != second['Items'][0]['Id'], 'Paging failed')
        check(not self.get(movies + '&searchTerm=restricted' + params, 'viewer')['Items'], 'Foreign search leak')
        check(len(self.get(movies + '&searchTerm=viewer' + params, 'viewer')['Items']) == 2, 'Search lost titles')
        favorite = '/UserFavoriteItems/' + first['Items'][0]['Id']
        self.call(favorite, 'viewer', method='POST')
        check(len(self.get(movies + '&isFavorite=true', 'viewer')['Items']) == 1, 'Favorite not added')
        check(not self.get(movies + '&isFavorite=true', 'restricted')['Items'], 'Favorite leaked')
        self.call(favorite, 'viewer', method='DELETE')
        check(not self.get(movies + '&isFavorite=true', 'viewer')['Items'], 'Favorite not removed')
        shows = self.get('/Items?recursive=true&includeItemTypes=Series' + params, 'viewer')['Items']
        check(len(shows) == 1, 'Synthetic series not indexed')
        show = shows[0]['Id']
        seasons = self.get(f'/Shows/{show}/Seasons?fields=PlayAccess,Overview', 'viewer')['Items']
        season = seasons[0]['Id']
        episodes = self.get(f'/Shows/{show}/Episodes?seasonId={season}' + params, 'viewer')['Items']
        check(len(episodes) == 2 and all(e['PlayAccess'] == 'Full' for e in episodes), 'Episode navigation failed')
        check(not self.get('/Items?recursive=true&includeItemTypes=Series', 'restricted')['Items'], 'Series leaked')
        self.get('/Shows/NextUp?limit=20' + params, 'viewer')
        print('PASS: movie pages, search isolation, favorite round trip, series, season, episodes and Next Up route', flush=True)

    def guide(self):
        from datetime import datetime, timedelta, timezone
        # The tuner and its generated source are both inside this disposable container.
        folder = self.root / 'media'
        (folder / 'fixture.m3u').write_text('#EXTM3U\n#EXTINF:-1 tvg-id="sample-1" tvg-chno="1",Sample One\n'
                                            'http://127.0.0.1:18080/example.ts\n')
        now = datetime.now(timezone.utc)

        def stamp(minutes):
            return (now + timedelta(minutes=minutes)).strftime('%Y%m%d%H%M%S +0000')

        programs = ''.join(f'<programme channel="sample-1" start="{stamp(m)}" stop="{stamp(m+60)}">'
                           f'<title>{title}</title></programme>' for m, title in [(-15, 'Local news'), (45, 'Cooking')])
        (folder / 'fixture.xml').write_text('<tv><channel id="sample-1"><display-name>Sample One</display-name>'
                                            '</channel>' + programs + '</tv>')
        self.call('/LiveTv/TunerHosts', 'admin', dict(Type='m3u', Url='/media/fixture.m3u', FriendlyName='Fixture', TunerCount=1))
        self.call('/LiveTv/ListingProviders?validateListings=false&validateLogin=false', 'admin',
                  dict(Type='xmltv', Path='/media/fixture.xml', EnableAllTuners=True))
        task = next(t for t in self.get('/ScheduledTasks') if t['Key'] == 'RefreshGuide')
        self.call('/ScheduledTasks/Running/' + task['Id'], 'admin', method='POST', expect=(200, 204, 409))
        end = time.monotonic() + 45
        while time.monotonic() < end:
            channels = self.get('/LiveTv/Channels?startIndex=0&limit=20&enableImages=false&enableUserData=false&fields=PlayAccess', 'viewer')['Items']
            if channels:
                channel = channels[0]['Id']
                rows = self.get('/LiveTv/Programs?channelIds=' + channel + '&hasAired=false&sortBy=StartDate&sortOrder=Ascending&startIndex=0&limit=80&enableImages=false&enableUserData=false&fields=PlayAccess', 'viewer')['Items']
                if len(rows) == 2:
                    break
            time.sleep(0.4)
        else:
            raise RuntimeError('Synthetic guide did not index both programs')
        detail = self.get('/LiveTv/Channels/' + channel, 'viewer')
        check(detail['Type'] == 'TvChannel' and detail['PlayAccess'] == 'Full' and detail['Id'] == channel,
              'Channel not revalidated')
        restricted = self.accounts['restricted']['User']
        self.call('/Users/' + restricted['Id'] + '/Policy', 'admin', dict(restricted['Policy'], EnableLiveTvAccess=False))
        check(self.get('/Users/Me', 'restricted')['Policy']['EnableLiveTvAccess'] is False, 'Revocation missing')
        self.call('/LiveTv/Channels/' + channel, 'restricted', expect=(403,))
        check([p['Name'] for p in rows] == ['Local news', 'Cooking'] and all(p['ChannelId'] == channel for p in rows),
              'Guide must preserve channel identity and schedule order')
        print('PASS: synthetic M3U channel, XMLTV now/next and selected channel identity', flush=True)
        self.tune(channel)

    def tune(self, channel):
        from urllib.parse import parse_qs, urlsplit
        docker('exec', '-d', self.container, '/usr/lib/jellyfin-ffmpeg/ffmpeg', '-v', 'error', '-re',
               '-f', 'lavfi', '-i', 'testsrc2=size=640x360:rate=25', '-f', 'lavfi', '-i', 'sine=frequency=440:sample_rate=44100',
               '-t', '80', '-c:v', 'libx264', '-preset', 'ultrafast', '-g', '25', '-c:a', 'aac',
               '-listen', '1', '-f', 'mpegts', 'http://127.0.0.1:18080/example.ts')
        # A probe connection would consume the single-use fixture. Observe its listening socket instead.
        deadline = time.monotonic() + 8
        while not any('0100007F:46A0' in line and ' 0A ' in line for line in
                      docker('exec', self.container, 'grep', '.', '/proc/net/tcp').splitlines()):
            check(time.monotonic() < deadline, 'Local tuner did not start')
            time.sleep(0.1)
        reply = self.negotiate(channel, True)
        source = reply['MediaSources'][0]
        handle = source['LiveStreamId']
        connection = http.client.HTTPConnection('127.0.0.1', self.port, timeout=15)
        try:
            returned = urlsplit(source['TranscodingUrl'])
            check(returned.path.lower().replace('-', '') == f'/videos/{channel}/stream', 'Unexpected live route')
            fields = parse_qs(returned.query)
            args = dict(MediaSourceId=source['Id'], PlaySessionId=reply['PlaySessionId'], LiveStreamId=handle)
            check(all(fields.get(k) == [v] for k, v in args.items()), 'Unbound channel source')
            check(source['Container'] == 'ts' and source['RequiresClosing'] and source['IsInfiniteStream'], 'Unsupported live format')
            check({s.get('Codec') for s in source['MediaStreams']} >= {'h264', 'aac'}, 'Unexpected live codecs')
            path = f'/Videos/{channel}/stream?' + urlencode(dict(args, static='false'))
            auth = 'MediaBrowser Client="Test", Device="Fixture", DeviceId="fixture-viewer", Version="1", Token="' + self.accounts['viewer']['AccessToken'] + '"'
            connection.request('GET', path, headers={'Authorization': auth})
            response = connection.getresponse()
            check(response.status == 200 and response.getheader('Content-Type') == 'video/mp2t', 'Live tune failed')
            data = response.read(2048)
            check(len(data) == 2048 and all(data[i] == 0x47 for i in range(0, len(data), 188)), 'Missing MPEG-TS packets')
        finally:
            connection.close()
            self.call('/LiveStreams/Close?' + urlencode({'liveStreamId': handle}), 'viewer', body={}, expect=(204,))
        print('PASS: synthetic live source, header-only MPEG-TS delivery and explicit stream close', flush=True)

    def quick_connect(self):
        check(self.get('/QuickConnect/Enabled') is True, 'Quick Connect not enabled')
        challenge = self.call('/QuickConnect/Initiate', 'tv', body={})[2]
        poll = '/QuickConnect/Connect?' + urlencode({'secret': challenge['Secret']})
        check(not self.call(poll, 'tv')[2]['Authenticated'], 'Challenge was already approved')
        self.call('/QuickConnect/Authorize?' + urlencode({'code': challenge['Code']}), 'viewer', method='POST')
        check(self.call(poll, 'tv')[2]['Authenticated'], 'No confirmed challenge')
        tv = self.call('/Users/AuthenticateWithQuickConnect', 'tv', {'Secret': challenge['Secret']})[2]
        check(tv['User']['Id'] == self.accounts['viewer']['User']['Id'], 'Wrong Quick Connect subject')
        self.accounts['tv'] = tv
        print('PASS: Quick Connect authorized only the selected viewer', flush=True)

    def preferences(self):
        route = API + '/preferences'
        _, headers, initial = self.call(route, 'viewer')
        check(initial['values']['homeFirst'] == 'default', 'Nondefault initial state')
        for scope, first in [('user', 'jellyfin.continue'), ('device', 'jellyfin.latest')]:
            body = {'scope': scope, 'values': {'homeFirst': first}}
            auth = {'If-Match': headers['ETag'], 'Idempotency-Key': secrets.token_hex(16)}
            _, headers, result = self.call(route, 'viewer', body, method='PATCH', headers=auth)
            check(result['values']['homeFirst'] == first, 'Preference not applied')
            check(self.call(route, 'viewer', body, method='PATCH', headers=auth)[2] == result, 'Replay mismatch')
        check(self.get(route, 'tv')['values']['homeFirst'] == 'jellyfin.continue', 'Device override leaked to second device')
        check(self.get(route, 'restricted')['values']['homeFirst'] == 'default', 'Preference leaked to another account')
        print('PASS: account preferences, device precedence and replay', flush=True)

    def negotiate(self, item, live):
        profile = {'Name': 'TV', 'MaxStreamingBitrate': 4000000, 'DirectPlayProfiles': [], 'CodecProfiles': [],
                   'SubtitleProfiles': [], 'ContainerProfiles': [], 'TranscodingProfiles': [{
                       'Type': 'Video', 'Context': 'Streaming', 'Protocol': 'http', 'Container': 'mkv',
                       'VideoCodec': 'h264', 'AudioCodec': 'aac', 'MaxAudioChannels': '2'}]}
        response = self.call(f'/Items/{item}/PlaybackInfo', 'viewer', dict(
            DeviceProfile=profile, EnableDirectPlay=False, EnableDirectStream=False, EnableTranscoding=True,
            AllowVideoStreamCopy=False, AllowAudioStreamCopy=False, AutoOpenLiveStream=live,
            StartTimeTicks=0, SubtitleStreamIndex=-1, MaxAudioChannels=2, MaxStreamingBitrate=4000000))[2]
        return response

    def progressive(self):
        from urllib.parse import urlsplit, parse_qs
        item = next(iter(self.movies('viewer')))
        response = self.negotiate(item, False)
        source = response['MediaSources'][0]
        url = urlsplit(source['TranscodingUrl'])
        fields = parse_qs(url.query)
        check(url.path.lower().replace('-', '') == f'/videos/{item}/stream.mkv', 'Unexpected transcode route')
        check(fields['MediaSourceId'][0].replace('-', '') == source['Id'].replace('-', ''), 'Wrong media source')
        check(fields['PlaySessionId'][0] == response['PlaySessionId'], 'Wrong session')
        check(any(t['Type'] == 'Audio' and not t.get('IsExternal') and t['Index'] == int(fields['AudioStreamIndex'][0])
                  for t in source['MediaStreams']), 'No internal audio selection')
        args = {key: fields[key][0] for key in ('AudioStreamIndex', 'VideoCodec', 'AudioCodec', 'VideoBitrate',
                'AudioBitrate', 'TranscodingMaxAudioChannels', 'allowVideoStreamCopy', 'allowAudioStreamCopy')}
        args.update(static='false', mediaSourceId=source['Id'], playSessionId=response['PlaySessionId'],
                    maxWidth=1920, maxHeight=1080, maxVideoBitDepth=8, subtitleStreamIndex=-1)
        data = self.get(f'/Videos/{item}/stream.mkv?' + urlencode(args), 'viewer')
        check(data.startswith(bytes.fromhex('1a45dfa3')), 'Transcode did not yield Matroska')
        print('PASS: progressive MKV transcode, authorized source, internal audio and header-only credentials', flush=True)

    def suggestions(self):
        route = API + '/discovery/query'
        self.call(route, body={'query': ''}, expect=(401,))
        query = {'query': '', 'filters': {'mediaType': 'movie', 'maxRuntimeMinutes': 120, 'limit': 8}}
        for actor in ('viewer', 'restricted'):
            result = self.call(route, actor, query)[2]
            check(result['mode'] == 'deterministic', 'Unexpected inference path')
            visible = {card['ref']['jellyfinId'] for card in result['results']}
            check(visible == self.movies(actor), 'Discovery did not match native visibility')
            other = 'viewer' if actor == 'restricted' else 'restricted'
            check(not self.call(route, actor, {'query': other})[2]['results'], 'Foreign discovery leak')
        phrase = self.call(route, 'viewer', {'query': 'movies under 2 hours'})[2]
        check({card['ref']['jellyfinId'] for card in phrase['results']} == self.movies('viewer'), 'Description scope mismatch')
        check('Under 120 minutes' in phrase['refinements'], 'No duration interpretation')
        denied = self.call(route, 'restricted', {'query': 'episodes after 2020'})[2]
        check(not denied['results'], 'Restricted series leaked through description search')
        self.call(route, 'viewer', {'query': '', 'filters': {'userId': 'ignored'}}, expect=(400,))
        check(self.call(API + '/requests', 'viewer', expect=(503,))[2]['code'] == 'requests_disabled', 'Requests unexpectedly enabled')
        print('PASS: grounded discovery, foreign queries, invalid filters and disabled requests', flush=True)

    def measure(self):
        # A loopback regression sample only, not a device or production SLO claim.
        for label, route in [('bootstrap', API + '/bootstrap'), ('latest', LATEST)]:
            times = []
            for _ in range(20):
                start = time.monotonic()
                self.get(route, 'viewer')
                times.append((time.monotonic() - start) * 1000)
            times.sort()
            print(f'LOOPBACK {label} n=20 p50={times[9]:.1f}ms p95={times[18]:.1f}ms max={times[-1]:.1f}ms', flush=True)

    def recover(self, order):
        # Snapshot only stopped synthetic state. Never take a host path from an argument.
        self.stop()
        files = list((self.root / 'config').rglob('Moodyfin.json'))
        check(len(files) == 1, 'Cannot identify a unique settings file')
        settings = files[0]
        original = settings.read_bytes()
        snapshot = self.root / 'saved.settings'
        snapshot.write_bytes(original)
        check(snapshot.read_bytes() == original, 'Settings snapshot failed verification')
        future = json.loads(original)
        future['schema'] = 999
        settings.write_text(json.dumps(future))
        self.start()
        response = self.call(SETTINGS, 'admin', expect=(503,))[2]
        check(response['code'] == 'settings_unavailable', 'Host did not reject unsupported schema')
        self.native()
        start = time.monotonic()
        self.stop()
        check(json.loads(settings.read_bytes())['schema'] == 999, 'Plugin rewrote incompatible state')
        snapshot.replace(settings)
        self.start()
        check(self.get(SETTINGS)['values']['rowOrder'] == order, 'Recovered state lost its last change')
        check(self.get(API + '/preferences', 'viewer')['values']['homeFirst'] == 'jellyfin.latest', 'Account state lost')
        print(f'PASS: incompatible settings rejected and matched state recovered in {time.monotonic() - start:.1f}s', flush=True)

    def enhanced(self):
        plugins = self.get('/Plugins')
        check(any(p['Id'].replace('-', '') == PLUGIN.replace('-', '') and p['Status'] == 'Active' for p in plugins), 'Plugin not active')
        self.call(API + '/bootstrap', expect=(401,))
        self.call(SETTINGS, 'viewer', expect=(403,))
        boot = self.get(API + '/bootstrap', 'viewer')
        check(boot['serverId'] == self.accounts['viewer']['ServerId'], 'Wrong server identity')
        check(boot['contractMin'] == '1.0', 'Unexpected contract')
        for actor in ('viewer', 'restricted'):
            page = self.get(LATEST + '?userId=' + self.accounts['admin']['User']['Id'], actor)
            ids = {i['ref']['jellyfinId'].replace('-', '') for i in page['items']}
            check(ids == self.movies(actor), 'Row differs from native visibility')
        page = self.get(LATEST + '?limit=1', 'viewer')
        cursor = LATEST + '?' + urlencode({'limit': 1, 'cursor': page['nextCursor']})
        self.call(cursor, 'restricted', expect=(400,))
        check(self.get(cursor, 'viewer')['items'][0]['ref'] != page['items'][0]['ref'], 'Duplicate page')
        check(self.get(API + '/rows/jellyfin.continue', 'viewer')['items'][0]['progressMs'] == 95000, 'Progress unit mismatch')
        _, headers, settings = self.call(SETTINGS, 'admin')
        order = list(reversed(settings['values']['rowOrder']))
        patch = {'values': {'rowOrder': order}}
        headers = {'If-Match': headers['ETag'], 'Idempotency-Key': secrets.token_hex(16)}
        self.call(SETTINGS, 'viewer', patch, method='PATCH', headers=headers, expect=(403,))
        changed = self.call(SETTINGS, 'admin', patch, method='PATCH', headers=headers)[2]
        replay = self.call(SETTINGS, 'admin', patch, method='PATCH', headers=headers)[2]
        check(changed == replay and changed['values']['rowOrder'] == order, 'Replay mismatch')
        self.call(SETTINGS, 'admin', {'values': settings['values']}, method='PATCH', headers=headers, expect=(409,))
        headers['Idempotency-Key'] = secrets.token_hex(16)
        self.call(SETTINGS, 'admin', patch, method='PATCH', headers=headers, expect=(412,))
        check([r['rowId'] for r in self.get(API + '/bootstrap', 'viewer')['rows']] == order, 'Order not visible')
        print('PASS: plugin identity, roles, row isolation, paging, replay, stale writes and order', flush=True)
        return order


def media(root):
    folder = root / 'media'
    folder.mkdir()
    docker('run', '--rm', '--network', 'none', '--user', f'{os.getuid()}:{os.getgid()}', '--cap-drop', 'ALL',
           '--entrypoint', '/usr/lib/jellyfin-ffmpeg/ffmpeg', '-v', f'{folder}:/out', IMAGE, '-v', 'error',
           '-f', 'lavfi', '-i', 'color=c=blue:s=320x180:r=10', '-f', 'lavfi', '-i', 'anullsrc=r=44100:cl=stereo',
           '-t', '360', '-c:v', 'libx264', '-preset', 'ultrafast', '-pix_fmt', 'yuv420p', '-c:a', 'aac',
           '-movflags', '+faststart', '/out/fixture.mp4')
    for actor in ('viewer', 'restricted'):
        (folder / actor).mkdir()
        for n in (1, 2):
            shutil.copyfile(folder / 'fixture.mp4', folder / actor / f'{actor} Sample {n} (2025).mp4')


    season = folder / 'shows/Silver Lake (2025)/Season 01'
    season.mkdir(parents=True)
    for n in (1, 2):
        shutil.copyfile(folder / 'fixture.mp4', season / f'Silver Lake S01E0{n}.mp4')


def run(native_only):
    with tempfile.TemporaryDirectory(prefix='first-watch-') as tmp:
        root = Path(tmp)
        (root / 'config').mkdir()
        media(root)
        host = Host(root)
        try:
            check(not host.start()['StartupWizardCompleted'], 'Refusing non-empty host')
            host.seed()
            host.quick_connect()
            host.catalog()
            host.guide()
            host.progressive()
            host.native()
            if native_only:
                return
            host.stop()
            plugin = root / 'config/plugins/Moodyfin_0.1.0.0'
            install(plugin)
            host.start()
            order = host.enhanced()
            host.suggestions()
            host.preferences()
            host.revoke_during_save()
            host.native()
            host.measure()
            host.recover(order)
            host.stop()
            plugin.rename(root / 'removed')
            host.start()
            host.call(API + '/bootstrap', 'viewer', expect=(404,))
            host.native()
            print('PASS: restart, removal and native regression')
        finally:
            host.stop()


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--native-only', action='store_true')
    run(parser.parse_args().native_only)
