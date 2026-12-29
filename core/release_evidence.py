"""Read-only evidence for the catalogue lab. Never authorizes a tag write."""
import json
import re
from datetime import date
from urllib.parse import urlparse

from core.cover_urls import source_url

_FREE = re.compile(r"\b(?:free[\s_-]+(?:dl|download)s?|download\s+for\s+free|скачать бесплатно)\b", re.I)
_CAUTION = re.compile(r"\b(?:not|no|never|isn['’]t|without|other|next|previous|giveaway|contest|expired|"
                      r"ended|over|removed|unavailable|disabled|until|soon|tomorrow|if|when|sample pack|"
                      r"stems|presets|wallpaper|acapella|mix pack|не|будет)\b|\?", re.I)
_COLLECTION = re.compile(r"\b(?:vol(?:ume)?\.?\s*\d+|compilation|whole album|full ep|full album)\b", re.I)


def clean(value):
    return value.strip() if isinstance(value, str) else ""


def label_key(s):
    return re.sub(r"[\s:._-]+", "", clean(s).casefold())


def label_history(raw, issued, registry):
    """Match only listed names. A historical warning never replaces a label."""
    key = label_key(raw)
    hits = [item for item in registry if key and any(label_key(a) == key for a in item["names"])]
    if len(hits) != 1:
        return {"raw": raw, "state": "ambiguous" if hits else "unknown"}
    label = hits[0]
    year = int(clean(issued)[:4]) if re.fullmatch(r"\d{4}(?:-\d{2}){0,2}", clean(issued)) else None
    outside = bool(year and (year < label.get("first", 0) or year > label.get("last", 9999)))
    return dict(raw=raw, id=label["id"], parent=label.get("parent"),
                state="review_date" if outside else "name_match", references=label["sources"])


def catalogue_status(status, has_records=None):
    if status in (401, 403, 451):
        return "restricted"
    if status == 429:
        return "rate_limited"
    if status in (404, 410):
        return "page_unavailable"
    if status in (301, 302, 303, 307, 308):
        return "redirect"
    if status != 200:
        return "retry_later"
    if has_records is None:
        return "unverified_response"
    return "found" if has_records else "empty_in_this_market"


def _url(value):
    url = source_url(value)
    if urlparse(url).hostname != "soundcloud.com":
        raise ValueError("Ожидается страница SoundCloud.")
    return url


def _date(raw):
    try:
        return date.fromisoformat(clean(raw)[:10]).isoformat()
    except ValueError:
        return ""


def _offer(t, is_set):
    # Scope matters: album advertising in a track description is not a track offer.
    notes = []
    terms = []
    text_fields = " ".join(clean(t.get(k)) for k in ("title", "purchase_title", "description"))
    if re.search(r"\b(?:name your price|pay what you want)\b", text_fields, re.I):
        terms.append("variable_price")
    if re.search(r"\b(?:follow|subscribe|repost|sign up) (?:us |me )?(?:to|for) (?:a |the )?(?:free )?(?:dl|download)\b", text_fields, re.I):
        terms.append("possible_gate")
    if re.search(r"\b(?:premiere|premiered)\b", text_fields, re.I):
        terms.append("premiere_mentioned")
    for field in ("title", "purchase_title", "description"):
        text = clean(t.get(field))
        for line in text.splitlines():
            if _FREE.search(line):
                context = re.sub(r"https?://\S+|\bnever say die\b", "", line, flags=re.I)
                if not _FREE.search(context):
                    continue
                if _CAUTION.search(context) or re.search(
                    r"\b(?:no longer available|link (?:is )?(?:dead|broken)|downloads? (?:are )?closed)\b",
                    text, re.I
                ):
                    level = "check_context"
                elif not is_set and (_COLLECTION.search(line) or
                                      (field == "description" and _COLLECTION.search(text))):
                    level = "collection_reference"
                else:
                    level = "advertised"
                notes.append((field, level))
    signals = {level for _, level in notes}
    notice = next((s for s in ("check_context", "advertised", "collection_reference")
                   if s in signals), "unknown")
    direct = "unknown"
    if not is_set:
        if t.get("downloadable") is False:
            direct = "off"
        elif t.get("downloadable") is True:
            direct = ("limit_reached" if t.get("has_downloads_left") is False else "enabled")
    external = clean(t.get("purchase_url"))
    # Do not follow third-party links or retain their parameters.
    return dict(advertisement=notice, signals=notes, terms=terms, native_download=direct,
                external_link=bool(re.match(r"https?://[^/\s]", external, re.I)),
                stream_access=clean(t.get("access")) or clean(t.get("policy")) or "unknown",
                download_verified=False)


