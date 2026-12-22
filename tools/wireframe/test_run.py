"""Offline tests for the shared native gallery checker."""
import io
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

import run


class GalleryTests(unittest.TestCase):
    def evaluate(self, images, *, gallery=True, known=False, update=False):
        check = run.Check()
        args = SimpleNamespace(floor_ssim=.5, floor_edges=.3, floor_color=.6,
                               tolerance=.03, max_change=.002, update_baseline=update)
        cps = [{'name': 'screen', 'shows': [], 'hides': []}]
        baseline = {'checkpoints': {'screen': {}}} if known else {}
        with redirect_stdout(io.StringIO()):
            run.evaluate_visual(check, {'checkpoints': images}, baseline, {'gallery': gallery}, cps, args)
        return check.failures

    def test_only_legacy_clips_can_omit_native_pictures(self):
        images = {'screen': {'fidelity': None}}
        self.assertEqual([], self.evaluate(images, gallery=False))
        self.assertIn('no app picture', str(self.evaluate(images)))
        self.assertIn('no app picture', str(self.evaluate(images, update=True)))

    def test_every_selected_checkpoint_needs_a_rendering(self):
        self.assertIn('screen', str(self.evaluate({})))

    def test_known_checkpoint_needs_its_baseline_png(self):
        images = {'screen': {'fidelity': {'ssim': 1, 'edges': 1, 'color': 1}}}
        self.assertEqual([], self.evaluate(images))
        self.assertIn('no baseline rendering', str(self.evaluate(images, known=True)))
        self.assertEqual([], self.evaluate(images, known=True, update=True))

    def test_updating_the_reference_still_checks_fidelity(self):
        screen = {'fidelity': {'ssim': 1, 'edges': 1, 'color': 1}, 'golden': {'changed': .5}}
        self.assertIn('pixels changed', str(self.evaluate({'screen': screen}, known=True)))
        self.assertEqual([], self.evaluate({'screen': screen}, known=True, update=True))
        screen['fidelity']['color'] = .25
        self.assertIn('below the floor', str(self.evaluate({'screen': screen}, known=True, update=True)))

    def test_reusing_output_does_not_mix_a_gallery_with_a_clip(self):
        with tempfile.TemporaryDirectory() as tmp:
            gallery, clip, out = [Path(tmp, name) for name in ('gallery', 'clip', 'results')]
            for path in (gallery, clip, out):
                path.mkdir()
                (path / 'events.json').write_text('[]')
            (gallery / 'run.json').write_text('{"checkpoints": []}')
            (clip / 'checkpoints.json').write_text('{"screen": 42}')
            for source in (gallery, clip, gallery):
                args = SimpleNamespace(dir=str(source), boxes_from_tree=False)
                run.fetch(args, str(out))
                result = run.load_run(args, str(source), str(out), [])
                self.assertEqual(source == gallery, result['gallery'])
                self.assertEqual(source == clip, (out / 'checkpoints.json').exists())

    def test_replay_does_not_remove_the_source_or_other_files_under_app(self):
        with tempfile.TemporaryDirectory() as tmp:
            source = Path(tmp, 'app')
            source.mkdir()
            (source / 'events.json').write_text('[]')
            (source / 'checkpoints.json').write_text('{"screen": 42}')
            (source / 'unrelated.png').write_bytes(b'keep')
            args = SimpleNamespace(dir=str(source), boxes_from_tree=False)
            run.fetch(args, tmp)
            self.assertTrue((source / 'events.json').exists())
            self.assertTrue((source / 'checkpoints.json').exists())
            self.assertEqual(b'keep', (source / 'unrelated.png').read_bytes())

    def test_a_download_uses_a_private_directory(self):
        with tempfile.TemporaryDirectory() as tmp:
            saved = Path(tmp, 'download/notes')
            saved.parent.mkdir()
            saved.write_bytes(b'keep')
            args = ['run.py', '--out', tmp, '--gh-run', '123', '--no-visual']
            with patch('sys.argv', args), patch.object(run.subprocess, 'run', side_effect=OSError('aborted')):
                with self.assertRaisesRegex(OSError, 'aborted'):
                    run.main()
            self.assertTrue(saved.exists())

    def test_existing_picture_cannot_stand_in_for_missing_evidence(self):
        with tempfile.TemporaryDirectory() as tmp:
            out, source = Path(tmp, 'out'), Path(tmp, 'clip')
            (out / 'app').mkdir(parents=True)
            source.mkdir()
            picture = out / 'app/screen.png'
            picture.write_bytes(b'old')
            cp = {'name': 'screen'}
            run.copy_pictures(str(source), str(out), [cp])
            self.assertTrue(picture.exists())
            self.assertFalse(cp['appPicture'])
            (source / 'views').mkdir()
            (source / 'views/screen.png').write_bytes(b'current')
            run.copy_pictures(str(source), str(out), [cp])
            self.assertTrue(cp['appPicture'])
            self.assertEqual(picture.read_bytes(), b'current')

    def test_cannot_overwrite_a_baseline_without_rendering(self):
        with tempfile.TemporaryDirectory() as tmp:
            (Path(tmp) / 'events.json').write_text('[]')
            (Path(tmp) / 'checkpoints.json').write_text('{"screen": 42}')
            argv = ['run.py', '--dir', tmp, '--out', tmp, '--baseline', tmp, '--no-visual', '--update-baseline']
            with patch('sys.argv', argv), redirect_stderr(io.StringIO()), redirect_stdout(io.StringIO()):
                with self.assertRaises(SystemExit) as error:
                    run.main()
            self.assertEqual([], list(Path(tmp).glob('*/baseline.json')))
            self.assertEqual(2, error.exception.code)
