# SPDX-License-Identifier: GPL-2.0-or-later
"""Read-only, offline checks shared by the Windows and Android library views."""
from collections import defaultdict
import hashlib
import json
import os
from pathlib import Path
import re
import tempfile
import threading
import unicodedata

from core.artist_history import PROJECTS, INDEX, key
from core.naming import GROUP_NAMES, canonical_artist_credit, split_credit_entities
from core.verified_spellings import artist_credit

LABELS = {
    'audio':'Звучание и теги', 'edition':'Издание и треклист',
    'split':'Возможно, разделена группа', 'joined':'Возможно, объединены артисты',
    'duplicate':'Повтор имени', 'collab':'Оформление коллаборации',
    'spelling':'Варианты имени', 'alias':'Связанные имена и проекты',
    'album':'Названия альбомов', 'number':'Нумерация', 'cover':'Обложки',
}
FIELDS = ('artist','albumartist','remixer')
ROLES = ('Исполнитель','Исполнитель альбома','Ремиксер')
SUFFIX = re.compile(r'(?i)(?:\s+(?:[-–—]\s*)?(?:EP|Single|\(EP\)|\(Single\)))+$')
LOCK = threading.Lock()


def digest(*values):
    return hashlib.sha256(json.dumps(values, sort_keys=True, ensure_ascii=False,
                                     default=str).encode()).hexdigest()


def decisions(path, ids=(), restore=False):
    """Only store opaque evidence keys. A new member of a group needs its own review."""
    path = Path(path)
    with LOCK:
        try:
            saved = set(json.loads(path.read_text(encoding='utf8')))
        except FileNotFoundError:
            saved = set()
        if ids:
            if restore:
                saved.difference_update(ids)
            else:
                saved.update(ids)
            path.parent.mkdir(parents=True, exist_ok=True)
            with tempfile.NamedTemporaryFile('w',dir=path.parent,delete=False) as f:
                json.dump(sorted(saved), f)
            try:
                os.replace(f.name,path)
            finally:
                Path(f.name).unlink(missing_ok=True)
        return saved


def norm(text):
    return ' '.join(re.findall(r'[^\W_]+', unicodedata.normalize('NFKC',str(text or '')).casefold()))


def position(value):
    m = re.fullmatch(r'([0-9]{1,5})(?:/([0-9]{1,5}))?',str(value or '').strip())
    if not m:
        return 0,0
    return int(m[1]), int(m[2] or 0)


def album_scope(family):
    artist, title, year, discs, tracks = family
    details = [year, f'дисков {discs}' if discs else '', f'треков {tracks}' if tracks else '']
    return ' · '.join(filter(None, [f'{artist} — {title}', *details]))


