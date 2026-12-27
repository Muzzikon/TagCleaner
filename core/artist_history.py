# SPDX-License-Identifier: GPL-2.0-or-later
"""Release credits, not global rewrites. Dates are observations, never cutoffs."""
from dataclasses import dataclass
import re


@dataclass(frozen=True)
class Project:
    owner: str
    names: tuple[str, ...]


PROJECTS = {
    'snails': Project('fred-durand', ('Snails', 'SNAILS')),
    'slugz': Project('fred-durand', ('SLUGZ',)),
    'pandorum': Project('sven-selka', ('Code: Pandorum', 'Code:Pandorum', 'Code Pandorum')),
    'inhuman': Project('sven-selka', ('INHUMAN',)),
    'herobust': Project('hayden-kramer', ('heRobust', 'HeRobust', 'Herobust')),
    'oddprophet': Project('oddprophet-artist', ('oddprophet', 'Oddprophet')),
    'ewun': Project('jake-stanczak', ('Ewun',)),
    'ktn': Project('jake-stanczak', ('Kill The Noise',)),
    'tw0': Project('', ('Tw0 K1nd', 'Tw0 K1nD')),
    'two': Project('', ('TWO KIND',)),
}


def key(name):
    return re.sub(r'\s*[:：]\s*', ':', ' '.join((name or '').casefold().split()))


INDEX = {key(name): pid for pid, project in PROJECTS.items() for name in project.names}
SPLIT = re.compile(r'(?i)(\s*(?:[,;&]|\bx\b|\bfeat\b\.?|\bft\b\.?|\bwith\b)\s*)')


def project_ids(credit):
    return {INDEX[key(part)] for part in SPLIT.split(credit or '')[::2] if key(part) in INDEX}


def separate_projects(a, b):
    left, right = project_ids(a), project_ids(b)
    return bool(left and right and left != right)


def protected_case(name):
    pid = INDEX.get(key(name))
    return bool(pid and len(PROJECTS[pid].names) > 1)


def search_variant(credit):
    # A query hint, never a proof of identity.
    parts = SPLIT.split(credit)
    for i in range(0, len(parts), 2):
        hint = {'tw0 k1nd':'TWO KIND', 'two kind':'Tw0 K1nd'}.get(key(parts[i]))
        if hint:
            parts[i] = hint
            return ''.join(parts)
    return ''


@dataclass(frozen=True)
class Evidence:
    date: str
    title: str
    artist: str
    source: str
    link: str
    song_id: str = ''


# Apple collection IDs + exact track + compatible participants. No inheritance
# by reissues, remixes, other tracks on the album, or releases from the same year.
CHANNEL = 'https://www.youtube.com/channel/UCstRbi5Zg8m9BANs15YdZRQ'
APPLE = {
    '1845175704': Evidence('2025-10-29','Underworld','Teminite & SLUGZ','Канал SNAILS',CHANNEL,'1845175707'),
    '1857982039': Evidence('2025-12-12','EMBRACE THE UNKNOWN','SLUGZ','Канал SNAILS',CHANNEL,'1857982042'),
    '1873995930': Evidence('2026-02-20','IN PEACE YOU SHALL LIVE','SLUGZ','Канал SNAILS',CHANNEL,'1873995931'),
    '1884360348': Evidence('2026-04-03','THE SIGNAL','SLUGZ','Канал SNAILS',CHANNEL,'1884360349'),
    '6790439306': Evidence('2026-07-31','MINDBREAKER','SLUGZ','Канал SNAILS',CHANNEL,'6790439307'),
    '6803235306': Evidence('2026-09-04','THE FRACTURE','SLUGZ & Spitfya','Канал SNAILS',CHANNEL,'6803235307'),
    '6841131045': Evidence('2026-12-11','BROKEN REALITY (feat. Timerity)','SLUGZ','Канал SNAILS',CHANNEL,'6841131046'),
    '1146224879': Evidence('2016-08-31', 'Deep in the Night', 'Snails & Pegboard Nerds',
                           'Monstercat', 'https://www.youtube.com/watch?v=a5FkPFzyKs0', '1146224880'),
    '1373237451': Evidence('2017-05-15', 'Watching Me', 'oddprophet',
                           'Never Say Die: Black Label', 'https://www.youtube.com/watch?v=oVCaCBE4IOo', '1373237461'),
    '1428480857': Evidence('2018-08-20', 'Precognition', 'Oddprophet',
                           'Never Say Die', 'https://www.youtube.com/watch?v=WUnJ5qYGpi4'),
    '1458318849': Evidence('2019-04-05', 'The Devil', 'Oddprophet',
                           'Never Say Die: Black Label', 'https://www.youtube.com/watch?v=yPxTha-9OvM', '1458318850'),
    '1838515093': Evidence('2025-09-26', 'SHELLSHOCK', 'SLUGZ & Panther',
                           'Канал SNAILS', 'https://www.youtube.com/watch?v=0Vd8vJwZDPY', '1838515094'),
}


