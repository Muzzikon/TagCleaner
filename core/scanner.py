from pathlib import Path
from mutagen import File
from mutagen.easyid3 import EasyID3
from mutagen.easymp4 import EasyMP4Tags
from mutagen.id3 import ID3FileType
from mutagen.mp4 import MP4
from core.tag_access import read_value, display_values
from core.cache_utils import file_signature
from core.tag_policy import (
    analyze_raw_tags,
)


AUDIO_EXTENSIONS = {
    ".mp3",
    ".flac",
    ".m4a",
    ".mp4",
    ".ogg",
    ".opus",
    ".wav",
    ".aiff",
    ".aif",
}


BINARY_TAG_PREFIXES = {
    "APIC",
    "PIC",
    "covr",
    "metadata_block_picture",
    "coverart",
}


def _stringify_tag_value(
    value,
):
    """
    Приводит значение Mutagen-тега
    к обычному списку строк.

    Бинарные картинки сюда не должны попадать.
    """

    if value is None:
        return []

    if hasattr(
        value,
        "text",
    ):
        text = value.text

        if isinstance(
            text,
            (list, tuple),
        ):
            return [
                str(item)
                for item in text
            ]

        return [
            str(text)
        ]

    if isinstance(
        value,
        (list, tuple),
    ):
        result = []

        for item in value:
            if isinstance(
                item,
                bytes,
            ):
                continue

            result.append(
                str(item)
            )

        return result

    if isinstance(
        value,
        bytes,
    ):
        return []

    return [
        str(value)
    ]


def _is_binary_tag(
    key,
    value,
):
    key_text = str(key)

    for prefix in (
        BINARY_TAG_PREFIXES
    ):
        if key_text.startswith(
            prefix
        ):
            return True

    if isinstance(
        value,
        bytes,
    ):
        return True

    return False


def extract_raw_tags(
    path,
    *,
    raw_audio=None,
):
    """
    Читает ВСЕ доступные текстовые теги,
    а не только easy=True поля.

    Возвращает:
    {
        "TIT2": ["Track"],
        "COMM::eng": ["..."],
        "TPOS": ["1/2"],
        ...
    }
    """

    if raw_audio is None:
        raw_audio = File(path, easy=False)

    if (
        raw_audio is None
        or raw_audio.tags is None
    ):
        # Файл без тегов — нормальный вход для TagCleaner.
        # Раньше здесь был рекурсивный вызов extract_raw_tags(),
        # из-за которого полностью нетегированный файл уходил
        # в бесконечную рекурсию вместо возврата пустого набора.
        return {}

    result = {}

    for key, value in (
        raw_audio.tags.items()
    ):
        if _is_binary_tag(
            key,
            value,
        ):
            continue

        values = (
            _stringify_tag_value(
                value
            )
        )

        if not values:
            continue

        result[
            str(key)
        ] = values

    return result


def first(tags, *names):
    if not tags:
        return None

    for name in names:
        value = tags.get(name)

        if value:
            if isinstance(value, list):
                return str(value[0])

            return str(value)

    return None


def _scan_value(audio, field, getters):
    # Mutagen's easy getters work on the already parsed raw tags. Their date,
    # genre, number and freeform mappings remain identical to easy=True.
    if getters is None:
        return read_value(audio, field)
    getter = getters.get(field)
    if getter is None or audio.tags is None:
        return ''
    try:
        values = getter(audio.tags, field)
    except KeyError:
        return ''
    if isinstance(values, str):
        values = [values]
    return display_values(field, values)


def scan_file(file_path, *, raw_audio=None, return_audio=False):
    path = Path(file_path)

    if not path.exists():
        raise FileNotFoundError(f"Файл не найден: {path}")

    if not path.is_file():
        raise ValueError(f"Ожидался файл: {path}")

    before = file_signature(path)
    audio = raw_audio if raw_audio is not None else File(path, easy=False)

    if audio is None:
        raise ValueError("Формат файла не поддерживается")

    getters = None
    if isinstance(audio, ID3FileType):
        getters = EasyID3.Get
    elif isinstance(audio, MP4):
        getters = EasyMP4Tags.Get
    from core.extra_tags import edition_ids
    raw_tags = extract_raw_tags(path, raw_audio=audio)
    # Freeform MP4 atoms are bytes, so extract_raw_tags intentionally skips them.
    # Recover the decoded text list for the multi-value overwrite guard.
    if isinstance(audio, MP4) and audio.tags is not None:
        getter = EasyMP4Tags.Get.get('remixer')
        if getter:
            try:
                remixers = getter(audio.tags, 'remixer')
            except KeyError:
                remixers = []
            if len(remixers) > 1:
                raw_tags['----:com.apple.iTunes:REMIXER'] = list(remixers)
    date = _scan_value(audio, "date", getters)
    if not date:
        if getters is None:
            date = first(audio.tags or {}, "year")
        else:
            date = _scan_value(audio, "year", getters) or None

    tag_findings = analyze_raw_tags(
        raw_tags
    )

    info = {
        "path": str(path),
        "file": path.name,
        "extension": path.suffix.lower(),

        "artist": _scan_value(audio, "artist", getters),
        "title": _scan_value(audio, "title", getters),
        "album": _scan_value(audio, "album", getters),
        "albumartist": _scan_value(audio, "albumartist", getters),
        "date": date,
        "tracknumber": _scan_value(audio, "tracknumber", getters),
        "discnumber": _scan_value(audio, "discnumber", getters),
        "genre": _scan_value(audio, "genre", getters),
        "label": _scan_value(audio, "label", getters),
        "remixer": _scan_value(audio, "remixer", getters),

        "_credits_read": True,
        "raw_tags": raw_tags,
        "_edition_ids": edition_ids(audio.tags),
        "tag_findings": tag_findings,

        "duration": None,
        "bitrate": None,
    }

    if audio.info:
        length = getattr(audio.info, "length", None)
        bitrate = getattr(audio.info, "bitrate", None)

        if length is not None:
            info["duration"] = round(length, 2)

        if bitrate is not None:
            info["bitrate"] = round(bitrate / 1000)

    if file_signature(path) != before:
        raise RuntimeError('Файл изменился во время чтения тегов; анализ нужно повторить.')
    info['analysis_file_signature'] = before
    return (info, audio) if return_audio else info


def find_audio_files(input_path):
    path = Path(input_path)

    if not path.exists():
        raise FileNotFoundError(f"Путь не найден: {path}")

    if path.is_file():
        if path.suffix.lower() not in AUDIO_EXTENSIONS:
            raise ValueError("Это не поддерживаемый аудиофайл")

        return [path]

    files = []

    for file in path.rglob("*"):
        if file.suffix.lower() in AUDIO_EXTENSIONS and '.tagcleaner-trash' not in [p.casefold() for p in file.parts] and file.is_file():
            files.append(file)

    return sorted(files)
