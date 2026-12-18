import importlib.util
import json
import os
import tempfile
import unittest
import wave
from pathlib import Path
from unittest.mock import Mock, patch

from mutagen import File
from mutagen.id3 import APIC, TDRC, TXXX

from core.cover_tags import pictures

ANDROID = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location('mobile_tags', ANDROID / 'app/src/main/python/mobile_tags.py')
mobile = importlib.util.module_from_spec(spec)
spec.loader.exec_module(mobile)


class MobileTags(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.audio = self.root / 'Исполнитель - Трек.wav'
        self.image = self.root / 'picture.jpg'
        self.image.write_bytes(b'new artwork')  # Bitmap validation happens in Documents before this bridge.
        with wave.open(str(self.audio), 'wb') as track:
            track.setparams((1, 2, 8000, 0, 'NONE', 'not compressed'))
            track.writeframes(b'\x00\x00' * 400)
        tagged = File(self.audio)
        tagged.add_tags()
        tagged.tags.add(TXXX(encoding=3, desc='Custom', text=['should survive']))
        tagged.tags.add(TDRC(encoding=3, text=['2018-01-25']))
        tagged.tags.add(APIC(encoding=3, mime='image/jpeg', type=4, desc='Back', data=b'back cover'))
        tagged.save()
        self.original = self.audio.read_bytes()
        self.modified = 1_698_000_000_123_456_700
        os.utime(self.audio, ns=(self.modified, self.modified))
        self.modified = self.audio.stat().st_mtime_ns

    def test_cleanup_uses_desktop_title_rules(self):
        values = {
            'title': 'robert - SampliFire remix',
            'artist': 'TYNAN &amp; SampliFire',
            'album': 'Never Say Die vol. 2',
            'date': '2026',
        }
        result = json.loads(mobile.cleanup(json.dumps(values)))
        self.assertEqual(result['title'], 'robert (SampliFire Remix)')
        self.assertEqual(result['artist'], 'TYNAN & SampliFire')
        self.assertEqual(result['album'], 'Never Say Die, Volume 2')
        self.assertEqual(result['date'], '2026')
        self.assertEqual(json.loads(mobile.cleanup('{"title":"robert"}'))['title'], 'robert')

    def test_rename_suggestion_preserves_extension_and_filename_rules(self):
        tags = json.dumps({'artist': 'TYNAN & SampliFire', 'title': 'robert: VIP?'})
        self.assertEqual(mobile.rename_suggestion('old.MP3', tags), 'TYNAN & SampliFire - robert：VIP？.MP3')
        self.assertEqual(mobile.check_filename('old.MP3', 'new.MP3'), 'new.MP3')
        with self.assertRaises(ValueError):
            mobile.check_filename('old.mp3', '../new.mp3')
        with self.assertRaises(ValueError):
            mobile.check_filename('old.mp3', 'new.flac')
        with self.assertRaises(ValueError):
            mobile.rename_suggestion('old.mp3', '{"title":"robert"}')
        long_name = mobile.rename_suggestion('old.mp3', json.dumps({'artist': 'Я' * 180, 'title': 'Трек'}))
        self.assertLessEqual(len(long_name.encode('utf-8')), 255)
        self.assertTrue(long_name.endswith('.mp3'))

    def edit(self, descriptor, signature, updates, artwork=False, output=-1, local_access=None):
        return mobile.edit(descriptor, self.audio.name, signature, json.dumps(updates),
                           str(self.image) if artwork else '', 'image/jpeg', 64, 64,
                           self.root, self.root, 'test-uri', output, write_descriptor=output,
                           local_access=local_access)

    def test_preserves_custom_id3_and_back_cover(self):
        self.assertTrue(mobile.edit_copy(self.audio, {'artist': 'Исполнитель', 'title': '語'},
                                        self.image, 'image/jpeg', 64, 64))
        result = File(self.audio)
        self.assertEqual(result.tags['TXXX:Custom'].text, ['should survive'])
        self.assertEqual(pictures(result), [self.image.read_bytes(), b'back cover'])
        with self.audio.open('rb') as audio:
            tags = json.loads(mobile.inspect(audio.fileno(), self.audio.name))
        self.assertEqual(tags['tags']['title'], '語')
        self.assertEqual(tags['tags']['date'], '2018-01-25')
        self.assertTrue(tags['cover'])

    def test_cover_preview_is_reused_only_for_identical_embedded_bytes(self):
        preview = self.root / 'preview.image'
        with self.audio.open('rb') as audio:
            first = json.loads(mobile.inspect(audio.fileno(), self.audio.name, str(preview)))
        self.assertEqual(preview.read_bytes(), b'back cover')
        self.assertTrue(first['cover_digest'])
        preview.unlink()

        with self.audio.open('rb') as audio:
            same = json.loads(mobile.inspect(audio.fileno(), self.audio.name, str(preview), first['cover_digest']))
        self.assertEqual(same['cover_digest'], first['cover_digest'])
        self.assertFalse(preview.exists())

        mobile.edit_copy(self.audio, {}, self.image, 'image/jpeg', 64, 64)
        with self.audio.open('rb') as audio:
            changed = json.loads(mobile.inspect(audio.fileno(), self.audio.name, str(preview), first['cover_digest']))
        self.assertNotEqual(changed['cover_digest'], first['cover_digest'])
        self.assertEqual(preview.read_bytes(), self.image.read_bytes())

    def test_stale_signature_leaves_original_untouched(self):
        with self.audio.open('r+b') as audio:
            with self.assertRaisesRegex(ValueError, 'Файл изменился'):
                self.edit(audio.fileno(), 'stale', {'title': 'updated'})
        self.assertEqual(self.audio.read_bytes(), self.original)
        self.assertFalse(mobile.backup_path(self.root, 'test-uri').exists())

    def test_no_changes_leaves_no_backup(self):
        with self.audio.open('r+b') as audio:
            descriptor = audio.fileno()
            self.assertEqual(self.edit(descriptor, mobile.describe(descriptor), {'title': ''}), 'UNCHANGED')
        self.assertEqual(self.audio.read_bytes(), self.original)
        self.assertFalse(mobile.backup_path(self.root, 'test-uri').exists())

    def test_tag_save_reads_document_once_and_keeps_exact_backup(self):
        with (patch.object(mobile, 'copy_original', wraps=mobile.copy_original) as copied,
              patch.object(mobile, 'restore_times', side_effect=lambda _, times: os.utime(self.audio, ns=times)),
              self.audio.open('r+b') as audio):
            descriptor = audio.fileno()
            self.assertEqual(self.edit(descriptor, mobile.describe(descriptor), {'title': 'changed'}), 'UPDATED')
        copied.assert_called_once()
        self.assertEqual(mobile.backup_path(self.root, 'test-uri').read_bytes(), self.original)
        self.assertEqual(self.audio.stat().st_mtime_ns, self.modified)
        self.assertEqual(File(self.audio).tags['TIT2'].text, ['changed'])

    def test_different_write_descriptor_requires_same_contents(self):
        other = self.root / 'other.wav'
        other.write_bytes(self.original[:-1] + b'\x01')
        with self.audio.open('rb') as reader, other.open('r+b') as writer:
            with self.assertRaisesRegex(ValueError, 'другую версию файла'):
                mobile.edit(reader.fileno(), self.audio.name, mobile.describe(reader.fileno()),
                            '{"title":"changed"}', '', '', 0, 0, self.root, self.root, 'test-uri',
                            write_descriptor=writer.fileno())
        self.assertEqual(self.audio.read_bytes(), self.original)
        self.assertFalse(mobile.backup_path(self.root, 'test-uri').exists())

    def test_refuses_tag_and_artwork_edits_when_time_cannot_be_preserved(self):
        with (patch.object(mobile, 'can_restore_times', return_value=False),
              patch.object(mobile, 'write_contents') as write, self.audio.open('r+b') as audio):
            descriptor = audio.fileno()
            self.assertEqual(self.edit(descriptor, mobile.describe(descriptor), {'title': 'changed'}), 'DATE_BLOCKED')
            self.assertEqual(self.edit(descriptor, mobile.describe(descriptor), {}, artwork=True), 'DATE_BLOCKED')
            write.assert_not_called()
        self.assertEqual(self.audio.read_bytes(), self.original)
        self.assertEqual(self.audio.stat().st_mtime_ns, self.modified)
        self.assertFalse(mobile.backup_path(self.root, 'test-uri').exists())

    def test_requests_access_only_for_a_local_document_without_a_grant(self):
        access = Mock()
        access.canRequestAccess.return_value = True
        with (patch.object(mobile, 'timestamp_setter', return_value=None),
              patch.object(mobile, 'shared_document_path', return_value='/storage/Music/track.wav') as path,
              patch.object(mobile, 'write_contents') as write, self.audio.open('r+b') as audio):
            descriptor = audio.fileno()
            snapshot = mobile.describe(descriptor)
            self.assertEqual(self.edit(descriptor, snapshot, {'title': 'changed'}, local_access=access),
                             'ACCESS_REQUIRED')
            path.side_effect = OSError('There is no local file')
            self.assertEqual(self.edit(descriptor, snapshot, {'title': 'changed'}, local_access=access),
                             'DATE_BLOCKED')
            access.canRequestAccess.return_value = False
            path.side_effect = AssertionError('The grant is already available')
            self.assertEqual(self.edit(descriptor, snapshot, {'title': 'changed'}, local_access=access),
                             'DATE_BLOCKED')
            write.assert_not_called()
        self.assertEqual(self.audio.read_bytes(), self.original)
        self.assertEqual(self.audio.stat().st_mtime_ns, self.modified)

    def test_local_timestamp_is_used_after_descriptor_refuses_it(self):
        access = Mock()
        access.grantEquivalentAccess.return_value = True

        def set_local_date(reader, writer, path, times):
            if not access.grantEquivalentAccess.called:
                raise PermissionError('The equivalent MediaStore URI has not been granted')
            self.assertEqual(path, str(self.audio))
            os.utime(path, ns=times)

        with (patch.object(mobile, 'restore_times', side_effect=PermissionError),
              patch.object(mobile, 'local_document_path', return_value=str(self.audio)),
              patch.object(mobile, 'restore_local_mtime', side_effect=set_local_date) as local,
              self.audio.open('r+b') as audio):
            descriptor = audio.fileno()
            self.assertEqual(self.edit(descriptor, mobile.describe(descriptor), {'title': 'changed'},
                                       local_access=access), 'UPDATED')
            access.grantEquivalentAccess.assert_called_once()
            self.assertEqual(local.call_count, 3)
            self.assertEqual(self.audio.stat().st_mtime_ns, self.modified)
            self.assertEqual(File(self.audio).tags['TIT2'].text, ['changed'])
            self.assertEqual(mobile.restore(descriptor, self.audio.name, mobile.describe(descriptor),
                                            self.root, self.root, 'test-uri', local_access=access), 'UPDATED')
        self.assertEqual(self.audio.read_bytes(), self.original)
        self.assertEqual(self.audio.stat().st_mtime_ns, self.modified)

    def test_timestamp_path_must_identify_the_open_document(self):
        other = self.root / 'other.wav'
        other.write_bytes(self.original)
        other_stat = other.stat()
        with self.audio.open('rb') as audio:
            descriptor = audio.fileno()
            with (patch.object(mobile.os, 'readlink', return_value='/storage/Music/other.wav'),
                  patch.object(mobile.os, 'stat', return_value=other_stat),
                  self.assertRaisesRegex(OSError, 'Путь больше не указывает')):
                mobile.local_document_path(descriptor, descriptor)

    def test_timestamp_path_can_match_writer_when_reader_uses_fuse(self):
        other = self.root / 'reader.wav'
        other.write_bytes(self.original)
        writer_stat = self.audio.stat()
        document_path = '/storage/Music/track.wav'
        with other.open('rb') as reader, self.audio.open('r+b') as writer:
            with (patch.object(mobile.os, 'readlink', return_value=document_path),
                  patch.object(mobile.os, 'stat', return_value=writer_stat)):
                self.assertEqual(mobile.local_document_path(reader.fileno(), writer.fileno()), document_path)

    def test_export_is_empty_when_original_time_cannot_be_preserved(self):
        copy = self.root / 'copy.wav'
        with (patch.object(mobile, 'can_restore_times', return_value=False),
              self.audio.open('rb') as audio, copy.open('w+b') as output):
            self.assertEqual(self.edit(audio.fileno(), mobile.describe(audio.fileno()), {'title': 'changed'},
                                       output=output.fileno()), 'DATE_BLOCKED')
        self.assertEqual(copy.stat().st_size, 0)
        self.assertEqual(self.audio.read_bytes(), self.original)
        self.assertEqual(self.audio.stat().st_mtime_ns, self.modified)

    def test_reorder_changes_only_filesystem_time(self):
        target = self.modified + 60_000_000_000
        with (self.audio.open('rb') as reader, self.audio.open('r+b') as writer,
              patch.object(mobile, 'restore_times', side_effect=lambda _, times: os.utime(self.audio, ns=times))):
            descriptor = reader.fileno()
            self.assertEqual(mobile.order_timestamp(descriptor, writer.fileno(), mobile.describe(descriptor),
                                                   target, None), 'UPDATED')
        self.assertEqual(self.audio.stat().st_mtime_ns, target)
        self.assertEqual(self.audio.read_bytes(), self.original)

    def test_reorder_restores_original_time_after_timestamp_write_fails(self):
        target = self.modified + 60_000_000_000

        def partial_write(_, times):
            os.utime(self.audio, ns=times)
            if times[1] == target:
                raise OSError('simulated verification failure')

        with (self.audio.open('r+b') as audio, patch.object(mobile, 'restore_times', side_effect=partial_write),
              self.assertRaisesRegex(OSError, 'simulated verification failure')):
            descriptor = audio.fileno()
            mobile.order_timestamp(descriptor, descriptor, mobile.describe(descriptor), target, None)
        self.assertEqual(self.audio.stat().st_mtime_ns, self.modified)
        self.assertEqual(self.audio.read_bytes(), self.original)

    def test_export_preserves_original_time(self):
        copy = self.root / 'copy.wav'
        with (patch.object(mobile, 'restore_times', side_effect=lambda _, times: os.utime(copy, ns=times)),
              self.audio.open('rb') as audio, copy.open('w+b') as output):
            self.assertEqual(self.edit(audio.fileno(), mobile.describe(audio.fileno()), {'title': 'changed'},
                                       output=output.fileno()), 'COPIED')
        self.assertEqual(File(copy).tags['TIT2'].text, ['changed'])
        self.assertEqual(copy.stat().st_mtime_ns, self.modified)
        self.assertEqual(self.audio.read_bytes(), self.original)
        self.assertEqual(self.audio.stat().st_mtime_ns, self.modified)

    def test_export_discards_audio_if_time_is_rejected_after_writing(self):
        copy = self.root / 'copy.wav'

        def restore_empty_copy_time(_, times):
            if copy.stat().st_size:
                raise PermissionError('The provider now rejects setting the time')
            os.utime(copy, ns=times)

        with (patch.object(mobile, 'restore_times', side_effect=restore_empty_copy_time),
              self.audio.open('rb') as audio, copy.open('w+b') as output,
              self.assertRaisesRegex(OSError, 'Запись отменена')):
            self.edit(audio.fileno(), mobile.describe(audio.fileno()), {'title': 'changed'}, output=output.fileno())
        self.assertEqual(copy.stat().st_size, 0)
        self.assertEqual(self.audio.read_bytes(), self.original)
        self.assertEqual(self.audio.stat().st_mtime_ns, self.modified)

    def test_restore_keeps_current_file_time_and_refuses_to_change_it(self):
        backup = mobile.backup_path(self.root, 'test-uri')
        backup.write_bytes(self.original)
        os.utime(backup, ns=(self.modified, self.modified))
        mobile.edit_copy(self.audio, {'title': 'before restore'}, '', '', 0, 0)
        edited = self.audio.read_bytes()
        new_time = self.modified + 45_000_000_000
        os.utime(self.audio, ns=(new_time, new_time))
        with self.audio.open('r+b') as audio:
            descriptor = audio.fileno()
            with patch.object(mobile, 'can_restore_times', return_value=False):
                self.assertEqual(mobile.restore(descriptor, self.audio.name, mobile.describe(descriptor),
                                                self.root, self.root, 'test-uri'), 'DATE_BLOCKED')
            self.assertEqual(self.audio.read_bytes(), edited)
            self.assertEqual(self.audio.stat().st_mtime_ns, new_time)
            with patch.object(mobile, 'restore_times', side_effect=lambda _, times: os.utime(self.audio, ns=times)):
                self.assertEqual(mobile.restore(descriptor, self.audio.name, mobile.describe(descriptor),
                                                self.root, self.root, 'test-uri'), 'UPDATED')
        self.assertEqual(self.audio.read_bytes(), self.original)
        self.assertEqual(self.audio.stat().st_mtime_ns, new_time)

    @unittest.skipUnless(os.utime in os.supports_fd, 'descriptor timestamps require Unix')
    def test_commit_and_restore_preserve_mtime(self):
        with self.audio.open('r+b') as audio:
            descriptor = audio.fileno()
            self.assertEqual(self.edit(descriptor, mobile.describe(descriptor), {'title': 'changed'}, True), 'UPDATED')
            self.assertEqual(self.audio.stat().st_mtime_ns, self.modified)
            self.assertNotEqual(self.audio.read_bytes(), self.original)
            self.assertEqual(mobile.backup_path(self.root, 'test-uri').read_bytes(), self.original)
            mobile.restore(descriptor, self.audio.name, mobile.describe(descriptor), self.root, self.root, 'test-uri')
        self.assertEqual(self.audio.read_bytes(), self.original)
        self.assertEqual(self.audio.stat().st_mtime_ns, self.modified)

    @unittest.skipUnless(os.utime in os.supports_fd, 'descriptor timestamps require Unix')
    def test_commit_failure_restores_original(self):
        write = mobile.write_contents
        failed = False

        def failing_write(descriptor, staged):
            nonlocal failed
            write(descriptor, staged)
            if not failed:
                failed = True
                raise OSError('simulated failure after writing bytes')

        with patch.object(mobile, 'write_contents', failing_write), self.audio.open('r+b') as audio:
            descriptor = audio.fileno()
            with self.assertRaisesRegex(OSError, 'Данные и время изменения восстановлены'):
                self.edit(descriptor, mobile.describe(descriptor), {'title': 'changed'})
        self.assertEqual(self.audio.read_bytes(), self.original)
        self.assertEqual(self.audio.stat().st_mtime_ns, self.modified)


if __name__ == '__main__':
    unittest.main()
