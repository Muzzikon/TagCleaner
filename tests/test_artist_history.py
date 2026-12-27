"""Project separation, strict edition evidence and historical casing."""
import unittest
import tempfile
from pathlib import Path
from unittest.mock import patch

from core import artist_aliases
from core.artist_history import APPLE, historical_credit, search_variant
from core.cache_utils import file_signature
from core.change_planner import protect_historical_artist_name
from core.release_discovery import apple_context, same_track
from core.uniformity import audit_records
from core.verified_spellings import artist_credit
from ui.editor import editor_diagnostics, release_options, release_check


class ArtistHistory(unittest.TestCase):
    def test_shared_id_does_not_collapse_known_projects(self):
        for a,b in [('Snails','SLUGZ'),('Code: Pandorum','INHUMAN'),('Ewun','Kill The Noise'),
                    ('Tw0 K1nd','TWO KIND')]:
            with self.subTest(a=a), patch.object(artist_aliases,'_loaded',True), patch.object(
                    artist_aliases,'_names',{artist_aliases._key(x):{'shared'} for x in (a,b)}):
                self.assertFalse(artist_aliases.same_artist(a,b))
                self.assertFalse(same_track(a,'Track',b,'Track'))
                plan = protect_historical_artist_name(data={},artist_plan=dict(current=a,proposed=b,status='SAFE'))
                self.assertEqual(plan['status'],'REVIEW')

    def test_spelling_search_only(self):
        self.assertEqual(search_variant('Bandlez & Tw0 K1nd'), 'Bandlez & TWO KIND')
        self.assertFalse(search_variant('TWO KIND OF MUSIC'))
        self.assertFalse(same_track('Virtual Riot','Song','RIOT','Song'))
        self.assertTrue(same_track('heRobust','Song','Herobust','Song'))

    def test_no_bulk_normalization(self):
        for a,b in [('Snails','SNAILS'),('oddprophet','Oddprophet'),('heRobust','Herobust')]:
            rows = [dict(path=f'{i}.mp3',artist=x,albumartist=x,title='Track') for i,x in enumerate((a,b))]
            self.assertFalse(audit_records(rows)['groups'])
            plan = protect_historical_artist_name(data={},artist_plan=dict(current=a,proposed=b,status='SAFE'))
            self.assertEqual((plan['status'],plan['proposed']),('KEEP',a))

    def test_unrelated_credit_and_ghost(self):
        for name in ['PIERCE & SNAILS & SLUGZ','SLUGZ & SNAILS','Dodge & Fuski & Oliverse']:
            self.assertEqual(artist_credit(name), name)
        result = "Hi, I'm Ghost & Hi I'm Ghost"
        for _ in range(5):
            result = artist_credit(result)
        self.assertEqual(result, "Hi I'm Ghost")

    def test_every_example_is_scoped(self):
        for rid,row in APPLE.items():
            raw = row.artist + (' & SNAILS' if 'SLUGZ' in row.artist else '')
            def resolve(r=rid,s=row.song_id,t=row.title,d=row.date,a=raw):
                return historical_credit(r,s,t,d,a,'Various Artists')
            with self.subTest(rid=rid):
                self.assertEqual(resolve()['artist'],row.artist)
                self.assertEqual(resolve()['albumartist'],'Various Artists')
                self.assertFalse(resolve(r='different'))
                self.assertFalse(resolve(d='2000-01-01'))
                self.assertFalse(resolve(t=row.title+' (Remix)'))
                self.assertFalse(resolve(a=raw+' & Guest'))
                if row.song_id:
                    self.assertFalse(resolve(s='other'))

    def test_do_not_turn_a_guest_into_a_coauthor(self):
        self.assertFalse(historical_credit('1838515093','1838515094','SHELLSHOCK','2025-09-26',
                                           'SLUGZ feat. Panther', 'SLUGZ'))

    def test_real_editor_can_select_each_variant(self):
        raw=dict(trackId=1373237461,collectionId=1373237451,discCount=1,discNumber=1,trackNumber=1,trackCount=4)
        context=apple_context(dict(raw=raw,collection_id=1373237451,track_id=1373237461,
                                   title='Watching Me',artist='Oddprophet'),
                              dict(collectionId=1373237451,collectionName='Notorious - EP',
                                   artistName='Oddprophet',releaseDate='2017-05-15'))
        vals=dict(artist='Oddprophet',title='Watching Me',albumartist='Oddprophet',album='Notorious',
                  date='',discnumber='',tracknumber='',remixer='')
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        path = str(Path(tmp.name) / 'Watching Me.mp3')
        Path(path).touch()
        data=dict(vals,path=path,analysis_file_signature=file_signature(path),
                  _ui_extra_releases=[context],_artist_name_preference='ask')
        options=release_options(data)
        self.assertEqual(len(options),2)
        for option, name in zip(options,('oddprophet','Oddprophet')):
            self.assertTrue(release_check(data,option,vals,0)['selectable'])
            result=editor_diagnostics(data,vals,option,apply_release=True)['values']
            self.assertEqual((result['artist'],result['albumartist']),(name,name))
        self.assertEqual(context['catalog_artist'],'Oddprophet')
