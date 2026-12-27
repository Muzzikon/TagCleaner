"""Regression cases for edition selection on desktop and the shared evidence layer."""
import unittest

from core.change_planner import build_release_metadata_preview
from core.edition_numbers import numbers, store_positions
from core.release_context import find_recording_track, deduplicate_contexts
from core.uniformity import audit_records, known_spellings
from ui.editor import album_preference, release_values, release_check, editor_diagnostics


def issue(position=1, total=1, disc=1, discs=1):
    return dict(title='Monochrome EP', track_artist_credit='Artist', track_title='Track',
                album_artist_credit='Artist', date='2022-05-01', primary_type='EP',
                track_number=position, track_total=total, disc_number=disc, disc_total=discs)


def record():
    return dict(path='Artist - Track.mp3', artist='Artist', title='Track', remixer='',
                **release_values({}, issue(3, 5)))


class Editions(unittest.TestCase):
    def test_preview_and_editor_agree(self):
        for p, n, d, count in [(1,1,1,1),(1,2,1,1),(3,5,1,1),(7,12,1,1),(4,10,2,2)]:
            with self.subTest(p=p,n=n):
                context = issue(p,n,d,count)
                preview = build_release_metadata_preview({}, context, {'status':'SELECTED'})
                values = release_values({}, context)
                for key, expected in [('tracknumber',f'{p}/{n}'), ('discnumber',f'{d}/{count}')]:
                    self.assertEqual(preview['fields'][key]['proposed'], expected)
                    self.assertEqual(values[key], expected)

    def test_single_does_not_prove_a_count(self):
        data = record()
        ctx = dict(issue(1,None,None,None),primary_type='Single')
        self.assertEqual(numbers(ctx), {'tracknumber':'','discnumber':''})
        self.assertTrue(release_check(data,ctx,data,0)['warning'])
        values = {k:v for k,v in data.items() if k != 'path'}
        from core.cache_utils import file_signature
        data.update(path=__file__, analysis_file_signature=file_signature(__file__))
        result = editor_diagnostics(data, values, ctx, apply_release=True)
        self.assertEqual(result['values']['tracknumber'], '3/5')
        self.assertEqual(result['values']['discnumber'], '1/1')
        self.assertFalse(numbers(issue(7,3))['tracknumber'])

    def test_store_lists(self):
        for provider in ('apple','deezer'):
            apple = provider == 'apple'
            album = {'collectionId':77,'trackCount':17} if apple else {'id':77,'nb_tracks':17}
            rows = []
            for d, length in [(1,7),(2,10)]:
                for n in range(1,length+1):
                    rows.append(dict(kind='song', collectionId=77, trackId=100*d+n, discNumber=d,
                                     discCount=2, trackNumber=n, trackCount=17) if apple else
                                dict(id=100*d+n, album={'id':77}, disk_number=d, track_position=n))
            def resolve(items):
                return numbers(store_positions(provider,album,rows[10],items))
            self.assertEqual(resolve(rows[::-1]), {'tracknumber':'4/10','discnumber':'2/2'})
            self.assertFalse(resolve(rows[:-1])['tracknumber'])
            self.assertFalse(resolve(rows[:-1]+rows[:1])['tracknumber'])
            other = dict(rows[-1], collectionId=88, album={'id':88})
            self.assertFalse(resolve(rows[:-1]+[other])['tracknumber'])

    def test_store_contradiction_and_wrong_collection(self):
        song = dict(collectionId=4, trackId=5, trackNumber=1, discNumber=1, discCount=1, trackCount=2)
        for key in [4,5]:
            facts = store_positions('apple',dict(collectionId=key,trackCount=1),song,[])
            self.assertFalse(numbers(facts)['tracknumber'])

    def test_recording_is_not_a_track_id(self):
        track = dict(position=4, number='B4', recording={'id':'r'})
        media = [{'position':1,'track-count':7,'tracks':[]},
                 {'position':2,'track-count':10,'tracks':[track]}]
        row = find_recording_track({'media':media}, 'r')
        self.assertEqual(numbers(row), {'tracknumber':'4/10','discnumber':'2/2'})
        media[0]['tracks'].append(track)
        self.assertIsNone(find_recording_track({'media':media}, 'r'))

    def test_review_explains_special_editions(self):
        from core.edition_numbers import edition_review
        row = record()
        for title, text in [('Track (Deluxe)', 'Специальное'), ('Track Remixes', 'ремиксов'),
                            ('Monochrome EP - EP','Повторяется')]:
            self.assertIn(text, edition_review(row,dict(row,album=title)))
        self.assertIn('позднее', edition_review(row,row,later=True))
        self.assertIn('Сборник', edition_review(row,row,types=['Compilation']))
        self.assertIn('отличается', edition_review(row,dict(row,tracknumber='3/7')))
        self.assertFalse(edition_review(row,row))

    def test_issues_remain_distinct(self):
        contexts = [dict(issue(),release_id=str(i),country=country,title=title) for i,(country,title) in
                    enumerate([('US','Track'),('GB','Track'),('US','Track'),('US','Track (Deluxe)'),
                               ('US','Track Remixes'),('US','Collection')])]
        self.assertEqual(deduplicate_contexts(contexts+contexts), contexts)

    def test_scope_and_explicit_literal_ep(self):
        rows = [dict(record(),path=f'{i}.mp3',album=name) for i,name in
                enumerate(['Monochrome', 'Monochrome EP', 'Monochrome - EP', 'Monochrome EP - EP'])]
        other = dict(record(),path='other.mp3',tracknumber='3/12')
        groups = audit_records(rows+[other])['groups']
        self.assertEqual(len(groups),1)
        key = groups[0]['id']
        self.assertIn('Monochrome EP', known_spellings(rows[:1])[key])
        rules = {'canonical':{key:'Monochrome EP'}}
        self.assertEqual(album_preference(rows[0],[],rules),'Monochrome EP')
        self.assertIsNone(album_preference(other,[],rules))
        self.assertIsNone(album_preference(dict(record(), date='2025'),[],rules))
        self.assertTrue(audit_records(rows[-1:])['groups'])
        self.assertFalse(audit_records(rows[1:2])['groups'])
