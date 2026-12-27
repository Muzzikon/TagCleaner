import hashlib
import io
import os
import shutil
import subprocess
import tempfile
import unittest
import wave
from pathlib import Path
from unittest.mock import Mock, patch

from mutagen import File
from mutagen.id3 import APIC, TCON, TDRC, TIT2, TPE1, TPE4, TXXX
from PIL import Image

from core import cache_utils, scanner
from core.audio_compare import compare_fingerprints, flag_duplicate_identities
from core.cover_tags import pictures
from core.covers import CoverSession, image_info, pixel_digest, queued_image
from core.file_renamer import build_rename_operation, execute_rename, refresh_after_rename
from core.library_cache import LibraryCache
from core.tag_access import read_value, write_value
from core.tag_writer import apply_operations_to_file
from core.track_diagnostics import add_track_diagnostics, apply_identity_write_guard


def jpeg(color):
    output = io.BytesIO()
    with Image.new('RGB', (110, 96), color) as image:
        image.save(output, 'JPEG')
    return output.getvalue()


class DesktopFiles(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        redirect = patch.object(cache_utils, 'ROOT_DIR', self.root)
        redirect.start()
        self.addCleanup(redirect.stop)
        self.path = self.root / 'Original.wav'
        with wave.open(str(self.path), 'wb') as audio:
            audio.setparams((1, 2, 8000, 0, 'NONE', 'not compressed'))
            audio.writeframes(b'\x00\x00' * 8000)
        audio = File(self.path)
        audio.add_tags()
        audio.tags.add(TPE1(encoding=3, text=['Artist']))
        audio.tags.add(TIT2(encoding=3, text=['Track']))
        audio.tags.add(TDRC(encoding=3, text=['2018-01-25']))
        audio.tags.add(TPE4(encoding=3, text=['One', 'Two']))
        audio.tags.add(TXXX(encoding=3, desc='Custom', text=['keep']))
        self.cover = jpeg('#dc4420')
        audio.tags.add(APIC(encoding=3, mime='image/jpeg', type=3, desc='Front', data=self.cover))
        audio.save()
        os.utime(self.path, ns=(1698000000123456700, 1698000000123456700))
        self.modified = self.path.stat().st_mtime_ns

    def test_scanner_and_first_cover_read_share_one_audio_parse(self):
        with patch.object(scanner, 'File', wraps=File) as opened:
            data = scanner.scan_file(self.path)
        opened.assert_called_once()
        self.assertEqual(data['date'], '2018-01-25')
        self.assertEqual(data['remixer'], 'One; Two')
        self.assertEqual(data['raw_tags']['TXXX:Custom'], ['keep'])
        covers = CoverSession(self.root)
        cache = LibraryCache(self.root / 'library.sqlite3')
        with patch('core.covers.File', wraps=File) as opened:
            records = cache.load([self.path], cover_session=covers)
        opened.assert_not_called()
        self.assertEqual(records[0]['_ui_cover']['width'], 110)
        self.assertEqual(records[0]['analysis_file_signature'], cache_utils.file_signature(self.path))

    @unittest.skipUnless(shutil.which('ffmpeg'), 'FFmpeg needed for container fixtures')
    def test_mp3_and_mp4_easy_tag_mapping_matches_prior_behavior(self):
        for suffix, codec in (('.mp3', 'libmp3lame'), ('.m4a', 'aac')):
            with self.subTest(suffix=suffix):
                path = self.root / ('sample' + suffix)
                subprocess.run(['ffmpeg','-v','error','-y','-i',str(self.path),'-vn','-c:a',codec,str(path)], check=True)
                easy = File(path, easy=True)
                if easy.tags is None:
                    easy.add_tags()
                for field, value in {'artist':'Artist', 'title':'Track', 'date':'2018-01-25',
                                     'tracknumber':'2/7', 'discnumber':'1/2', 'remixer':'Artist Two', 'genre':'Rock'}.items():
                    write_value(easy, field, value)
                easy.save()
                if suffix == '.mp3':
                    raw = File(path)
                    raw.tags.add(TCON(encoding=3, text=['(17)']))
                    raw.save()
                expected = File(path, easy=True)
                with patch.object(scanner, 'File', wraps=File) as opened:
                    scanned = scanner.scan_file(path)
                opened.assert_called_once()
                for field in ('artist','title','date','tracknumber','discnumber','genre','remixer'):
                    self.assertEqual(scanned[field], read_value(expected, field), field)

    def test_cover_metadata_lazy_digest_preserves_full_pixel_verification(self):
        from core import covers
        covers._analysis_cache.clear()
        fast = image_info(self.cover, with_pixel_digest=False)
        key = hashlib.sha256(self.cover).hexdigest()
        self.assertIsNone(covers._analysis_cache[key][1])
        with Image.open(io.BytesIO(self.cover)) as image, image.convert('RGBA') as rgba:
            expected = hashlib.sha256(str(rgba.size).encode() + rgba.tobytes()).hexdigest()
        self.assertEqual(pixel_digest(self.cover), expected)
        self.assertEqual(image_info(self.cover), fast)

    def test_verified_rename_retains_queued_original_and_history(self):
        session = CoverSession(self.root)
        data = scanner.scan_file(self.path)
        session.attach(data)
        session.mark(data, 'confirmed')
        blob = jpeg('#135fcf')
        candidate = session.import_image(data, blob)
        session.set_queued(data, candidate['choice_key'])
        original_signature = data['analysis_file_signature']
        original = self.path.read_bytes()
        operation = build_rename_operation(data, 'Renamed.wav')
        result = execute_rename(operation, self.root / 'backups')
        self.assertTrue(result['success'], result)
        refresh_after_rename(data, result, None, None)
        session.retarget_after_rename(data, original_signature, verified=True)
        new_path = Path(data['path'])
        self.assertFalse(self.path.exists())
        self.assertEqual(new_path.read_bytes(), original)
        self.assertEqual(new_path.stat().st_mtime_ns, self.modified)
        self.assertEqual(Path(result['backup']).read_bytes(), original)
        reopened = CoverSession(self.root)
        state = reopened.attach(data)
        self.assertFalse(state['queued']['stale'])
        self.assertEqual(queued_image(self.root, new_path), blob)
        self.assertNotIn(original_signature['path'], reopened.queue)
        self.assertIn(data['analysis_file_signature']['path'], reopened.history)
        reopened.write_queued(data, self.root / 'second-backup')
        self.assertEqual(pictures(File(new_path))[0], blob)
        self.assertEqual(new_path.stat().st_mtime_ns, self.modified)

    def test_edition_write_preserves_cover_and_timestamp(self):
        from ui.editor import release_values
        data = scanner.scan_file(self.path)
        values = release_values(data, dict(track_number=4, track_total=10, disc_number=2, disc_total=2))
        ops = [dict(path=str(self.path), field=k, current=data.get(k) or '', proposed=values[k],
                    expected_file_signature=data['analysis_file_signature']) for k in ('tracknumber','discnumber')]
        result = apply_operations_to_file(self.path, ops, self.root / 'backups', dry_run=False)
        self.assertTrue(result['success'], result)
        self.assertEqual(self.path.stat().st_mtime_ns, self.modified)
        self.assertEqual(pictures(File(self.path)), [self.cover])
        saved = scanner.scan_file(self.path)
        self.assertEqual((saved['tracknumber'], saved['discnumber']), ('4/10', '2/2'))

    def test_tag_write_preserves_cover_custom_tags_and_timestamp(self):
        data = scanner.scan_file(self.path)
        before = self.path.read_bytes()
        operation = {'path':str(self.path), 'field':'title', 'current':'Track', 'proposed':'New Track',
                     'expected_file_signature':data['analysis_file_signature']}
        result = apply_operations_to_file(self.path, [operation], self.root / 'backups', dry_run=False)
        self.assertTrue(result['success'], result)
        self.assertEqual(self.path.stat().st_mtime_ns, self.modified)
        self.assertEqual(Path(result['backup']).read_bytes(), before)
        audio = File(self.path)
        self.assertEqual(pictures(audio), [self.cover])
        self.assertEqual(audio.tags['TXXX:Custom'].text, ['keep'])
        self.assertEqual(read_value(audio, 'title'), 'New Track')

    def test_failed_tag_verification_restores_complete_original(self):
        data = scanner.scan_file(self.path)
        original = self.path.read_bytes()
        operation = {'path':str(self.path), 'field':'title','current':'Track','proposed':'New Track',
                     'expected_file_signature':data['analysis_file_signature']}
        calls = 0
        def faulty_verification(*args, **kwargs):
            nonlocal calls
            audio = File(*args, **kwargs)
            calls += 1
            if calls == 2:
                write_value(audio, 'title', 'Incorrect verification')
            return audio
        with patch('core.tag_writer.File', side_effect=faulty_verification):
            result = apply_operations_to_file(self.path, [operation], self.root/'backups', dry_run=False)
        self.assertFalse(result['success'])
        self.assertTrue(result['rolled_back'], result)
        self.assertEqual(self.path.read_bytes(), original)
        self.assertEqual(self.path.stat().st_mtime_ns, self.modified)


class AudioIdentity(unittest.TestCase):
    def test_raw_chromaprint_alignment_and_unrelated_recording(self):
        import random
        rng = random.Random(21)
        first = [rng.getrandbits(32) for _ in range(130)]
        shifted = [0, 1, 2] + [value ^ 1 for value in first]
        other = [rng.getrandbits(32) for _ in first]
        self.assertGreater(compare_fingerprints(first, shifted)['similarity'], .95)
        self.assertLess(compare_fingerprints(first, other)['similarity'], .65)
        self.assertIsNone(compare_fingerprints([0] * 100, [0] * 100))

    def test_same_fingerprint_different_remix_becomes_review(self):
        def result(title, file):
            return {'title':title, 'artist':'Ray Volpe', 'file':file, 'duration':225,
                    'analysis_file_signature':{'path':file}, 'fingerprint':'test-fingerprint-'*10,
                    'change_plan':{'identity':'SAFE','date':{'status':'SAFE','current':'2021','proposed':'2020'}}}
        tracks = [result('Wet Napkin (Algo Remix)', 'a.mp3'),result('Wet Napkin (Chime & Ace Aura Remix)', 'b.mp3')]
        flag_duplicate_identities(tracks)
        for track in tracks:
            self.assertEqual(track['change_plan']['identity'], 'REVIEW')
            self.assertEqual(track['change_plan']['date']['status'], 'REVIEW')
            self.assertIn('DUPLICATE_AUDIO_IDENTITY', [item['code'] for item in track['track_diagnostics']])

    def test_conflicting_shazam_result_blocks_safe_release_plan(self):
        data = {'file':'Ray Volpe - Wet Napkin (Algo Remix).mp3','path':'not-read.mp3','duration':225,
                'artist':'Ray Volpe','title':'Wet Napkin (Algo Remix)',
                'change_plan':{'identity':'SAFE','artist':{'current':'Ray Volpe','proposed':'Ray Volpe','status':'KEEP'},
                               'title':{'current':'Wet Napkin (Algo Remix)','proposed':'Wet Napkin (Algo Remix)','status':'KEEP'},
                               'album':{'current':'','proposed':'Wet Napkin Remixes','status':'SAFE'}},
                'shazam_identity':{'status':'PARTIAL','best':{'artist':'thesourwarhead','title':'Electromaniac'},'agreement_count':2}}
        with patch('core.track_diagnostics.incomplete_search_stages', return_value=[]), patch('core.audio_timing.ensure_audio_timing'):
            add_track_diagnostics(data)
        self.assertIn('SHAZAM_IDENTITY_CONFLICT',[item['code'] for item in data['track_diagnostics']])
        apply_identity_write_guard(data)
        self.assertEqual(data['change_plan']['identity'],'REVIEW')
        self.assertEqual(data['change_plan']['album']['status'],'REVIEW')

    def test_explicit_new_shazam_mode_checks_safe_acoustid_match(self):
        import app
        primary = {'status':'FOUND','provider':'acoustid','ranked_candidates':[{'candidate':{'title':'Track'}}]}
        future = Mock()
        future.result.return_value = {'duration':220,'fingerprint':'audio'}
        result = {'status':'PARTIAL','best':{'artist':'Another','title':'Different'}}
        with (patch.object(app,'load_stage_result',return_value=primary),
              patch.object(app,'action_safety',return_value='SAFE'),
              patch.object(app,'_schedule_mb_prefetch_for_match',return_value={}),
              patch.object(app,'_journal_stage'),
              patch.object(app,'_fresh_shazam_requested',return_value=True),
              patch.object(app,'_prefetch_shazam',return_value=result) as shazam):
            answer=app._prefetch_file_network(Path('test.mp3'),{},future,Mock())
        shazam.assert_called_once()
        self.assertEqual(answer['shazam_recheck'],result)


if __name__ == '__main__':
    unittest.main()