def inspect_library(rows, saved=(), show_saved=False):
    buckets = {}
    names, projects, albums, slots = (defaultdict(dict) for _ in range(4))
    checked = hidden = 0
    affected = set()
    ids = [digest('review-1', r['path'], r.get('signature')) for r in rows]

    def add(i, kind, scope, explanation, source='Теги файла'):
        nonlocal hidden
        token = digest(ids[i],kind,scope,explanation,source)
        reviewed = token in saved
        if reviewed:
            hidden += 1
        if reviewed != show_saved:
            return
        group = buckets.setdefault((kind,scope),{})
        entry = group.setdefault(i,dict(i=i, reasons=[], keys=[]))
        if token not in entry['keys']:
            entry['reasons'].append(f'{explanation} · {source}')
            entry['keys'].append(token)
        affected.add(i)

    for i,r in enumerate(rows):
        if r.get('error'):
            continue
        for field, role in zip(FIELDS,ROLES):
            raw = (r.get(field) or '').strip()
            if not raw:
                continue
            parts = split_credit_entities(raw)
            if re.search(r'(?i)\b(?:feat\.?|ft\.?|with)\s+',raw) and field=='artist':
                add(i,'collab','Роли гостей',f'{raw} · сверьте основного исполнителя и гостей с названием трека')
            if artist_credit(raw) != raw and raw.casefold().count('ghost') > 1:
                add(i,'duplicate',"Hi I'm Ghost",f'{role} · {raw}')
            elif len(set(map(key,parts))) < len(parts):
                add(i,'duplicate',raw,f'{role} · имя встречается несколько раз')
            for band in GROUP_NAMES:
                if '&' not in band:
                    continue
                a,b = band.split(' & ',1)
                if re.search(r'(?i)(?<!\w)'+re.escape(a)+r'\s*(?:[,;]|\bx\b|\band\b)\s*'+re.escape(b)+r'(?!\w)',raw):
                    add(i,'split',band,f'{role} · «{raw}» может обозначать один проект {band}')
            if ';' not in raw:
                rendered = canonical_artist_credit(raw)
                if rendered != raw and ('&' in raw or re.search(r'(?i)\s(?:x|ft\.?|vs)\s',raw)):
                    add(i,'collab',raw,f'{role} · возможное оформление «{rendered}»')
            for part in dict.fromkeys(parts):
                name = norm(part)
                if not name:
                    continue
                names[name].setdefault(part,set()).add(i)
                pid = INDEX.get(key(part))
                if pid:
                    owner = PROJECTS[pid].owner or 'two-kind-hypothesis'
                    projects[owner].setdefault(pid,set()).add(i)
        tn,tt = position(r.get('tracknumber'))
        dn,dt = position(r.get('discnumber'))
        for label,field,n,total in [('Трек','tracknumber',tn,tt),('Диск','discnumber',dn,dt)]:
            if not n or not total or n > total:
                value = r.get(field) or 'не указан'
                add(i,'number',label,f'{label} · {value}. Сверьте номер и общее количество с изданием.')
        album = (r.get('album') or '').strip()
        base = SUFFIX.sub('',album).strip()
        artist = key(r.get('albumartist') or r.get('artist'))
        if base and artist:
            family = (artist,key(base),str(r.get('date') or '')[:4],dt,tt if dt<=1 else 0)
            albums[family].setdefault(album,set()).add(i)
            if 0 < tn <= tt and 0 < dn <= dt and r.get('title'):
                slots[family,dn,tn].setdefault(norm(r['title']),set()).add(i)
        cover = r.get('cover') or {}
        if not cover.get('confirmed'):
            w,h = cover.get('width') or 0,cover.get('height') or 0
            if cover.get('missing'):
                add(i,'cover','Нет встроенной обложки','Изображение не найдено в файле')
            elif w and h and (min(w,h)<500 or max(w,h)>min(w,h)*1.12 or cover.get('low_detail')):
                why = 'мало деталей' if cover.get('low_detail') else 'низкое разрешение' if min(w,h)<500 else 'вытянутое изображение'
                add(i,'cover',why.capitalize(),f'{w} × {h} · {why}','Встроенная обложка')
        recognized = False
        for audio in r.get('audio') or []:
            if not audio.get('artist') or not audio.get('title'):
                continue
            recognized = True
            a = sorted(map(norm,split_credit_entities(audio['artist'])))
            b = sorted(map(norm,split_credit_entities(r.get('artist') or '')))
            if norm(audio['title'])!=norm(r.get('title')) or a!=b or audio.get('uncertain'):
                label = 'Фрагменты требуют сверки' if audio.get('uncertain') else 'Отличается от тегов'
                add(i,'audio',label,f"Распознано «{audio['artist']} — {audio['title']}»",audio['source'])
        checked += int(recognized)
        e = r.get('edition') or {}
        if e:
            scope = album_scope(family) if base and artist else album or 'Издание'
            source = e.get('source') or 'Выбранное издание'
            for field,label in [('date','Дата'),('tracknumber','Трек'),('discnumber','Диск'),('album','Альбом')]:
                value,current=e.get(field),r.get(field)
                if not value or not current:
                    continue
                if field=='album':
                    differs = key(SUFFIX.sub('',value)) != key(base)
                elif field=='date':
                    differs = str(value)[:len(str(current))] != str(current)[:len(str(value))]
                else:
                    differs = any(x and y and x!=y for x,y in zip(position(value),position(current)))
                if differs:
                    add(i,'edition',scope,f'{label} · в файле {current}, в издании {value}',source)
            if e.get('duration') and r.get('duration') and abs(float(e['duration'])-float(r['duration']))>5:
                add(i,'edition',scope,'Длительность отличается более чем на 5 секунд',source)

    for name, variants in names.items():
        if len(variants)>1:
            sample = ' / '.join(sorted(variants)[:6])
            for i in set().union(*variants.values()):
                add(i,'spelling',sample,'Сверьте регистр и знаки по выпуску. Возможны исторические варианты.','Сравнение библиотеки')
    for owner,variants in projects.items():
        if len(variants)>1:
            pair = ' / '.join(PROJECTS[p].names[0] for p in sorted(variants))
            why = 'Возможная смена написания. Связь требует подтверждения.' if owner=='two-kind-hypothesis' else 'Общий музыкант, разные проекты. Сверьте имя на выпуске.'
            for i in set().union(*variants.values()):
                add(i,'alias',pair,why,'Справочник проектов TagCleaner')
    # Only flag concatenation when BOTH independent names occur elsewhere.
    singles = {name for name,variants in names.items() if any(
        norm(rows[i].get('artist'))==name for indices in variants.values() for i in indices)}
    for name,variants in names.items():
        if len(name)<7 or ' ' in name:
            continue
        for cut in range(3,min(len(name)-2,80)):
            left,right=name[:cut],name[cut:]
            if left in singles and right in singles:
                for i in set().union(*variants.values()):
                    add(i,'joined',next(iter(variants)),f'В библиотеке встречаются отдельно «{left}» и «{right}». Проверьте границы имён.','Сравнение библиотеки')
                break
    for family,variants in albums.items():
        repeated = any(len(re.findall(r'(?i)\b(?:EP|Single)\b',a[len(SUFFIX.sub("",a)):]))>1 for a in variants)
        if len(variants)>1 or repeated:
            sample=' / '.join(sorted(variants)[:5])
            for i in set().union(*variants.values()):
                add(i,'album',album_scope(family),sample,'Названия альбомов')
    for (family,d,n),titles in slots.items():
        if len(titles)>1:
            for i in set().union(*titles.values()):
                add(i,'edition',album_scope(family),f'На диске {d} позицию {n} занимают разные треки. Возможны разные выпуски.','Сравнение треклистов')
    groups = []
    for (kind,scope),entries in buckets.items():
        members = list(entries.values())
        for member in members:
            row=rows[member['i']]
            member['title'] = ' — '.join(v for v in (row.get('artist'),row.get('title')) if v) or row.get('file') or 'Без названия'
            member['file'] = row.get('file') or ''
        groups.append(dict(kind=kind,label=LABELS[kind],scope=scope,members=members))
    groups.sort(key=lambda g:(list(LABELS).index(g['kind']),-len(g['members']),g['scope']))
    return dict(groups=groups,total=len(rows),affected=len(affected),checked=checked,hidden=hidden,
                skipped=sum(bool(r.get('error')) for r in rows),saved=show_saved)


