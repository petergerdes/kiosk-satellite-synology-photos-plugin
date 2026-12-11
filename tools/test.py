#!/usr/bin/env python3
"""Run NAS protocol and plugin lifecycle checks without a NAS or Android device."""
import hashlib
import argparse
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
from android_sdk import android_platform

root = Path(__file__).resolve().parents[1]
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('--live-config', type=Path, help='Private JSON file with albumUrl and albumPassword for a live NAS check')
parser.add_argument('--preview', action='store_true', help='Generate synthetic transition previews in .cache/preview')
args = parser.parse_args()
# Android provides org.json at runtime. This pinned jar is for JVM tests only.
json_jar = root / '.cache/json-20240303.jar'
digest = '3cf6cd6892e32e2b4c1c39e0f52f5248a2f5b37646fdfbb79a66b46b618414ed'
jar_urls = (
    'https://repo.maven.apache.org/maven2/org/json/json/20240303/json-20240303.jar',
    'https://maven-central.storage-download.googleapis.com/maven2/org/json/json/20240303/json-20240303.jar',
)
if not json_jar.exists():
    json_jar.parent.mkdir(exist_ok=True)
    last_error = None
    for attempt in range(3):
        for url in jar_urls:
            req = urllib.request.Request(url, headers={'User-Agent': 'kiosk-satellite-synology-photos-plugin-test/1.0'})
            try:
                with urllib.request.urlopen(req, timeout=30) as response:
                    data = response.read()
                if hashlib.sha256(data).hexdigest() != digest:
                    raise ValueError(f'Checksum mismatch from {url}')
                json_jar.write_bytes(data)
                last_error = None
                break
            except (urllib.error.URLError, TimeoutError, ValueError) as error:
                last_error = error
        if json_jar.exists():
            break
        time.sleep(2 ** attempt)
    if not json_jar.exists():
        raise SystemExit(f'Unable to download test JSON jar: {last_error}')
if hashlib.sha256(json_jar.read_bytes()).hexdigest() != digest:
    raise SystemExit('Test JSON jar checksum mismatch. Remove .cache/json-20240303.jar and retry.')

java_home = os.environ.get('JAVA_HOME')
def tool(name):
    return str(Path(java_home) / 'bin' / name) if java_home else name

sources = [*sorted((root / 'sdk/src').rglob('*.java')),
           *sorted((root / 'src').rglob('*.java')),
           *sorted((root / 'tests').rglob('*.java'))]
sdk_root = Path(os.environ.get('ANDROID_HOME', os.environ.get('ANDROID_SDK_ROOT', str(Path.home() / 'android-sdk'))))
platform = android_platform(sdk_root)
with tempfile.TemporaryDirectory(prefix='synology-plugin-test-') as directory:
    subprocess.run([tool('javac'), '--release', '8', '-cp', os.pathsep.join([str(json_jar), str(platform)]), '-d', directory, *map(str, sources)], check=True)
    subprocess.run([tool('java'), '-ea', '-cp', os.pathsep.join([directory, str(json_jar), str(platform)]),
                    'io.github.petergerdes.kiosk.synology.PluginTest',
                    *([str(args.live_config.resolve())] if args.live_config else [])], check=True)
    if args.preview:
        subprocess.run([tool('java'), '-cp', os.pathsep.join([directory, str(json_jar), str(platform)]),
                        'io.github.petergerdes.kiosk.synology.PluginTest', '--preview', str(root / '.cache/preview')], check=True)

for check in ['test_android_sdk.py', 'test_plugin_manifest.py', 'test_plugin_assets.py']:
    subprocess.run([sys.executable, str(root / 'tools' / check)], check=True)
