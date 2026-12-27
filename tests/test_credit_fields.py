"""Round-trip artist credits, avoiding a player's single-string interpretation."""
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

from mutagen import File
from core.credit_style import credit_values
from core.filename_rules import suggested_filename
from core.matcher import split_artists
from core.naming import (artist_roles_from_items, canonical_artist_credit, canonical_artist_credit_from_items,
                         extract_remixer_entities, split_credit_entities)
from core.scanner import scan_file
from core.tag_access import read_values
from core.tag_writer import apply_operations_to_file, make_operation
from core.uniformity import multi_fields


class CreditFields(unittest.TestCase):
    def test_group_and_collaborators(self):
        for artist, expected in [('Dodge & Fuski','Dodge & Fuski'),
                                 ('Dodge & Fuski & Virtual Riot','Dodge & Fuski x Virtual Riot'),
                                 ('Dodge & Fuski x Virtual Riot x Example','Dodge & Fuski x Virtual Riot x Example'),
                                 ('Oliverse x Myro','Oliverse & Myro'),
                                 ('A & B & C & D','A, B, C & D'),
                                 ('A vs B','A vs. B'),('Hi, I’m Ghost',"Hi I'm Ghost")]:
            with self.subTest(artist=artist):
                self.assertEqual(canonical_artist_credit(artist),expected)
                self.assertEqual(canonical_artist_credit(expected),expected)
        for group in ('Dodge & Fuski','Camo & Krooked','Earth, Wind & Fire','AC/DC','X Ambassadors'):
            self.assertEqual(split_credit_entities(group),[group])
            self.assertEqual(split_artists(group),[group])
        self.assertEqual(split_credit_entities('Dodge & Fuski x Virtual Riot x Example'),
                         ['Dodge & Fuski','Virtual Riot','Example'])
        self.assertEqual(split_credit_entities('A vs. B'),['A','B'])

    def test_ambiguous_names_need_evidence(self):
        for join in (', ', ' and '):
            original = 'Oliverse'+join+'Myro'
            self.assertEqual(canonical_artist_credit(original),original)
            self.assertEqual(canonical_artist_credit(original,['Oliverse & Myro']),'Oliverse & Myro')

    def test_roles_and_historical_case(self):
        items = [dict(name='Dodge & Fuski',joinphrase=' ft. '),dict(name='oddprophet',joinphrase=', '),
                 dict(name='Myro',joinphrase=' & '),dict(name='Oliverse')]
        roles = artist_roles_from_items(items)
        self.assertEqual(roles['primary'],['Dodge & Fuski'])
        self.assertEqual(roles['featured'],['oddprophet','Myro','Oliverse'])
        self.assertEqual(canonical_artist_credit_from_items(items),'Dodge & Fuski feat. oddprophet, Myro & Oliverse')
        self.assertEqual(canonical_artist_credit_from_items([dict(name='A',joinphrase=' vs. '),dict(name='B')]),'A vs. B')
        self.assertEqual(credit_values('Dodge & Fuski','Song (feat. Fuski)')['artist'],'Dodge & Fuski')
        fields = credit_values('Oliverse ft. Guest','Song (Chime & Ace Aura Remix)')
        self.assertEqual(fields,dict(artist='Oliverse',title='Song (feat. Guest) [Chime & Ace Aura Remix]'))
        self.assertEqual(extract_remixer_entities(fields['title']),['Chime','Ace Aura'])

    def test_filename_uses_boundaries(self):
        self.assertEqual(suggested_filename(dict(path='old.mp3',artist='Dodge & Fuski; Oliverse; Myro',title='Song')),
                         'Dodge & Fuski x Oliverse x Myro - Song.mp3')

    @unittest.skipUnless(shutil.which('ffmpeg'), 'FFmpeg needed to generate silent fixtures')
    def test_multiple_values_and_manual_guard(self):
        with tempfile.TemporaryDirectory() as root:
            for ext in ('mp3','flac','m4a','ogg','opus','wav','aiff'):
                with self.subTest(ext=ext):
                    path=Path(root)/('sample.'+ext)
                    subprocess.run(['ffmpeg','-v','error','-f','lavfi','-i','anullsrc=r=44100:cl=stereo',
                                    '-t','0.3',str(path)],check=True)
                    before=scan_file(path)
                    stamp=path.stat().st_mtime_ns
                    values=dict(artist='Dodge & Fuski; Oliverse; Myro',albumartist='Oliverse; Myro',remixer='Chime; Ace Aura')
                    ops=[dict(path=str(path),field=k,current='',proposed=v,source='user_editor',
                              expected_file_signature=before['analysis_file_signature']) for k,v in values.items()]
                    result=apply_operations_to_file(path,ops,Path(root)/'backups',dry_run=False)
                    self.assertTrue(result['success'],result)
                    self.assertEqual(path.stat().st_mtime_ns,stamp)
                    after=scan_file(path)
                    self.assertEqual(set(multi_fields(after)),set(values))
                    from ui.editor import current_values, editor_diagnostics
                    ctx=dict(title='Album',track_artist_credit='Dodge & Fuski x Oliverse x Myro',
                             track_title='Song',album_artist_credit='Oliverse & Myro',date='2026',
                             track_number=1,track_total=1,disc_number=1,disc_total=1)
                    draft = current_values(after)
                    draft['title'] = 'Song'
                    preview = editor_diagnostics(after,draft,ctx,apply_release=True)['values']
                    self.assertEqual(preview['tracknumber'],'1/1')
                    self.assertEqual(preview['album'],'Album')
                    for key,text in values.items():
                        self.assertEqual(preview[key],text)
                        self.assertEqual(after[key],text)
                        self.assertEqual(read_values(File(path,easy=True),key),text.split('; '))
                        self.assertIsNone(make_operation(after,key,dict(current=text,proposed='One',status='SAFE')))
