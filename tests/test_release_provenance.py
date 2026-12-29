import unittest

from core.release_provenance import (
    artist_statement,
    assess,
    edition_review,
    match_recording,
    publication_claims,
    reconcile_library,
    statement_hints,
    version_hints,
)

LABELS = [
    {
        "id": "nsd-bl",
        "names": ["NSD: Black Label", "NSD: BL"],
        "first": 2014,
        "last": 2021,
        "parent": "nsd",
        "sources": [],
    }
]


def claim(value="artist", field="origin", **changes):
    return dict(
        {
            "value": value,
            "field": field,
            "source": "source",
            "authority": "artist",
            "issue": "original",
            "origin_group": "a",
            "explicit": True,
            "scope_checked": True,
        },
        **changes,
    )


class Decisions(unittest.TestCase):
    def check(self, *claims):
        result = assess("original", claims, LABELS)
        self.assertFalse(result["auto_write"])
        return result["fields"]

    def test_only_direct_scoped_claim(self):
        self.assertEqual(self.check(claim())["origin"]["state"], "supported")
        for bad in [
            claim(scope_checked=False),
            claim(explicit=False),
            claim(issue="other"),
            claim(authority="archive"),
            claim(authority="uploader"),
        ]:
            self.assertEqual(self.check(bad)["origin"]["state"], "unknown")

    def test_independence(self):
        c = claim(authority="catalog")
        repeated = dict(c, source="different-country")
        self.assertEqual(self.check(c, repeated)["origin"]["state"], "suggested")
        repeated["origin_group"] = "independent"
        self.assertEqual(self.check(c, repeated)["origin"]["state"], "supported")

    def test_contradiction_beats_majority(self):
        c = claim()
        result = self.check(c, c, c, claim("imprint", authority="catalog"))
        self.assertEqual(result["origin"]["state"], "conflict")
        self.assertIsNone(result["origin"]["value"])
        self.assertEqual(
            self.check(c, claim("Brand", "imprint"))["imprint"]["state"], "conflict"
        )

    def test_leak_is_never_automatic(self):
        c = claim("leak_report", "incident")
        self.assertEqual(self.check(c)["incident"]["state"], "manual_review")
        self.assertEqual(
            self.check(dict(c, authority="catalog"))["incident"]["state"], "unknown"
        )
        self.assertEqual(
            self.check(c, claim("denial", "incident"))["incident"]["state"], "conflict"
        )
        self.assertEqual(
            self.check(c, claim("official", "publication", issue="reissue"))[
                "publication"
            ]["state"],
            "unknown",
        )

    def test_no_role_guess_from_account_or_publisher(self):
        post = {
            "url": "public",
            "publisher": "Co",
            "verified_account": True,
            "account": "artist",
        }
        self.assertEqual(
            publication_claims(post, "original", "artist", linked=True), []
        )
        post["label_claim"] = "NSD: BL"
        for role in ("artist", "archive"):
            claims = publication_claims(post, "original", role, linked=True)
            self.assertEqual(
                self.check(*claims)["imprint"]["value"],
                "nsd-bl" if role == "artist" else None,
            )
            self.assertIsNone(self.check(*claims)["origin"]["value"])

    def test_album_about_requires_review(self):
        hints = statement_hints("My first self-released EP.")
        self.assertNotIn("self_release", statement_hints("This was not self-released."))
        for checked, expected in [(False, "unknown"), (True, "supported")]:
            facts = artist_statement("original", "url", hints, checked=checked)
            self.assertEqual(self.check(*facts)["origin"]["state"], expected)

    def test_set_is_scoped_to_issuing_label(self):
        row = {
            "url": "url",
            "verified_account": True,
            "label_claim": "NSD: BL",
            "declared_release": True,
            "release_date": "2017-04-04",
            "kind": "playlist",
        }
        for kind, verified, expected in [
            ("track", True, "unknown"),
            ("playlist", False, "unknown"),
            ("playlist", True, "supported"),
        ]:
            facts = publication_claims(
                dict(row, kind=kind),
                "original",
                "label",
                linked=True,
                issuing_label=verified,
            )
            self.assertEqual(self.check(*facts)["publication"]["state"], expected)

    def test_history_and_missing_label(self):
        for c in [
            claim("NSD: Black Label", "imprint", date="2024"),
            claim("[no label]", "imprint"),
        ]:
            self.assertIsNone(self.check(c)["imprint"]["value"])

    def test_revision(self):
        c, b = claim(), claim("official", "publication")
        revision = lambda rows: assess("original", rows)["revision"]
        self.assertEqual(revision([c, b, c]), revision([b, c]))
        self.assertNotEqual(revision([c, b]), revision([c]))

    def test_caption_not_proof(self):
        for title in ("RIP", "Rip N Dip", "Let It Rip", "Demo", "Demo Day", "Bootleg"):
            self.assertFalse(version_hints(title))
        for title, kind in [
            ("A (Demo)", "demo"),
            ("A [WIP 8]", "work_in_progress"),
            ("A [Radio rip]", "live_capture"),
            ("A (X Bootleg)", "bootleg"),
        ]:
            self.assertIn(kind, version_hints(title))
        self.assertIn(
            "historical_unreleased", statement_hints("Demos never released before")
        )
        self.assertIn("self_release", statement_hints("My self-released EP"))


