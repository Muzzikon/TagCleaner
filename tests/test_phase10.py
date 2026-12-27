import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from core import catalog_search_resolver as catalog
from core import library_sync as library


class LibraryRefresh(unittest.TestCase):
    def test_reuse_resolved_paths_only_within_one_scan(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory).resolve()
            a, b, c = [root / name for name in ('a.mp3', 'b.mp3', 'c.mp3')]
            for path in (a, b):
                path.touch()
            files = [str(b), str(a)]
            rows = [dict(path=p, decision='keep', analysis_file_signature=library.file_signature(p))
                    for p in files]
            with patch.object(library, 'path_key', wraps=library.path_key) as key:
                initial = library.reconcile(files, rows, [root])
                key.assert_not_called()
            self.assertEqual(initial['files'], files)
            self.assertEqual(initial['changed'], [])
            a.unlink()
            b.write_bytes(b'changed')
            c.touch()
            update = library.reconcile(files, rows, [root])
            self.assertEqual(update['files'], [str(b), str(c)])
            self.assertEqual(update['removed'], [str(a)])
            self.assertEqual(update['added'], [str(c)])
            self.assertEqual(update['changed'], [str(b)])
            self.assertEqual(update['retained'][0]['decision'], 'keep')
            self.assertTrue(update['retained'][0]['_ui_write_recheck_required'])

    def test_explicit_files_still_resolve(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'b.mp3'
            path.touch()
            with patch.object(library, 'path_key', wraps=library.path_key) as key:
                result = library.reconcile([str(path)], [], [])
                key.assert_called_once_with(str(path))
            self.assertEqual(result['pending'], [str(path)])


class OfflineCatalog(unittest.TestCase):
    def test_cached_result_needs_no_network(self):
        records = [{'title': 'robert'}]
        with (patch.object(catalog, '_load_cache', return_value={'results': records}),
                patch.object(catalog, '_request_json') as request):
            self.assertEqual(catalog.search_itunes('TYNAN & Samplifire', 'robert'), records)
            request.assert_not_called()

    def test_failure_is_not_cached_as_empty_search(self):
        for response in (TimeoutError(), {}, {'results': [None]}, {'results': [{}]},
                         {'results': [], 'errorMessage': 'busy'}):
            with (self.subTest(response=response), patch.object(catalog, '_request_json', side_effect=[response]) as request,
                    patch.object(catalog, '_save_cache') as save):
                with self.assertRaises((TimeoutError, ValueError)):
                    catalog.search_itunes('Ray Volpe', 'Wet Napkin', refresh=True)
                request.assert_called_once()
                save.assert_not_called()
