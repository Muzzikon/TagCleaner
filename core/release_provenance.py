"""Conservative, read-only provenance checks. No network and no file writes."""

import hashlib
import json
import re
from collections import defaultdict
from datetime import date

from core.release_evidence import clean, label_history, label_key


def _hash(value):
    return hashlib.sha256(
        json.dumps(
            value, ensure_ascii=False, sort_keys=True, separators=(",", ":")
        ).encode()
    ).hexdigest()


def _key(text):
    return re.sub(r"[\W_]+", " ", clean(text).casefold()).strip()


def _album(text):
    return re.sub(r" (?:ep|single)$", "", _key(text))


def _isrc(text):
    value = clean(text).upper().replace("-", "")
    return value if re.fullmatch(r"[A-Z]{2}[A-Z0-9]{3}\d{7}", value) else ""


def _positive_int(x):
    s = str(x).split("/")[0]
    return int(s) if re.fullmatch("[0-9]{1,10}", s) and int(s) else None


# A marker describes a caption. It is never a publication status.
_MARKERS = {
    "demo": r"\bdemo\b",
    "work_in_progress": r"\b(?:wip|work in progress)\b",
    "bootleg": r"\bbootleg\b",
    "live_capture": r"\b(?:(?:live|set|mix|radio|festival|stream)\s+rip|cut from (?:a )?set)\b",
    "unreleased_claim": r"\bunreleased\b",
    "leak_claim": r"\bleak(?:ed)?\b",
    "preview": r"\b(?:preview|snippet|teaser|clip)\b",
}


def version_hints(title):
    suffix = " ".join(re.findall(r"[\[(]([^()\[\]]+)[\])]", clean(title)))
    # RIP and Demo can be complete song titles. Require a caption or a suffix.
    tail = re.search(r"\s+[-–—]\s+(.+)$", clean(title))
    if tail:
        suffix += " " + tail[1]
    return [
        name for name, pat in _MARKERS.items() if re.search(pat, suffix, re.IGNORECASE)
    ]


def _caption(title, registry):
    # Only remove known promotional qualifiers. Never drop remix authors.
    def replace(m):
        value = m[1].strip()
        if label_history(value, "", registry).get("id"):
            return ""
        if re.fullmatch(
            r"(?:free (?:download|dl)|patreon exclusive|nest hq premiere)",
            value,
            re.IGNORECASE,
        ):
            return ""
        return m[0]

    title = re.sub(r"[\[(]([^()\[\]]+)[\])]\s*$", replace, title).strip()
    title = re.sub(r"\s+free (?:download|dl)!?$", "", title, flags=re.IGNORECASE)
    return re.sub(r"[\[(]vip mix[\])]$", "(VIP)", title, flags=re.IGNORECASE)


def match_recording(sample, observation, registry=()):
    """Metadata candidate only. A matching ISRC never selects an edition."""
    from core.cover_pages import _identity
    from core.release_discovery import same_track

    tags = sample["id3"]
    artist, title = clean(tags.get("TPE1")), clean(tags.get("TIT2"))
    if observation.get("kind") != "track":
        return {"state": "reject", "reasons": ["not_track"]}
    credit, song = _identity(clean(observation.get("title")))
    credit = credit or clean(observation.get("artist"))
    song = _caption(song, registry)
    if not all((artist, title, credit, song)):
        return {"state": "reject", "reasons": ["missing_identity"]}
    lhs, rhs = _isrc(tags.get("TSRC")), _isrc(observation.get("isrc"))
    local = _positive_int(sample.get("duration"))
    remote = _positive_int(observation.get("duration_ms"))
    delta = remote - local if local and remote else None
    reasons = []
    if not same_track(artist, title, credit, song):
        # A possible WIP of a demo is a lead, not a match.
        rough = {"demo", "work_in_progress"}
        strip = (
            r"\s*[\[(][^()\[\]]*\b(?:demo|wip|work in progress)\b[^()\[\]]*[\])]\s*$"
        )
        if (
            rough.intersection(version_hints(title))
            and rough.intersection(version_hints(song))
            and same_track(
                artist,
                re.sub(strip, "", title, flags=re.IGNORECASE),
                credit,
                re.sub(strip, "", song, flags=re.IGNORECASE),
            )
        ):
            reasons.append("different_draft")
        else:
            return {"state": "reject", "reasons": ["identity_or_version"]}
    if set(version_hints(title)) != set(version_hints(song)):
        reasons.append("different_markers")
    if lhs and rhs and lhs != rhs:
        reasons.append("isrc_conflict")
    if delta is None:
        reasons.append("missing_duration")
    elif abs(delta) > 3000:
        reasons.append("duration_gap")
    return {
        "state": "review" if reasons else "candidate",
        "reasons": reasons,
        "delta_ms": delta,
        "same_isrc": bool(lhs and lhs == rhs),
    }