class Recordings(unittest.TestCase):
    def setUp(self):
        self.sample = {
            "_id": 1,
            "duration": 200000,
            "id3": {"TPE1": "Artist", "TIT2": "Song"},
        }
        self.row = {
            "kind": "track",
            "title": "Artist - Song",
            "duration_ms": 200200,
            "url": "url",
            "id": 2,
        }

    def test_neighbours(self):
        for suffix in [" (VIP)", " (Bootleg)", " (Algo Remix)", " (Extended Mix)"]:
            row = dict(self.row, title=self.row["title"] + suffix)
            self.assertEqual(match_recording(self.sample, row)["state"], "reject")
        row = dict(self.row, title="Artist - Song [NSD: BL]")
        self.assertEqual(
            match_recording(self.sample, row, LABELS)["state"], "candidate"
        )

    def test_conflicting_codes(self):
        self.sample["id3"]["TSRC"] = "AA1232400001"
        self.row.update(isrc="AA1232400002", duration_ms=199999)
        self.assertIn(
            "isrc_conflict", match_recording(self.sample, self.row)["reasons"]
        )

    def test_draft_or_duration(self):
        for ms in [None, 215000]:
            self.assertEqual(
                match_recording(self.sample, dict(self.row, duration_ms=ms))["state"],
                "review",
            )
        self.sample["id3"]["TIT2"] = "Song (Demo)"
        self.row["title"] = "Artist - Song (WIP 10)"
        self.assertEqual(match_recording(self.sample, self.row)["state"], "review")

    def test_split_edition(self):
        tags = {
            "TALB": "Black Friday, Vol. 11",
            "TRCK": "4/4",
            "TXXX:CATALOGNUMBER": "NSDBL036BP",
        }
        a = {"album": "Black Friday Vol. 11 - EP", "position": 4}
        b = {"album": "Black Label XL 4", "position": 2, "catalog": "NSDBL036BP"}
        result = edition_review(tags, {"a": a, "b": b})
        self.assertTrue(result["split_identifiers"])
        self.assertEqual(result["state"], "conflict")
        self.assertEqual(edition_review(tags, {"a": a, "c": a})["state"], "ambiguous")

    def test_partial_date_no_guess(self):
        r = edition_review({"TDRC": "2017"}, {"a": {"date": "2017-06-10"}})
        self.assertEqual(r["facts"]["a"]["partial_date"], "2017")
        self.assertEqual(r["state"], "unknown")

    def test_refresh(self):
        read = lambda: next(reconcile_library([self.sample], [self.row], LABELS))
        old = read()
        self.assertFalse(old["auto_write"])
        self.row["label_claim"] = "New"
        self.assertNotEqual(read()["revision"], old["revision"])
