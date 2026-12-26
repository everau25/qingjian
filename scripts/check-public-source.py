"""Public-source, compliance, redline, and maintainability audit for QingJian.

Verifies:
1. Unmodified GPL-3.0 root LICENSE (exact SHA-256).
2. NOTICE.md upstream & third-party attributions.
3. Pinned native OCR AARs, license texts, and Eigen source tarball checksums.
4. Zero credentials, keystores, signing configs, databases, or private binaries in public tree.
5. Zero references to unlicensed sibling `iJi` directory/code.
6. Zero `fallbackToDestructiveMigration` in production Kotlin/Java sources.
7. Zero `window.attributes.y` usage in `:app` production sources.
8. Zero forbidden AndroidManifest permissions/declarations in source and merged manifests.
9. `:app`, `:core`, and `:domain` production Kotlin LOC guard (warn > 500 LOC, fail > 650 LOC;
   zero grandfathered exceptions across all production Kotlin files).
"""
import argparse
import hashlib
import json
from pathlib import Path, PurePosixPath
import re
import subprocess
import sys
import zipfile

ROOT = Path(__file__).resolve().parents[1]
GPL3_SHA256 = '3972dc9744f6499f0f9b2dbf76696f2ae7ad8af9b23dde66d6af86c9dfb36986'

DIRECTORIES = {'app', 'core', 'domain', 'gradle', 'scripts', 'third_party', '.github'}
ROOT_FILES = {
    'NOTICE.md',
    'LICENSE',
    '.gitignore',
    '.gitattributes',
    'build.gradle.kts',
    'settings.gradle.kts',
    'gradle.properties',
    'gradlew',
    'gradlew.bat',
}
OPTIONAL_ROOT_FILES = {'README.md', 'CONTRIBUTING.md', 'SECURITY.md', 'HANDOFF.md', 'AGENTS.md'}
PRIVATE_PARTS = {'build', 'dist', 'output', 'node_modules', '__pycache__', '.gradle', '.kotlin', '.tools', '.git'}
PRIVATE_SUFFIXES = {
    '.log', '.pyc', '.apk', '.aab', '.jks', '.keystore', '.db', '.sqlite',
    '.sqlite3', '.hprof', '.pem', '.p12', '.pfx', '.pk8', '.idsig',
}
PRIVATE_NAMES = {'local.properties', 'local.signing.properties', 'signing.json', 'id_rsa', 'id_ed25519'}

SECRET_PATTERNS = {
    'github-token': rb'gh[pousr]_[A-Za-z0-9]{30,}|github_pat_[A-Za-z0-9_]{50,}',
    'openai-token': rb'sk-(?:proj-|svcacct-)?[A-Za-z0-9_-]{32,}',
    'google-api-key': rb'AIza[A-Za-z0-9_-]{35}',
    'aws-access-key': rb'AKIA[A-Z0-9]{16}',
    'private-key': rb'-----BEGIN (?:RSA |EC |OPENSSH |DSA |ENCRYPTED )?PRIVATE KEY-----',
    'signing-password': (
        rb'(?im)(?:'
        rb'["\']?(?:store_?password|key_?password)["\']?[ \t]*[:=][ \t]*["\'](?!\s*["\'])(?!\$\{)(?!\$[A-Za-z_])[^"\'\r\n]{4,}["\']'
        rb'|'
        rb'^[ \t]*(?:store_?password|key_?password)[ \t]*[:=][ \t]*(?![\[(\$"\'#\r\n])'
        rb'(?!(?:true|false|null|none|if\b|env:|file:|System\.|providers\.|project\.))[^\s"\'#;,\r\n]{4,}'
        rb')'
    ),
}

FORBIDDEN_MANIFEST_PERMISSIONS = (
    'INTERNET',
    'ACCESS_NETWORK_STATE',
    'ACCESS_WIFI_STATE',
    'BIND_ACCESSIBILITY_SERVICE',
    'BIND_NOTIFICATION_LISTENER_SERVICE',
    'READ_SMS',
    'RECEIVE_SMS',
    'QUERY_ALL_PACKAGES',
    'USE_EXACT_ALARM',
)
FORBIDDEN_MANIFEST_TOKENS = (
    'android.accessibilityservice.AccessibilityService',
    'android.service.notification.NotificationListenerService',
    'shizuku',
)