def compare_edition(tags, edition):
    """Compare facts for just one edition, keeping matches and disagreements."""

    def date_key(x):
        try:
            s = clean(x)
            if len(s) not in (4, 7, 10):
                return ""
            date.fromisoformat(s + {4: "-01-01", 7: "-01", 10: ""}[len(s)])
            return s
        except ValueError:
            return ""

    def barcode(x):
        return clean(x).zfill(14) if re.fullmatch(r"\d{8}|\d{12,14}", clean(x)) else ""

    def code(x):
        return clean(x).casefold()

    checks = [
        ("album", "TALB", _album),
        ("date", "TDRC", date_key),
        ("position", "TRCK", _positive_int),
        ("disc", "TPOS", _positive_int),
        ("barcode", "TXXX:BARCODE", barcode),
        ("catalog", "TXXX:CATALOGNUMBER", code),
        ("mbid", "TXXX:MusicBrainz Album Id", code),
    ]
    result = {"agree": [], "disagree": []}
    lower = {k.casefold(): v for k, v in tags.items()}
    for field, tag, normalize in checks:
        left, right = (
            normalize(lower.get(tag.casefold())),
            normalize(edition.get(field)),
        )
        if not left or not right:
            continue
        if field == "date":
            n = min(len(left), len(right))
            if left[:n] == right[:n] and n < 10:
                result["partial_date"] = left[:n]
                continue
        result["agree" if left == right else "disagree"].append(field)
    return result


def edition_review(tags, editions):
    rows = {k: compare_edition(tags, e) for k, e in editions.items()}
    identifiers = {"catalog", "barcode", "mbid"}
    hard = {k for k, v in rows.items() if identifiers.intersection(v["agree"])}
    album = {k for k, v in rows.items() if "album" in v["agree"]}
    split = bool(hard and album and hard.isdisjoint(album))
    candidates = [
        k
        for k, v in rows.items()
        if not v["disagree"] and (k in hard or k in album and "position" in v["agree"])
    ]
    if split or any(rows[k]["disagree"] for k in hard):
        state = "conflict"
    elif len(candidates) == 1:
        state = "candidate"
    elif len(candidates) > 1:
        state = "ambiguous"
    elif album and all(rows[k]["disagree"] for k in album):
        state = "conflict"
    else:
        state = "unknown"
    return {"state": state, "facts": rows, "split_identifiers": split}


# Authority is reviewed outside the parser. Verified uploader != rights holder.
_ALLOWED = {
    "origin": {"artist", "imprint", "joint"},
    "publication": {"official", "promo", "unofficial", "unreleased"},
    "incident": {"leak_report", "denial"},
    "imprint": None,
}
_PRIMARY = {"artist", "label", "rights_holder"}


def assess(issue, claims, registry=()):
    """An issue identifies one dated publication/event, not a whole recording."""
    if not clean(issue):
        raise ValueError("Missing issue identifier")
    by_field = defaultdict(list)
    for c in claims:
        if c.get("issue") != issue:
            continue
        field, value = c["field"], clean(c["value"])
        if (
            field not in _ALLOWED
            or not value
            or (_ALLOWED[field] and value not in _ALLOWED[field])
        ):
            raise ValueError("Unsupported claim")
        if not clean(c.get("source")) or not clean(c.get("origin_group")):
            raise ValueError("Missing source provenance")
        by_field[field].append(dict(c, value=value))
    result = {}
    for field in _ALLOWED:
        facts = sorted({_hash(c): c for c in by_field[field]}.values(), key=_hash)
        primary, secondary = defaultdict(set), defaultdict(set)
        for c in facts:
            if c.get("scope_checked") is not True or c.get("explicit") is not True:
                continue
            key = c["value"]
            if field == "imprint":
                label = label_history(key, c.get("date", ""), registry)
                if (
                    label["state"] in ("review_date", "ambiguous")
                    or key.casefold() == "[no label]"
                ):
                    continue
                key = label.get("id") or label_key(key)
                if not key:
                    continue
            if c.get("authority") in _PRIMARY:
                primary[key].add(c["origin_group"])
            elif c.get("authority") == "catalog" and field != "incident":
                secondary[key].add(c["origin_group"])
        values = set(primary) | set(secondary)
        value = None
        if len(values) > 1:
            state = "conflict"
        elif not values:
            state = "unknown"
        elif field == "incident":
            state = "manual_review"
        else:
            value = next(iter(values))
            groups = secondary[value] - {"shared:unknown"}
            state = "supported" if primary or len(groups) >= 2 else "suggested"
        result[field] = {
            "state": state,
            "value": value,
            "evidence": facts,
            "groups": sorted(set().union(*primary.values(), *secondary.values())),
        }
    # Never silently resolve a self-release versus a named imprint.
    if result["origin"]["value"] == "artist" and result["imprint"]["value"]:
        for name in ("origin", "imprint"):
            result[name].update(state="conflict", value=None)
    return {
        "issue": issue,
        "fields": result,
        "revision": _hash([issue, result]),
        "auto_write": False,
    }


