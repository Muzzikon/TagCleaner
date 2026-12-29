import unittest

from core.publication_review import history_note, review, search_links, offer_summary
from core.release_evidence import describe


class PublicationTests(unittest.TestCase):
    url = 'https://soundcloud.com/blacklabelnsd/stay-out'
    local = dict(artist='Krimer & Wooli', title='Stay Out', duration=193)

    def track(self, **changes):
        fields = dict(kind='track', title='Krimer & Wooli - Stay Out', permalink_url=self.url,
                      label_name='NSD: Black Label', release_date='2017-09-25',
                      user={'verified':True}, publisher_metadata={'album_title':'Black Label XL 4'},
                      full_duration=193000)
        return describe(dict(fields, **changes), self.url)

    def test_conflicting_edition(self):
        self.assertEqual(review(self.track(), self.local)['candidate'], 'NSD: Black Label')
        for changes in (dict(album='Black Friday Vol 11'),dict(duration=140),dict(title='Stay Out (Remix)')):
            self.assertFalse(review(self.track(),dict(self.local,**changes))['candidate'])

    def test_history(self):
        self.assertIn('Год',history_note('NSD: BL','2025'))
        self.assertIn('Импринт',history_note('NSD: BL','2019'))
        self.assertFalse(review(self.track(release_date='2024-01-10'),self.local)['candidate'])

    def test_caution(self):
        for change in (dict(user={}), dict(description='self-released'),dict(description='leaked'),
                       dict(label_name='[no label]'), dict(label_name='')):
            self.assertFalse(review(self.track(**change),self.local)['candidate'])

    def test_set_not_track(self):
        link='https://soundcloud.com/blacklabelnsd/sets/black-friday-vol-19'
        row=describe(dict(kind='playlist',title='Black Friday Vol. 19',permalink_url=link,
                          label_name='NSD: Black Label',tracks=[{}, {'id':1,'title':'Stay Out'}],
                          description='Free download', user={'verified':True}),link)
        result=review(row,self.local)
        self.assertFalse(result['candidate'])
        self.assertIn('неполный',result['text'])

    def test_offers(self):
        page = """<noscript><a href="/label/one">Krimer &amp; Wooli - Stay Out [FREE DOWNLOAD]</a>
        <a href="/label/two">Krimer &amp; Wooli - Stay Out (Other Remix)</a>
        <a href="https://example.org/bad">Krimer &amp; Wooli - Stay Out</a></noscript>"""
        self.assertEqual(search_links(page,'Krimer & Wooli','Stay Out'),['https://soundcloud.com/label/one'])
        self.assertIsNone(offer_summary(self.track(),'Other','Stay Out'))
        self.assertEqual(offer_summary(self.track(downloadable=True),'Krimer & Wooli','Stay Out')['priority'],0)
