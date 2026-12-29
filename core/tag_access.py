# SPDX-License-Identifier: GPL-2.0-or-later
"""The same field mapping for reading, writing and verifying supported containers."""
from mutagen.id3 import ID3, Frames, TXXX
from core.extra_tags import configure_extra_tags

configure_extra_tags()

ID3_FIELDS = {'label':'TXXX:LABEL', 'artist':'TPE1', 'title':'TIT2', 'album':'TALB',
              'albumartist':'TPE2', 'date':'TDRC', 'tracknumber':'TRCK',
              'discnumber':'TPOS', 'genre':'TCON', 'remixer':'TPE4'}
SUPPORTED_EXTENSIONS = {'.mp3','.flac','.ogg','.opus','.m4a','.mp4','.wav','.aiff','.aif'}


CREDIT_FIELDS = frozenset(('artist','albumartist','remixer'))


def credit_parts(text):
    if not text:
        return []
    if '&' in text and ';' in text:
        from core.local_cleanup import decode_html_entities
        text = decode_html_entities(text)
    parts = [part.strip() for part in text.split(';')]
    if not all(parts):
        raise ValueError('Между разделителями исполнителей должно быть имя.')
    return parts


def display_values(field, values):
    if field in CREDIT_FIELDS:
        return '; '.join(str(v) for v in values if str(v))
    return str(values[0]) if values else ''


def read_values(audio, field):
    if audio is None or audio.tags is None:
        return []
    if isinstance(audio.tags, ID3):
        frame = audio.tags.get(ID3_FIELDS.get(field, field))
        return [str(v) for v in getattr(frame, 'text', [])]
    values = audio.tags.get(field, []) or []
    return [str(v) for v in ([values] if isinstance(values, str) else values)]


def read_value(audio, field):
    return display_values(field, read_values(audio, field))


def write_value(audio, field, value):
    if field == 'label':
        if len(read_values(audio, field)) > 1:
            raise ValueError('У релиза несколько лейблов. Значения сохранены без изменений.')
        if isinstance(audio.tags, ID3):
            audio.tags.pop('TXXX:LABEL', None)
            if value:
                audio.tags.add(TXXX(encoding=3, desc='LABEL', text=[value]))
            return
    values = credit_parts(value) if field in CREDIT_FIELDS else [value]
    if isinstance(audio.tags, ID3):
        frame_id = ID3_FIELDS[field]
        audio.tags.delall(frame_id)
        if value:
            audio.tags.add(Frames[frame_id](encoding=3, text=values))
    elif value:
        audio[field] = values
    elif field in audio:
        del audio[field]
