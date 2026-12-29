import json
import unittest
from unittest.mock import patch

from core.release_evidence import (catalogue_status, describe, inspect_publication,
                                   label_history, parse_page)


class EvidenceTests(unittest.TestCase):
    url = 'https://soundcloud.com/label/track'
    collection = 'https://soundcloud.com/label/sets/ep'

    def track(self, **fields):
        return dict(kind='track', title='Track', permalink_url=self.url, **fields)

    def test_label_not_publisher(self):
        r = describe(self.track(label_name='NSD: Black Label', publisher_metadata={
            'publisher': 'Company', 'isrc': 'GB-7YL-17-70604'}, created_at='2017-05-05',
            user={'verified': True}), self.url)
        self.assertNotEqual(r['publisher'], r['label_claim'])
        self.assertEqual(r['isrc'], 'GB7YL1770604')
        self.assertEqual(r['release_date'], '')

    def test_offer_not_current_download(self):
        t = self.track(downloadable=False, purchase_url='https://example.org/?secret=123',
                       description='Free Download on Never Say Die: Black Label')
        r = describe(t, self.url)
        self.assertEqual(r['offer']['advertisement'], 'advertised')
        self.assertEqual(r['offer']['native_download'], 'off')
        self.assertFalse(r['offer']['download_verified'])
        self.assertNotIn('secret', str(r))

    def test_weak_or_negative_context(self):
        for line in ('Free Spirits Vol. 1', 'free stream', 'not a free download',
                     'no free DL', 'Free download expired', 'Free download of stems',
                     'https://host/free-download', 'download', 'name your price', 'free download?'):
            with self.subTest(line=line):
                r = describe(self.track(description=line), self.url)
                self.assertNotEqual(r['offer']['advertisement'], 'advertised')

    def test_offer_conditions(self):
        offer = describe(self.track(description="Follow for a free download"), self.url)['offer']
        self.assertIn("possible_gate", offer["terms"])
        self.assertEqual(describe(self.track(purchase_title="Name your price"), self.url)
                         ["offer"]["terms"], ["variable_price"])
        offer = describe(self.track(description="Free DL\nLink is broken"), self.url)['offer']
        self.assertEqual(offer["advertisement"], "check_context")

    def test_native_and_stream_are_separate(self):
        t = self.track(access='blocked', downloadable=True, has_downloads_left=False)
        r = describe(t, self.url)['offer']
        self.assertEqual((r['native_download'], r['stream_access']), ('limit_reached', 'blocked'))
        self.assertEqual(r['advertisement'], 'unknown')

    def test_set_reference_in_track(self):
        r = describe(self.track(description='Black Friday Vol. 14 is OUT NOW\nFREE DOWNLOAD'), self.url)
        self.assertEqual(r['offer']['advertisement'], 'collection_reference')

    def test_missing_title_and_no_transfer(self):
        t = dict(kind='playlist', title='Free Download', permalink_url=self.collection,
                 track_count=2, tracks=[{'id': 1, 'title': 'Song'}, {'id': 2}])
        row = describe(t, self.collection)
        self.assertFalse(row['complete_titles'])
        self.assertNotIn('offer', row['members'][0])
        self.assertFalse(row['declared_release'])
        t['tracks'][1] = {'id': 1, 'title': 'Song'}
        self.assertFalse(describe(t, self.collection)['complete_titles'])

    def test_select_only_requested_page(self):
        def page(*tracks):
            return 'window.__sc_hydration=' + json.dumps([
                {'hydratable': 'sound', 'data': t} for t in tracks]) + ';</script>'
        a = self.track()
        b = dict(a, permalink_url=self.url+'-vip', title='Track VIP')
        self.assertEqual(parse_page(page(b,a), self.url)['title'], 'Track')
        for html in ('', page(b), page(a,a), page(self.track(sharing='private'))):
            with self.assertRaises(ValueError):
                parse_page(html, self.url)

    def test_reject_unsupported_before_network(self):
        with patch('core.cover_pages._soundcloud_text') as get:
            for url in ('https://host/label/track','https://soundcloud.com/search/sounds',
                        'https://example.bandcamp.com/track/a'):
                with self.assertRaises(ValueError):
                    inspect_publication(url)
            get.assert_not_called()

    def test_history_is_not_replacement(self):
        labels = [dict(id='bl', names=['NSD: Black Label'], parent='nsd',
                       first=2014, last=2021, sources=[])]
        self.assertEqual(label_history('NSD:Black Label','2026',labels)['state'],'review_date')
        self.assertEqual(label_history('NSD:Black Label','2017',labels)['id'],'bl')
        self.assertEqual(label_history('Black Label','2017',labels)['state'],'unknown')
        self.assertEqual(label_history('NSD: Black Label','2017',labels*2)['state'],'ambiguous')

    def test_no_negative_cache_for_transport_errors(self):
        for code in (301, 401, 403, 404, 410, 429, 451, 500, 503, None):
            self.assertNotEqual(catalogue_status(code, False), 'empty_in_this_market')
        self.assertEqual(catalogue_status(200, False), 'empty_in_this_market')
        self.assertEqual(catalogue_status(200), 'unverified_response')
