"""DEB/AppImage extraction handoff for native-image packages, with real resource JARs and no app."""
import json
from pathlib import Path
import shutil
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parent))
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import artwork_contract
import client_config
import native_evidence
import native_fixture
import notice_contract
import verify

# A reviewed payload of another contract (ONNX), so the embedding check has a subject
# whatever the artwork/data rules currently pin.
ONNX_FIXTURE = 'backdrop-framing/fixture.onnx'


def artwork_jar():
    entries = {name: artwork_contract.linux_source(name).read_bytes() for name in artwork_contract.expected_resources()}
    entries[ONNX_FIXTURE] = b'fixture onnx model, reviewed by the onnx contract'
    entries[client_config.CONFIG_CLASS] = native_fixture.supabase_class()
    return entries


class NativeArtworkGateTest(unittest.TestCase):
    def build(self, root, embed_all=True):
        jars = {'application.jar': artwork_jar()}
        embedded = [name for name in jars['application.jar']
                    if not name.startswith('anime-mapping/') and not name.endswith('.class')
                    and (embed_all or name != ONNX_FIXTURE)]
        anime = {name: artwork_contract.data_provenance().with_name(name).read_bytes()
                 for name in native_evidence.ANIME_FILES}
        image, evidence, _ = native_fixture.make(root, jars=jars, embedded=embedded, anime=anime)
        self.info = {'git_commit': 'a' * 40, 'version': 'fixture',
                     'graalvm_release': native_evidence.release_fields(root / 'graalvm')}
        for name in ['bin/nuvio', 'bin/nuvio-htpc', 'lib/native/libplayer_bridge.so', 'lib/native/libquickjs.so',
                     'lib/native/libmpv.so.2', 'share/applications/com.nuvio.media.desktop.desktop',
                     'share/icons/hicolor/512x512/apps/com.nuvio.media.desktop.png',
                     'share/licenses/Nuvio/COPYING', 'share/licenses/quickjs-kt/LICENSE',
                     'share/licenses/mpv/LICENSE.GPL', verify.TORRSERVER, 'share/licenses/TorrServer/LICENSE',
                     'share/licenses/TorrServer/NOTICE.txt', 'lib/native/libnuvio_engine.so',
                     'share/licenses/NuvioEngine/LICENSE', 'share/licenses/NuvioEngine/NOTICE.txt',
                     'lib/native/libnuvio_whisper.so', 'share/licenses/whisper.cpp/LICENSE', 'share/licenses/whisper.cpp/NOTICE.txt',
                     verify.USENET_ENGINE, 'share/licenses/NuvioUsenet/LICENSE', 'share/licenses/NuvioUsenet/NOTICE.txt']:
            path = image / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(b'fixture, not a native binary')
            if name.startswith('bin/') or name in (verify.TORRSERVER, verify.USENET_ENGINE):
                path.chmod(0o755)
        shutil.copyfile(Path(verify.__file__).parent / 'com.nuvio.media.desktop.desktop',
                        image / 'share/applications/com.nuvio.media.desktop.desktop')
        (image / 'release-info.json').write_text(json.dumps(self.info))
        notice_contract.stage_notices(image)
        (image / 'lib/app').mkdir(parents=True, exist_ok=True)
        (image / 'lib/app/build-info.properties').write_text(
            'GIT_COMMIT=' + self.info['git_commit'] + '\nVERSION_NAME=fixture\n')
        native_fixture.smoke(evidence, image)
        work = root / 'work'
        (work / 'artifacts').mkdir()
        native_evidence.archive(work, work / 'artifacts/Nuvio-native-image-inputs-aaaaaaaaaaaa.tar', 1)
        (work / 'artifacts/Nuvio-TorrServer-source-aaaaaaaaaaaa.tar.gz').write_bytes(b't' * 4096)
        (work / 'artifacts/Nuvio-InnerTubeX-source-aaaaaaaaaaaa.tar.gz').write_bytes(b'i' * 4096)
        (work / 'artifacts/Nuvio-Engine-source-aaaaaaaaaaaa.tar.gz').write_bytes(b'e' * 4096)
        (work / 'artifacts/Nuvio-Whisper-source-aaaaaaaaaaaa.tar.gz').write_bytes(b'w' * 4096)
        (work / 'artifacts/Nuvio-Usenet-source-aaaaaaaaaaaa.tar.gz').write_bytes(b'u' * 4096)
        return work, image

    def audit(self, kind, embed_all=True, mutate=None):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            work, image = self.build(root, embed_all)
            (work / ('artifacts/fixture.' + ('deb' if kind == 'deb' else 'AppImage'))).write_bytes(b'x' * 4096)

            def run(args, **kwargs):
                if args[0] == 'dpkg-deb' and args[1] == '--extract':
                    shutil.copytree(image, Path(args[-1]) / 'opt/nuvio-htpc', symlinks=True)
                    if mutate:
                        mutate(Path(args[-1]) / 'opt/nuvio-htpc')
                elif '--appimage-extract' in args:
                    extracted = Path(kwargs['cwd']) / 'squashfs-root'
                    shutil.copytree(image, extracted / 'usr/lib/nuvio-htpc', symlinks=True)
                    if mutate:
                        mutate(extracted / 'usr/lib/nuvio-htpc')
                    (extracted / 'AppRun').write_text('fixture')
                    (extracted / 'AppRun').chmod(0o755)
            with patch.object(verify.subprocess, 'run', side_effect=run), \
                    patch.object(verify, 'check_webkit_relocation'), \
                    patch.object(verify, 'check_hdr_probe', return_value={}), \
                    patch.object(verify, 'verify_packaged_onnx', return_value={'files': {ONNX_FIXTURE: 'fixture'}}), \
                    patch.object(verify, 'check_appimage_runtime', return_value={}):
                verify.artifacts(work, kind)
            return json.loads((work / ('artifacts/' + kind + '-audit.json')).read_text())

    def test_both_native_formats_require_an_executable_torrserver(self):
        for kind in ('deb', 'appimage'):
            for change, message in [(lambda image: (image / verify.TORRSERVER).unlink(), 'Missing/empty required artifact'),
                                    (lambda image: (image / verify.TORRSERVER).chmod(0o644), 'Non-executable')]:
                with self.subTest(kind=kind, message=message), self.assertRaisesRegex(ValueError, message):
                    self.audit(kind, mutate=change)

    def test_both_native_format_verifiers_check_input_jars_and_executable_bytes(self):
        for kind in ('deb', 'appimage'):
            with self.subTest(kind=kind):
                report = self.audit(kind)
                self.assertEqual('BLOCKED', report['artwork']['redistribution_assessment'])
                self.assertEqual(4, report['native_payloads']['anime_notice_files'])
                self.assertEqual('PASS', report['smoke']['status'])
                self.assertEqual(['ANON_KEY', 'URL'], report['backend'])

    def test_both_native_format_verifiers_require_the_bundled_anime_dataset_in_lib_nuvio(self):
        for kind in ('deb', 'appimage'):
            with self.subTest(kind=kind):
                report = self.audit(kind)
                self.assertIn('anime-list-mini.json', report['artwork']['resources'])
                self.assertGreaterEqual(report['native_payloads']['embedded_verbatim'], 2)  # dataset + ONNX fixture

    def test_reviewed_payload_missing_from_the_image_fails(self):
        with self.assertRaisesRegex(ValueError, 'not embedded in the native image'):
            self.audit('deb', embed_all=False)

    def test_deb_payload_must_be_the_image_the_smoke_gate_launched(self):
        with self.assertRaisesRegex(ValueError, 'different package payload'):
            self.audit('deb', mutate=lambda image: (image / 'share/added-after-smoke').write_text('x'))
        with self.assertRaisesRegex(ValueError, 'anime-mapping notice'):
            self.audit('appimage', mutate=lambda image: (
                image / native_evidence.ANIME_NOTICES / 'NOTICE.txt').write_text('changed'))


if __name__ == '__main__':
    unittest.main()