def statement_hints(text):
    """Find leads in an edition description, never in user comments or artist names."""
    patterns = {
        "self_release": r"\b(?:self[- ]released|released (?:it |this )?(?:by myself|on my own))\b|самоиздат|выпустил[аи]? самостоятельно",
        "official_demo_collection": r"\bdemos?\b",
        "historical_unreleased": r"\b(?:previously unreleased|never (?:been )?released before)\b",
        "unreleased_claim": r"\b(?:still unreleased|not yet released|remains unreleased)\b",
        "promo": r"\b(?:promotional use only|promo only)\b",
        "unauthorised_claim": r"\b(?:leaked|without (?:our|my) permission|unauthori[sz]ed upload)\b",
    }
    hints = {
        key
        for key, regex in patterns.items()
        if re.search(regex, clean(text), re.IGNORECASE)
    }
    if re.search(
        r"\b(?:no|not|never|wasn't|isn't|не)\b.{0,30}(?:self[- ]released|самоиздат)",
        clean(text),
        re.IGNORECASE,
    ):
        hints.discard("self_release")
    return sorted(hints)


def artist_statement(issue, url, signals, *, checked=False):
    """Signals come from the artist's own album notes. Scope needs human verification."""
    if "self_release" not in signals:
        return []
    return [
        {
            "issue": issue,
            "source": url,
            "origin_group": "artist:statement",
            "scope_checked": checked,
            "authority": "artist",
            "explicit": True,
            "field": "origin",
            "value": "artist",
        }
    ]


def publication_claims(
    row, issue, role, *, linked=False, origin_group=None, issuing_label=False
):
    """Role is externally verified for this exact publication. No lookup by display name."""
    primary = role in ("label", "artist") and row.get("verified_account") is True
    authority = role if primary else "unverified"
    facts = []
    base = {
        "issue": issue,
        "source": row["url"],
        "authority": authority,
        "origin_group": origin_group or "shared:unknown",
        "scope_checked": linked,
        "date": row.get("release_date") or "",
    }
    if clean(row.get("label_claim")):
        facts.append(
            dict(base, field="imprint", value=row["label_claim"], explicit=True)
        )
    # A track upload is not a release announcement. A declared release on
    # the issuing label's reviewed account is evidence for this set only.
    if (
        facts
        and issuing_label is True
        and authority == "label"
        and row.get("kind") == "playlist"
        and row.get("declared_release") is True
        and row.get("release_date")
        and clean(row.get("label_claim")).casefold() != "[no label]"
    ):
        facts.extend(
            dict(base, field=field, value=value, explicit=True)
            for field, value in [("origin", "imprint"), ("publication", "official")]
        )
    return facts


def reconcile_library(samples, observations, registry, editions=None):
    """Small audit batches only. No access to storage, provider APIs or tag writers."""
    editions = editions or {}
    tracks = [row for row in observations if row.get("kind") == "track"]
    for sample in samples:
        tags = sample["id3"]
        matches = []
        for row in tracks:
            check = match_recording(sample, row, registry)
            if check["state"] == "reject":
                continue
            check.update(
                source=row["url"],
                observation_id=row.get("id"),
                publication_title=row["title"],
                source_album=row.get("album", ""),
                scope=edition_review(
                    tags,
                    {
                        str(row["id"]): {
                            "album": row.get("album"),
                            "date": row.get("release_date"),
                        }
                    },
                ),
            )
            matches.append(check)
        key = str(sample["_id"])
        matches.sort(key=lambda m: (m["source"], str(m["observation_id"])))
        review = edition_review(tags, editions.get(key, {}))
        # Changing an issue identifier, contents, source or rules invalidates review.
        used = {m["source"] for m in matches}
        signatures = sorted(_hash(row) for row in tracks if row["url"] in used)
        revision = _hash(
            [
                "provenance-1",
                key,
                tags,
                sample.get("duration"),
                matches,
                signatures,
                editions.get(key, {}),
                registry,
            ]
        )
        yield {
            "sample_id": key,
            "hints": version_hints(tags.get("TIT2")),
            "matches": matches,
            "editions": review,
            "revision": revision,
            "auto_write": False,
        }