def describe(t, url):
    """Keep the uploader, label claim, publishing company and distribution separate."""
    url = _url(url)
    is_set = "/sets/" in urlparse(url).path
    if (not isinstance(t, dict) or t.get("kind") != ("playlist" if is_set else "track")
            or not clean(t.get("title")) or _url(t.get("permalink_url")) != url
            or t.get("sharing") == "private" or t.get("public") is False):
        raise ValueError("Нет однозначных открытых данных этой публикации.")
    user = t.get("user") or {}
    meta = t.get("publisher_metadata") or {}
    if not isinstance(user, dict) or not isinstance(meta, dict):
        raise ValueError("Повреждены сведения об авторе публикации.")
    row = dict(url=url, kind=t["kind"], title=t["title"], id=t.get("id"),
               account=clean(user.get("permalink")), account_id=user.get("id"),
               verified_account=user.get("verified") is True,
               label_claim=clean(t.get("label_name")), publisher=clean(meta.get("publisher")),
               artist=clean(meta.get("artist")), album=clean(meta.get("album_title")),
               published=_date(t.get("created_at")), release_date=_date(t.get("release_date")),
               offer=_offer(t, is_set))
    from core.release_provenance import statement_hints
    row['statements'] = statement_hints(clean(t.get('description'))[:16000])
    if not is_set:
        code = clean(meta.get("isrc")).upper().replace("-", "")
        row["isrc"] = code if re.fullmatch("[A-Z]{2}[A-Z0-9]{3}[0-9]{7}", code) else ""
        ms = t.get("full_duration")
        row["duration_ms"] = ms if type(ms) is int and ms > 0 else None
        return row
    members = t.get("tracks")
    if not isinstance(members, list):
        raise ValueError("Нет списка участников подборки.")
    row["members"] = [{"id": m.get("id"), "title": clean(m.get("title"))}
                      if isinstance(m, dict) else {} for m in members]
    ids = [m.get("id") for m in row["members"]]
    row["listed_count"] = t.get("track_count")
    row["complete_titles"] = bool(ids and type(row["listed_count"]) is int
                                  and row["listed_count"] == len(ids)
                                  and all(type(i) is int and i > 0 for i in ids)
                                  and len(set(ids)) == len(ids)
                                  and all(m.get("title") for m in row["members"]))
    row["declared_release"] = t.get("is_album") is True
    # Neither a complete list nor is_album proves canonical ordering.
    return row


def parse_page(text, url):
    url = _url(url)
    kind = "playlist" if "/sets/" in urlparse(url).path else "sound"
    block = re.search(r"window\.__sc_hydration\s*=\s*(\[.*?\])\s*;?\s*</script>", text, re.S)
    if not block:
        raise ValueError("Нет метаданных SoundCloud.")
    items = json.loads(block[1])
    if not isinstance(items, list):
        raise ValueError("Неверный формат страницы.")
    matches = []
    for item in items:
        if not isinstance(item, dict) or item.get("hydratable") != kind:
            continue
        payload = item.get("data")
        if not isinstance(payload, dict):
            continue
        try:
            matches.append(describe(payload, url))
        except ValueError:
            continue
    if len(matches) != 1:
        raise ValueError("Не удалось однозначно определить публикацию.")
    return matches[0]


def inspect_publication(url):
    from core.cover_pages import _soundcloud_text, soundcloud_enabled
    if not soundcloud_enabled():
        raise ValueError("SoundCloud отключён.")
    url = _url(url)
    return parse_page(_soundcloud_text(url), url)
