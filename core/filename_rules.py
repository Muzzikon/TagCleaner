# SPDX-License-Identifier: GPL-2.0-or-later
"""Portable file-name validation and suggestions for TagCleaner."""
import re
from pathlib import Path

_INVALID = re.compile(r'[<>:"/\\|?*\x00-\x1f]')
_RESERVED = re.compile(r'^(CON|PRN|AUX|NUL|CONIN\$|CONOUT\$|COM[1-9¹²³]|LPT[1-9¹²³])$', re.I)
_FILENAME_COLON = '\uff1a'
_FILENAME_QUESTION = '\uff1f'


def validate_filename(name, suffix):
    if not isinstance(name, str) or not name or name != name.strip():
        raise ValueError('Введите имя файла без пробелов по краям.')
    name.encode('utf-8', errors='strict')
    if _INVALID.search(name) or name.endswith('.') or name in ('.', '..'):
        raise ValueError('Имя содержит запрещённые Windows символы: < > : " / \\ | ? * или точку в конце. В имени файла вместо : и ? можно использовать ： и ？. В аудиотегах оставьте обычные : и ?.')
    if _RESERVED.fullmatch(name.split('.')[0].rstrip(' ')):
        raise ValueError('Это имя зарезервировано Windows.')
    if len(name.encode('utf-16-le')) // 2 > 255:
        raise ValueError('Имя файла слишком длинное (максимум 255 символов UTF-16).')
    if Path(name).suffix.casefold() != suffix.casefold():
        raise ValueError('Расширение аудиофайла менять нельзя: сохраните '+suffix)
    return name


def suggested_filename(data):
    """Use saved tags only, not uncertain recognition proposals or draft values."""
    artist = str(data.get('artist') or '').strip()
    title = str(data.get('title') or '').strip()
    source = Path(data['path'])
    if not artist or not title:
        return source.name
    # Separate an act's own ampersand from the collaboration join.
    band = r'Dodge & Fuski'
    other = r'[^,;&]+'
    pair = re.fullmatch(rf'({band})\s*(?:,|&)\s*({other})|({other})\s*(?:,|&)\s*({band})', artist, re.I)
    if pair:
        artist = ' x '.join(part.strip() for part in pair.groups() if part)
    # Fullwidth lookalikes are filename-only substitutes, never tag values.
    replacements = {':':_FILENAME_COLON, '?':_FILENAME_QUESTION}
    stem = _INVALID.sub(lambda match: replacements.get(match.group(0), '_'),
                        artist+' - '+title).strip(' .')
    stem = re.sub(_FILENAME_COLON+r'\s+', _FILENAME_COLON, stem)
    if _RESERVED.fullmatch(stem.split('.')[0].rstrip(' ')):
        stem = '_'+stem
    # Truncate by UTF-16 units without splitting an astral character.
    budget = 255-len(source.suffix.encode('utf-16-le'))//2
    while len(stem.encode('utf-16-le'))//2 > budget:
        stem = stem[:-1]
    stem = stem.rstrip(' .')
    return validate_filename(stem+source.suffix, source.suffix)