REQUIRED_NOTICE_TERMS = (
    'AldenHe/huayoupu-ledger',
    'PaddleOCR',
    'ONNX Runtime',
    'OpenCV',
    'Eigen',
    'AndroidX',
    'Kotest',
    'GPL-3.0',
)

LOC_WARN = 500
LOC_FAIL = 650

IJI_REF_PATTERN = re.compile(r'(?:\b|[/\\])iJi(?:\b|[/\\])')
DESTRUCTIVE_MIGRATION_PATTERN = re.compile(r'\bfallbackToDestructiveMigration\w*')
WINDOW_ATTR_Y_PATTERN = re.compile(r'\bwindow\.attributes\.y\b')
PII_MAINLAND_ID_PATTERN = re.compile(r'(?<!\d)[1-9]\d{5}(?:19|20)\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\d|3[01])\d{3}[\dXx](?!\d)')


def is_private_name(path: PurePosixPath) -> bool:
    if path.suffix.lower() in PRIVATE_SUFFIXES:
        return True
    lower_name = path.name.lower()
    return lower_name in PRIVATE_NAMES or lower_name.startswith('.env') or lower_name.endswith('-signing.json')


def publishable(name: str) -> bool:
    if '\\' in name or not name:
        return False
    path = PurePosixPath(name)
    if path.is_absolute() or '..' in path.parts or not path.parts:
        return False
    if path.parts[0] not in DIRECTORIES and name not in (ROOT_FILES | OPTIONAL_ROOT_FILES):
        return False
    if PRIVATE_PARTS.intersection(path.parts) or is_private_name(path):
        return False
    return True


def secret_kinds(data: bytes) -> list[str]:
    return [kind for kind, pattern in SECRET_PATTERNS.items() if re.search(pattern, data)]


def git_non_ignored_files() -> list[str]:
    if (ROOT / '.git').exists():
        raw = subprocess.check_output(['git', 'ls-files', '--cached', '--others', '--exclude-standard', '-z'], cwd=ROOT)
        return [name for name in raw.decode('utf-8').split('\0') if name]
    names = [
        p.relative_to(ROOT).as_posix()
        for directory in DIRECTORIES
        if (ROOT / directory).is_dir()
        for p in (ROOT / directory).rglob('*')
        if p.is_file()
    ]
    names += [name for name in (ROOT_FILES | OPTIONAL_ROOT_FILES) if (ROOT / name).is_file()]
    return names


def public_files() -> list[tuple[str, Path]]:
    raw_names = sorted(set(git_non_ignored_files()))
    # Fail immediately if any private keystore/signing/db file is unignored or tracked in Git!
    leaked_private = [
        name for name in raw_names
        if not PRIVATE_PARTS.intersection(PurePosixPath(name).parts) and is_private_name(PurePosixPath(name))
    ]
    if leaked_private:
        raise RuntimeError(f'Private/keystore/signing files detected in non-ignored repository tree: {leaked_private}')

    files: list[tuple[str, Path]] = []
    for name in raw_names:
        if not publishable(name):
            continue
        path = ROOT / name
        if path.is_symlink() or not path.resolve().is_relative_to(ROOT.resolve()):
            raise RuntimeError(f'External/symlink source cannot be exported: {name}')
        if path.is_file():
            files.append((name, path))
    return files


def verify_lock(path: Path, expected: str, size: int | None = None) -> None:
    if not path.is_file() or (size is not None and path.stat().st_size != size):
        raise RuntimeError(f'Missing/invalid pinned input: {path.relative_to(ROOT)}')
    if hashlib.sha256(path.read_bytes()).hexdigest() != expected:
        raise RuntimeError(f'Pinned checksum mismatch: {path.relative_to(ROOT)}')


def strip_xml_comments(xml_text: str) -> str:
    return re.sub(r'<!--.*?-->', '', xml_text, flags=re.DOTALL)


