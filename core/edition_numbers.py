# SPDX-License-Identifier: GPL-2.0-or-later
"""Position evidence shared by the desktop and Android edition pickers."""


def edition_review(local, selected, *, later=False, types=()):
    """Explain edition differences without deciding which release the user owns."""
    import re
    notes = []
    missing = [label for key, label in (('tracknumber', 'трек'), ('discnumber', 'диск')) if not selected.get(key)]
    if missing:
        notes.append('Нет полной нумерации (' + ', '.join(missing) + '). Эти поля останутся без изменений. Проверьте треклист.')
    title = selected.get('album') or ''
    if later:
        notes.append('Более позднее издание. Будет использована дата этого выпуска.')
    if 'Compilation' in types or (selected.get('albumartist') or '').casefold() == 'various artists':
        notes.append('Сборник. Проверьте, нужен ли именно этот выпуск.')
    elif re.search(r'(?i)\b(deluxe|expanded|remaster(?:ed)?|anniversary)\b', title):
        notes.append('Специальное издание. Сверьте дату и треклист.')
    elif 'Remix' in types or re.search(r'(?i)\b(remixes|remixed)\b', title):
        notes.append('Релиз ремиксов. Проверьте версию трека.')
    if re.search(r'(?i)(?:\s+(?:[-–—]\s*)?(?:EP|Single|\(EP\)|\(Single\))){2,}$', title):
        notes.append('Повторяется обозначение релиза. Проверьте, входит ли оно в название.')
    different = []
    for key, label in [('tracknumber','трек'), ('discnumber','диск')]:
        old = str(local.get(key) or '').split('/')
        new = str(selected.get(key) or '').split('/')
        if any(positive(a) and positive(b) and positive(a) != positive(b) for a,b in zip(old,new)):
            different.append(label)
    if different:
        notes.append('Нумерация отличается от файла (' + ', '.join(different) + ').')
    return ' '.join(notes)


def positive(value):
    text = str(value).strip()
    return int(text) if text.isascii() and text.isdigit() and len(text) <= 5 else 0


def pair(index, total):
    index, total = positive(index), positive(total)
    return f'{index}/{total}' if 0 < index <= total else ''


def numbers(context):
    track = pair(context.get('track_position') or context.get('track_number'), context.get('track_total'))
    disc = pair(context.get('disc_number'), context.get('disc_total'))
    return {'tracknumber': track, 'discnumber': disc}


def facts(track, count, disc, discs):
    return dict(track_number=str(positive(track) or ''), track_total=positive(count) or None,
                disc_number=positive(disc) or None, disc_total=positive(discs) or None)


def store_positions(provider, album, song, rows):
    """A collection count is never a denominator for a multi-disc track."""
    if provider not in ('apple', 'deezer'):
        return {}
    apple = provider == 'apple'
    tid, pos, disk = ('trackId', 'trackNumber', 'discNumber') if apple else ('id', 'track_position', 'disk_number')
    album_id = album.get('collectionId' if apple else 'id')
    song_album = song.get('collectionId') if apple else (song.get('album') or {}).get('id')
    if not album_id or str(song_album) != str(album_id) or not song.get(tid):
        return {}
    count = positive(album.get('trackCount' if apple else 'nb_tracks'))
    track, disc = positive(song.get(pos)), positive(song.get(disk))
    discs = positive(song.get('discCount')) if apple else 0
    if apple and count == 1 and positive(song.get('trackCount')) > 1:
        return {}
    if apple and discs == 1 and disc == 1:
        reported = positive(song.get('trackCount'))
        if count and reported and reported != count:
            return facts(track, None, disc, discs)
        return facts(track, count or reported, disc, discs)
    if count == 1 and track in (0, 1) and disc in (0, 1) and discs in (0, 1):
        return facts(1, 1, 1, 1)
    partial = facts(track, None, disc, discs)
    if apple:
        rows = [r for r in rows if r.get('kind') == 'song' and str(r.get('collectionId')) == str(album_id)]
    if not count or len(rows) != count:
        return partial
    positions = {}
    ids = set()
    selected = None
    for row in rows:
        d, n, key = positive(row.get(disk)), positive(row.get(pos)), str(row.get(tid) or '')
        if not key or key in ids or not d or not n or n in positions.setdefault(d, set()):
            return partial
        if apple and positive(row.get('discCount')) not in (0, discs):
            return partial
        if not apple and (row.get('album') or {}).get('id') and str(row['album']['id']) != str(album_id):
            return partial
        ids.add(key)
        positions[d].add(n)
        if key == str(song[tid]):
            selected = d, n
    if not selected or (disc and disc != selected[0]) or (track and track != selected[1]):
        return {}
    if (discs and discs != len(positions)) or max(positions) != len(positions):
        return partial
    if any(max(ns) != len(ns) for ns in positions.values()):
        return partial
    disc, track = selected
    return facts(track, len(positions[disc]), disc, len(positions))


def brainz_positions(release, recording_id):
    media = release.get('media') or []
    matches = []
    for medium in media:
        tracks = medium.get('tracks', medium.get('track')) or []
        for track in tracks:
            if (track.get('recording') or {}).get('id') == recording_id:
                matches.append((medium, track, tracks))
    if len(matches) != 1:
        return {}
    medium, track, tracks = matches[0]
    discs = len(media)
    if {positive(m.get('position')) for m in media} != set(range(1, discs + 1)):
        return {}
    count = positive(medium.get('track-count'))
    positions = {positive(t.get('position')) for t in tracks}
    if len(positions) != len(tracks) or 0 in positions or max(positions) > count:
        count = None
    return facts(track.get('position'), count, medium.get('position'), discs)
