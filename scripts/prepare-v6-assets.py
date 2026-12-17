"""Verify pinned V6 inputs and generate offline OCR models, provenance, and license assets.

Pure-Python implementation (ZERO Node.js, ZERO network access).
Invoked by Gradle task PrepareV6Assets; only its generated output directory is modified.
"""
import argparse
import hashlib
import json
from pathlib import Path
import shutil

ROOT = Path(__file__).resolve().parents[1]

APACHE_2_GROUPS = (
    'androidx.',
    'org.jetbrains.kotlin:',
    'org.jetbrains.kotlinx:',
    'org.jetbrains:annotations:',
    'com.google.guava:',
    'org.jspecify:',
)


def digest(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def verify(path: Path, expected: str) -> None:
    if not path.is_file() or digest(path) != expected:
        try:
            rel = path.relative_to(ROOT)
        except ValueError:
            rel = path
        raise RuntimeError(f'Pinned V6 input missing or modified: {rel}')


def infer_license(coordinate: str) -> list[dict[str, str]]:
    if any(coordinate.startswith(prefix) for prefix in APACHE_2_GROUPS):
        return [{'name': 'Apache-2.0', 'url': 'https://www.apache.org/licenses/LICENSE-2.0'}]
    return [{'name': 'See upstream artifact metadata', 'url': ''}]


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', required=True, type=Path)
    parser.add_argument('--abi', required=True, choices=['arm64-v8a', 'x86_64'])
    parser.add_argument('--coordinates', required=True, type=Path)
    args = parser.parse_args()

    output = args.output.resolve()
    generated_root = (ROOT / 'app/build/generated').resolve()
    generated = output.relative_to(generated_root)
    if generated.parts[0] not in {'v6Assets', 'assets', 'ledgerAssets'} or len(generated.parts) < 2:
        raise RuntimeError(f'Only a generated app assets directory may be modified: {output}')

    lock = json.loads((ROOT / 'third_party/ocr-runtime/config/upstream-lock.json').read_text(encoding='utf-8'))
    native = json.loads((ROOT / 'third_party/ocr-runtime/config/ledger-v6-runtime-lock.json').read_text(encoding='utf-8'))

    if digest(ROOT / 'third_party/ocr-runtime/config/paddle-sdk.gradle.kts') != digest(ROOT / '.tools/ocr-ab/sdk/build.gradle.kts'):
        raise RuntimeError('SDK build adapter differs from tracked adapter; rerun scripts/prepare-ledger-build.py')

    for item in lock['sources']:
        verify(ROOT / '.tools/ocr-ab/sdk' / item['path'], item['sha256'])

    selected_native = [item for item in native['files'] if item['path'].endswith(f'-{args.abi}.aar')]
    if len(selected_native) != 2:
        raise RuntimeError(f'Expected 2 native AARs for ABI {args.abi}, found {len(selected_native)}')
    for item in selected_native:
        verify(ROOT / item['path'], item['sha256'])

    coordinates = sorted({line.strip() for line in args.coordinates.read_text(encoding='utf-8').splitlines() if line.strip()})
    if any(c.startswith(('com.microsoft.onnxruntime:onnxruntime-android:', 'org.opencv:opencv:')) for c in coordinates):
        raise RuntimeError('V6 build must use pinned reduced native AARs, not full Maven runtimes')
    if any('work-runtime' in c or 'shizuku' in c.lower() or 'okhttp' in c.lower() for c in coordinates):
        raise RuntimeError('Forbidden runtime dependency detected in resolved classpath')

    # Clean output directory before writing deterministic outputs.
    if output.exists():
        shutil.rmtree(output)
    output.mkdir(parents=True, exist_ok=True)

    # 1. Copy verified PP-OCRv6 Tiny detection and recognition models.
    model_manifest: list[dict[str, str]] = []
    for model in lock['models']:
        if not model['name'].startswith('PP-OCRv6_'):
            continue
        kind = 'det' if model['name'].endswith('_det') else 'rec'
        for item in model['extracted']:
            relative = f'models/v6/{kind}/{item["path"]}'
            source = ROOT / '.tools/ocr-ab/v6-assets' / relative
            verify(source, item['sha256'])
            target = output / relative
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(source, target)
            model_manifest.append({'path': relative, 'sha256': item['sha256']})

    # 2. Copy license & notice texts and generate structured licenses/inventory.json.
    licenses_dir = output / 'licenses'
    licenses_dir.mkdir(parents=True, exist_ok=True)
    inventory: list[dict[str, object]] = []

    def add_notice(
        coordinate: str,
        filename: str,
        source: Path,
        expected_sha: str | None = None,
        license_info: list[dict[str, str]] | None = None,
    ) -> None:
        if expected_sha is not None:
            verify(source, expected_sha)
        target = licenses_dir / filename
        shutil.copyfile(source, target)
        entry = next((e for e in inventory if e['coordinate'] == coordinate), None)
        if entry is None:
            entry = {
                'coordinate': coordinate,
                'licenses': license_info or [],
                'original_notices': [],
            }
            inventory.append(entry)
        notices_list = entry['original_notices']
        assert isinstance(notices_list, list)
        notices_list.append({'file': filename, 'sha256': digest(target)})

    add_notice(
        'com.evenau25:qingjian:GPL-3.0-only',
        'project-GPL-3.0.txt',
        ROOT / 'LICENSE',
        license_info=[{'name': 'GPL-3.0-only', 'url': 'https://www.gnu.org/licenses/gpl-3.0.txt'}],
    )
    add_notice(
        'com.evenau25:qingjian:GPL-3.0-only',
        'project-NOTICE.md',
        ROOT / 'NOTICE.md',
    )
    add_notice(
        'PaddlePaddle:PaddleOCR:V6-Tiny',
        'PaddleOCR-Apache-2.0.txt',
        ROOT / '.tools/ocr-ab/sdk/LICENSE',
        license_info=[{'name': 'Apache-2.0', 'url': 'https://www.apache.org/licenses/LICENSE-2.0'}],
    )
    source_note = ROOT / '.tools/ocr-ab/v6-assets/licenses/PaddleOCR-source.txt'
    if source_note.is_file():
        add_notice('PaddlePaddle:PaddleOCR:V6-Tiny', 'PaddleOCR-source.txt', source_note)

    for notice in lock['notices']:
        if notice['file'].startswith('OpenCV'):
            coord = 'org.opencv:opencv:4.12.0-minimal'
            lic = [{'name': 'Apache-2.0', 'url': 'https://www.apache.org/licenses/LICENSE-2.0'}]
        else:
            coord = 'com.microsoft.onnxruntime:onnxruntime-android:1.21.1-reduced'
            lic = [{'name': 'MIT', 'url': 'https://opensource.org/licenses/MIT'}]
        add_notice(
            coord,
            notice['file'],
            ROOT / '.tools/ocr-ab/v6-assets/licenses' / notice['file'],
            expected_sha=notice['sha256'],
            license_info=lic,
        )

    extra_dir = ROOT / 'third_party/ocr-runtime/licenses'
    for notice in json.loads((extra_dir / 'additional-notices.json').read_text(encoding='utf-8')):
        add_notice(
            notice['component'],
            notice['file'],
            extra_dir / notice['file'],
            expected_sha=notice['sha256'],
        )

    for coord in coordinates:
        inventory.append({
            'coordinate': coord,
            'licenses': infer_license(coord),
            'original_notices': [],
        })

    (licenses_dir / 'inventory.json').write_text(
        json.dumps(inventory, ensure_ascii=False, indent=2) + '\n',
        encoding='utf-8',
    )

    # 3. Write V6 provenance manifest.
    provenance = {
        'engine': 'paddle-v6-tiny',
        'sourceCommit': lock['commit'],
        'sourceRepository': lock['repository'],
        'buildAdapterSha256': digest(ROOT / 'third_party/ocr-runtime/config/paddle-sdk.gradle.kts'),
        'cpuArena': False,
        'numThreads': 4,
        'models': model_manifest,
        'abi': args.abi,
        'nativeRuntimes': selected_native,
        'modifications': (
            'Separate Gradle adapter disables CPU arena allocation (setCPUArenaAllocator(false)); '
            'model weights and pinned upstream SDK Kotlin files are unchanged.'
        ),
    }
    (output / 'v6-provenance.json').write_text(
        json.dumps(provenance, ensure_ascii=False, indent=2) + '\n',
        encoding='utf-8',
    )

    print(
        f'Verified V6: {len(model_manifest)} model/config assets, {len(lock["sources"])} SDK files, '
        f'{len(inventory)} inventory entries (ABI={args.abi}).',
        flush=True,
    )


if __name__ == '__main__':
    main()