def audit_manifest(label: str, path: Path, errors: list[str]) -> None:
    text = strip_xml_comments(path.read_text(encoding='utf-8'))
    lower = text.lower()
    for perm in FORBIDDEN_MANIFEST_PERMISSIONS:
        if f'android.permission.{perm.lower()}' in lower:
            errors.append(f'Forbidden permission android.permission.{perm} in {label}')
    for token in FORBIDDEN_MANIFEST_TOKENS:
        if token.lower() in lower:
            errors.append(f'Forbidden declaration "{token}" in {label}')


def check(files: list[tuple[str, Path]]) -> tuple[list[dict[str, object]], list[str]]:
    errors: list[str] = []
    warnings: list[str] = []
    names = {name for name, _ in files}

    required = ROOT_FILES | {
        'gradle/libs.versions.toml',
        'gradle/wrapper/gradle-wrapper.jar',
        'gradle/wrapper/gradle-wrapper.properties',
        'core/build.gradle.kts',
        'domain/build.gradle.kts',
        'app/build.gradle.kts',
        'app/proguard-rules.pro',
        'app/src/main/AndroidManifest.xml',
        'scripts/prepare-ledger-build.py',
        'scripts/prepare-paddle-sdk.py',
        'scripts/prepare-v6-assets.py',
        'scripts/check-public-source.py',
        'scripts/init-release-keystore.ps1',
        'scripts/build-release.ps1',
        'third_party/ocr-runtime/config/upstream-lock.json',
        'third_party/ocr-runtime/config/ledger-v6-runtime-lock.json',
        'third_party/ocr-runtime/config/paddle-sdk.gradle.kts',
        'third_party/ocr-runtime/README.md',
    }
    missing = sorted(required - names)
    if missing:
        raise RuntimeError(f'Missing required public build/compliance files: {missing}')

    # 1. Exact GPL-3.0 LICENSE SHA-256
    license_sha = hashlib.sha256((ROOT / 'LICENSE').read_bytes()).hexdigest()
    if license_sha != GPL3_SHA256:
        errors.append(f'Root LICENSE SHA-256 mismatch: expected {GPL3_SHA256}, got {license_sha}')

    # 2. NOTICE.md required attributions
    notice_text = (ROOT / 'NOTICE.md').read_text(encoding='utf-8')
    for term in REQUIRED_NOTICE_TERMS:
        if term not in notice_text:
            errors.append(f'NOTICE.md missing required attribution term: {term}')

    # 3. Pinned native OCR inputs, licenses, and Eigen source archive
    lock = json.loads((ROOT / 'third_party/ocr-runtime/config/ledger-v6-runtime-lock.json').read_text(encoding='utf-8'))
    for item in lock['files']:
        verify_lock(ROOT / 'third_party/ocr-runtime' / Path(item['path']).name, item['sha256'], item['bytes'])
    upstream = json.loads((ROOT / 'third_party/ocr-runtime/config/upstream-lock.json').read_text(encoding='utf-8'))
    notices_dir = ROOT / 'third_party/ocr-runtime/licenses'
    for item in upstream['notices'] + json.loads((notices_dir / 'additional-notices.json').read_text(encoding='utf-8')):
        verify_lock(notices_dir / item['file'], item['sha256'])
    eigen_sha = lock['files'][0]['build']['eigenSourceSha256']
    verify_lock(ROOT / 'third_party/ocr-runtime/sources/eigen-1d8b82b.tar.gz', eigen_sha)

    # 4. File-by-file secret, PII, redline, iJi, and LOC checks
    secret_findings: list[dict[str, str]] = []
    manifest: list[dict[str, object]] = []

    for name, path in files:
        data = path.read_bytes()
        if len(data) >= 50 * 1024 * 1024:
            errors.append(f'Public file exceeds 50 MiB review limit: {name}')
        manifest.append({'path': name, 'bytes': len(data), 'sha256': hashlib.sha256(data).hexdigest()})

        if b'\0' in data:
            continue

        # Secret scan (skip self-definition regexes in check-public-source.py)
        if name != 'scripts/check-public-source.py':
            secret_findings.extend({'path': name, 'kind': kind} for kind in secret_kinds(data))

        try:
            text = data.decode('utf-8')
        except UnicodeDecodeError:
            continue

        is_self = name == 'scripts/check-public-source.py'
        is_test_file = '/src/test/' in name or '/src/androidTest/' in name or '/src/testFixtures/' in name
        is_prod_code = (
            (name.startswith(('app/src/main/', 'core/src/main/', 'domain/src/main/')))
            and path.suffix in {'.kt', '.java'}
        )

        # Zero iJi references in repository code/configs/docs (excluding this audit script and tests explicitly asserting zero iJi)
        if not is_self and not is_test_file and not name.startswith('third_party/'):
            if IJI_REF_PATTERN.search(text):
                errors.append(f'Forbidden reference to sibling iJi detected in {name}')

        # Zero fallbackToDestructiveMigration in production code
        if is_prod_code and DESTRUCTIVE_MIGRATION_PATTERN.search(text):
            errors.append(f'Forbidden fallbackToDestructiveMigration detected in {name}')

        # Zero window.attributes.y in :app production code
        if name.startswith('app/src/main/') and path.suffix in {'.kt', '.java'}:
            if WINDOW_ATTR_Y_PATTERN.search(text):
                errors.append(f'Forbidden window.attributes.y detected in {name}')

        # PII guard in production code / docs (real 18-digit mainland resident IDs)
        if not is_self and not is_test_file and not name.startswith('third_party/'):
            if PII_MAINLAND_ID_PATTERN.search(text):
                errors.append(f'Potential mainland ID PII detected in {name}')

        # :app, :core, and :domain production Kotlin LOC guard (warn > 500, fail > 650; zero exceptions)
        if name.startswith(('app/src/main/', 'core/src/main/', 'domain/src/main/')) and path.suffix == '.kt':
            module_label = ':' + name.split('/', 1)[0]
            loc = len(text.splitlines())
            if loc > LOC_FAIL:
                errors.append(f'{module_label} Kotlin file exceeds hard {LOC_FAIL} LOC cap ({loc} LOC): {name}')
            elif loc > LOC_WARN:
                warnings.append(f'{module_label} Kotlin file exceeds soft {LOC_WARN} LOC target ({loc} LOC): {name}')

        # Source AndroidManifest permission/declaration audit
        if path.name == 'AndroidManifest.xml' and name.startswith('app/src/'):
            audit_manifest(name, path, errors)

    # 5. Also audit any built merged manifests under app/build/intermediates/merged_manifest(s)
    for folder_name in ('merged_manifest', 'merged_manifests'):
        merged_root = ROOT / 'app/build/intermediates' / folder_name
        if merged_root.is_dir():
            for merged_manifest in sorted(merged_root.rglob('AndroidManifest.xml')):
                rel = merged_manifest.relative_to(ROOT).as_posix()
                audit_manifest(rel, merged_manifest, errors)

    if secret_findings:
        errors.append('Potential credentials in public files: ' + json.dumps(secret_findings, ensure_ascii=True))

    if errors:
        raise RuntimeError('Public source & redline check FAILED:\n' + '\n'.join(f'  - {err}' for err in errors))

    return manifest, warnings


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', type=Path, help='Write checked current sources as a ZIP, without Git history.')
    args = parser.parse_args()

    files = public_files()
    manifest, warnings = check(files)

    for warn in warnings:
        print(f'WARN: {warn}', file=sys.stderr)

    if args.output:
        output = args.output.resolve()
        if output.suffix != '.zip' or output.relative_to(ROOT.resolve()).parts[0] != 'output':
            raise RuntimeError('Source ZIP must be written below this project output/ directory')
        output.parent.mkdir(parents=True, exist_ok=True)
        with zipfile.ZipFile(output, 'w', zipfile.ZIP_DEFLATED) as archive:
            for name, path in files:
                archive.write(path, name)
            archive.writestr('SOURCE-MANIFEST.json', json.dumps(manifest, ensure_ascii=False, indent=2) + '\n')
        output.with_suffix('.sha256').write_text(
            hashlib.sha256(output.read_bytes()).hexdigest() + '  ' + output.name + '\n',
            encoding='utf-8',
        )

    print(
        f'PASS: {len(files)} public files verified; GPL-3.0 LICENSE, NOTICE.md, pinned OCR inputs, '
        f'Manifest redlines, zero iJi/destructive-migration/secrets/LOC caps OK ({len(warnings)} warnings).',
        flush=True,
    )
    if args.output:
        print(f'Source ZIP: {args.output}', flush=True)


if __name__ == '__main__':
    main()
