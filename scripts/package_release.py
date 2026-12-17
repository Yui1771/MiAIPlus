#!/usr/bin/env python3
"""Package only distributable project files, never the reverse-engineering workspace."""
from pathlib import Path
import hashlib
import json
import re
import shutil
import zipfile


def apk_version(apk: Path) -> str:
    metadata = json.loads(apk.with_name('output-metadata.json').read_text(encoding='utf-8'))
    for element in metadata['elements']:
        if element['outputFile'] == apk.name:
            version = element['versionName']
            if re.fullmatch(r'[0-9a-f]{7}|[0-9]+\.[0-9]+\.[0-9]+(?:-[A-Za-z0-9.-]+)?', version):
                return version
    raise SystemExit(f'Missing or invalid version in build metadata for {apk.name}')


root = Path(__file__).resolve().parents[1]
release = root / 'app/build/outputs/apk/release/app-release-unsigned.apk'
preview = root / 'app/build/outputs/apk/preview/app-preview.apk'
version = apk_version(release)
if preview.is_file() and apk_version(preview) != version:
    raise SystemExit('Rebuild Preview and Release with the same version before packaging')
dist = root / 'dist'
dist.mkdir(exist_ok=True)
shutil.copyfile(release, dist / f'MiAIPlus-{version}-unsigned.apk')
if preview.is_file():
    shutil.copyfile(preview, dist / f'MiAIPlus-{version}-preview.apk')
files = ['.gitignore', 'AGENTS.md', 'README.md', 'LICENSE', 'NOTICE', 'settings.gradle', 'build.gradle', 'gradle.properties', 'gradlew', 'gradlew.bat', 'app/build.gradle', 'app/proguard-rules.pro']
# The desktop client directory can also contain virtual environments and private test sessions.
files.extend(f'tools/phone-use-mcp/{name}' for name in (
    'README.md', 'requirements.txt', 'server.py', 'test_server.py',
    'miaiplus_phone_use/__init__.py', 'miaiplus_phone_use/transport.py',
    'miaiplus_phone_use/identity.py', 'miaiplus_phone_use/wire.py',
))
for folder in ['app/src', 'gradle/wrapper', 'docs', 'scripts', 'third_party']:
    files.extend(str(p.relative_to(root)) for p in (root / folder).rglob('*') if p.is_file() and '__pycache__' not in p.parts and p.suffix != '.pyc' and not p.is_relative_to(root / 'docs/promo'))
with zipfile.ZipFile(dist / f'MiAIPlus-{version}-source.zip', 'w', zipfile.ZIP_DEFLATED) as archive:
    for name in sorted(files):
        archive.write(root / name, f'MiAIPlus-{version}/{name}')
checks = []
for artifact in sorted(dist.iterdir()):
    if not artifact.is_file() or artifact.name == 'SHA256SUMS.txt' or artifact.suffix == '.idsig':
        continue
    checks.append(f'{hashlib.sha256(artifact.read_bytes()).hexdigest()}  {artifact.name}')
(dist / 'SHA256SUMS.txt').write_text('\n'.join(checks) + '\n')
print(f'Packaged {version}; release signing remains the publisher’s responsibility.')