def members(value):
    return sorted(key(n) for n in SPLIT.split(value or '')[::2] if key(n))


def advice(credit):
    ids = project_ids(credit)
    if 'herobust' in ids:
        return 'На изданиях встречаются heRobust и Herobust. Сверьте написание по этому выпуску.'
    if {'ewun', 'ktn'} & ids:
        return 'Ewun и Kill The Noise — разные проекты одного музыканта. Проверьте имя на выпуске.'
    if {'snails', 'slugz'} <= ids:
        return 'SLUGZ и SNAILS связаны с одним музыкантом. Сверьте участников по публикации этого трека.'
    if {'tw0', 'two'} & ids:
        return 'Встречаются Tw0 K1nd и TWO KIND. Точная дата смены написания не подтверждена.'
    if {'pandorum', 'inhuman'} & ids:
        return 'Code: Pandorum и INHUMAN связаны. Сохраните имя с конкретного выпуска.'
    return ''


def historical_credit(release_id, song_id, title, date, artist, albumartist):
    """Return a suggestion with its provenance. Never change unmatched roles."""
    evidence = APPLE.get(release_id)
    if not evidence or key(title) != key(evidence.title) or date != evidence.date:
        return {}
    if evidence.song_id and str(song_id) != evidence.song_id:
        return {}
    expected = members(evidence.artist)
    allowed = [expected]
    if 'slugz' in expected:
        allowed.append(sorted(expected + ['snails']))
    def compatible(value):
        # A guest cannot silently become a co-primary artist.
        return not re.search(r'(?i)\b(?:feat|featuring|ft|with)\b', value or '') and members(value) in allowed
    if not compatible(artist):
        return {}
    return {'artist':evidence.artist,
            'albumartist':evidence.artist if compatible(albumartist) else albumartist,
            'note':f'{evidence.source} · {date} · {evidence.artist}. В каталоге указано {artist}.',
            'link':evidence.link}


def apple_edition(context):
    """Keep verbatim store values alongside the evidence for explicit review."""
    rid = str(context.get('release_id') or '')
    if not rid.startswith('itunes:'):
        return context
    artist = context.get('track_artist_credit') or ''
    albumartist = context.get('album_artist_credit') or ''
    proof = historical_credit(rid[7:], context.get('track_id'), context.get('track_title'),
                              context.get('date'), artist, albumartist)
    if not proof:
        return context
    return {**context, 'history':proof, 'catalog_artist':artist, 'catalog_albumartist':albumartist,
            'track_artist_credit':proof['artist'], 'album_artist_credit':proof['albumartist'],
            'track_artist_aliases':list(dict.fromkeys([*(context.get('track_artist_aliases') or []),artist]))}


def options(context, preference):
    """Offer the original catalog credit without changing the saved evidence."""
    proof = context.get('history')
    if not proof or context.get('store_variant'):
        return [context]
    raw = context['catalog_artist']
    aa = context['catalog_albumartist']
    if (raw, aa) == (proof['artist'], proof['albumartist']):
        return [context]
    store = {**context, 'store_variant':True, 'track_artist_credit':raw,
             'album_artist_credit':aa, 'track_artist_aliases':[proof['artist']]}
    if preference in (None, 'ask'):
        return [context, store]
    # Current spelling does not imply adding another participant.
    if preference == 'current' and members(raw) == members(proof['artist']) and members(aa) == members(proof['albumartist']):
        return [store]
    return [context]
