import unittest
from types import SimpleNamespace

from mutagen.id3 import ID3, TPUB, TXXX
from core.extra_tags import edition_ids, imprint_conflict
from core.tag_access import write_value, read_value
from ui.editor import FIELDS, compatible_values


class LabelTests(unittest.TestCase):
    def test_publisher_is_not_imprint(self):
        audio = SimpleNamespace(tags=ID3())
        audio.tags.add(TPUB(encoding=3, text=['Publisher']))
        self.assertEqual('', read_value(audio, 'label'))
        for value in ('Label', ''):
            write_value(audio, 'label', value)
            self.assertEqual(value, read_value(audio, 'label'))
            self.assertEqual('Publisher', str(audio.tags['TPUB']))

    def test_multiple(self):
        audio = SimpleNamespace(tags=ID3())
        audio.tags.add(TXXX(encoding=3, desc='LABEL', text=['One','Two']))
        with self.assertRaises(ValueError):
            write_value(audio, 'label', 'Three')

    def test_edition_conflict(self):
        ids = edition_ids({'TXXX:MusicBrainz Album Id':['a'], 'BARCODE':['0123456789012'],
                           '----:com.apple.iTunes:CATALOGNUMBER':[b'NSDBL036BP']})
        self.assertFalse(imprint_conflict(ids, 'A','123456789012','nsdbl036bp'))
        self.assertTrue(imprint_conflict(ids, 'b','',''))
        self.assertTrue(imprint_conflict(ids, '', '', 'Black Friday'))
        self.assertTrue(imprint_conflict(ids, '', '987654321098', ''))

    def test_old_draft(self):
        draft = dict.fromkeys(set(FIELDS)-{'label'}, '')
        self.assertEqual('Keep',compatible_values(draft,{'label':'Keep'})['label'])