def desktop_row(data):
    from core.edition_numbers import numbers
    row = {k:data.get(k) for k in (*FIELDS,'path','file','title','album','tracknumber','discnumber','date','duration','error')}
    row['signature'] = data.get('analysis_file_signature')
    cover = data.get('_ui_cover') or {}
    if cover:
        row['cover'] = dict(width=cover.get('width'),height=cover.get('height'),low_detail=cover.get('low_detail'),
                            confirmed=cover.get('manual_decision')=='confirmed' or cover.get('confirmed_embedded'),
                            missing=cover.get('status') in ('pending','not_found') and not cover.get('message') and not cover.get('width'))
    row['audio'] = []
    for field,label in (('shazam_identity','Shazam'),('acrcloud_identity','ACRCloud')):
        identity=data.get(field) or {}
        match=identity.get('best') or {}
        if match.get('artist') and match.get('title'):
            row['audio'].append(dict(artist=match['artist'],title=match['title'],source=label,
                                     uncertain=bool(identity.get('identity_ambiguous') or identity.get('verification_incomplete')
                                                    or identity.get('status')=='CONFLICT')))
    context = data.get('_ui_manual_release') or data.get('selected_release_context') or (data.get('release_context_selection') or {}).get('selected')
    if context:
        row['edition'] = dict(album=context.get('title'),date=context.get('date'),duration=context.get('duration'),
                              source=' · '.join(str(v) for v in (context.get('source'),context.get('release_id')) if v),
                              **numbers(context))
    return row
