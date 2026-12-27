import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from core.library_review import LABELS, decisions, inspect_library


def track(artist, **changes):
    return dict(dict(path=artist, artist=artist, title='Demo', signature='v1',
                     tracknumber='1/1', discnumber='1/1', date='2024',
                     cover=dict(width=1000, height=1000)), **changes)


class LibraryReview(unittest.TestCase):
    def test_categories_and_sources(self):
        rows = [track(a) for a in ('Oliverse', 'Myro', 'OliverseMyro', 'Dodge; Fuski',
                                   'Oliverse & Oliverse', 'A & B & C', 'oddprophet',
                                   'Oddprophet', 'Tw0 K1nd', 'TWO KIND')]
        rows.extend([
            track('Ray Volpe', title='Wet Napkin (Algo Remix)', album='Wet Napkin - EP',
                  audio=[dict(artist='Ray Volpe', title='Wet Napkin (Chime & Ace Aura Remix)',
                              source='Shazam')], cover=dict(width=240, height=240)),
            track('Ray Volpe', path='other', album='Wet Napkin',
                  edition=dict(date='2020', source='MusicBrainz')),
            track('Unknown', discnumber='', tracknumber='3/2', audio=[{}])
        ])
        result = inspect_library(rows)
        self.assertEqual(set(LABELS), {g['kind'] for g in result['groups']})
        self.assertEqual(result['checked'], 1)
        for source in ('Shazam', 'MusicBrainz', 'Chime & Ace Aura', '240 × 240'):
            self.assertIn(source, str(result))

    def test_distinct_credits(self):
        rows = [track(a) for a in ('RIOT', 'Virtual Riot', 'Dodge & Fuski x Virtual Riot x Example')]
        rows.append(track('Example', cover=dict(confirmed=True, width=200, height=200)))
        self.assertEqual([], inspect_library(rows)['groups'])

    def test_years_are_not_merged(self):
        rows = [track('Artist', path=y+a, date=y, album=a)
                for y in ('2021','2024') for a in ('Album EP','Album')]
        self.assertEqual([2, 2], [len(g['members']) for g in inspect_library(rows)['groups']])

    def test_decisions_are_per_evidence(self):
        rows = [track(a, tracknumber='') for a in ('Alpha', 'Beta')]
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder)/'receipts.json'
            keys = [k for m in inspect_library(rows)['groups'][0]['members'] for k in m['keys']]
            decisions(path, keys)
            self.assertNotIn('Alpha', path.read_text())
            saved = decisions(path)
            rows.reverse()
            rows.append(track('Gamma', tracknumber=''))
            self.assertEqual(1, inspect_library(rows, saved)['affected'])
            self.assertEqual(2, inspect_library(rows, saved, True)['affected'])
            rows[0]['signature'] = 'v2'
            self.assertEqual(2, inspect_library(rows, saved)['affected'])
            self.assertEqual(set(), decisions(path, keys, restore=True))

    def test_report_token(self):
        import gui
        with tempfile.TemporaryDirectory() as d, patch.object(gui, 'ROOT', Path(d)), \
                patch.dict(gui.STATE, phase='ready', results_revision=42,
                           results=[track('Demo', discnumber='')]), patch.dict(gui.REVIEW_CACHE):
            request = gui.library_review_request
            report = request(dict(revision=42))
            self.assertNotIn('keys', report['groups'][0]['members'][0])
            action = dict(revision=42, group=0, token=report['token'])
            with self.assertRaises(ValueError):
                request(dict(action, revision=41))
            self.assertEqual(0, request(action)['affected'])
            with self.assertRaises(ValueError):
                request(action)
            saved = request(dict(revision=42, saved=True))
            self.assertEqual(1, request(dict(action, token=saved['token']))['affected'])
