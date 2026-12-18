"""Mutagen bridge for Android documents. The caller keeps descriptors open."""
import hashlib
import io
import json
import os
import shutil
import stat
import tempfile
from functools import partial
from pathlib import Path

from mutagen import File
from mutagen.id3 import ID3
from mutagen.mp4 import MP4

from core.cover_tags import pictures, set_front_cover
from core.filename_rules import suggested_filename, validate_filename
from core.local_cleanup import clean_local_text
from core.naming import canonical_album_name, canonical_artist_credit, canonical_artist_name, canonical_track_title
from core.tag_access import SUPPORTED_EXTENSIONS, read_value, read_values, write_value

FIELDS = ('title', 'artist', 'album', 'albumartist', 'date', 'tracknumber', 'discnumber', 'remixer')
BUFFER_SIZE = 256 * 1024


class NamedReader(io.BufferedReader):
    def __init__(self, descriptor, name):
        super().__init__(io.FileIO(os.dup(descriptor), 'rb'))
        self.document_name = name

    @property
    def name(self):
        return self.document_name


def signature(descriptor):
    info = os.fstat(descriptor)
    if not stat.S_ISREG(info.st_mode):
        raise ValueError('Хранилище не предоставило обычный аудиофайл. Скопируйте трек в папку «Музыка».')
    return (info.st_dev, info.st_ino, info.st_size, info.st_mtime_ns, info.st_ctime_ns)


def check_signature(descriptor, expected):
    if describe(descriptor) != expected:
        raise ValueError('Файл изменился. Выберите «Перечитать файл» в меню перед записью.')


def describe(descriptor):
    return json.dumps(signature(descriptor))


def open_audio(source, easy=False):
    if not isinstance(source, Path):
        source.seek(0)
    audio = File(source, easy=easy)
    if audio is None:
        raise ValueError('Не удалось прочитать формат аудиофайла.')
    return audio


def fields(audio):
    return {field: read_value(audio, field) for field in FIELDS}


def inspect(descriptor, name, artwork_path='', known_artwork=''):
    expected = signature(descriptor)
    with NamedReader(descriptor, name) as reader:
        audio = open_audio(reader)
        cover = next(iter(pictures(audio)), b'')
        details = fields(open_audio(reader, easy=True) if isinstance(audio, MP4) else audio)
        duration = getattr(audio.info, 'length', 0)
    if expected != signature(descriptor):
        raise ValueError('Файл изменился во время чтения.')
    cover_digest = hashlib.sha256(cover).hexdigest() if artwork_path and cover else ''
    if cover_digest and cover_digest != known_artwork:
        Path(artwork_path).write_bytes(cover)
    return json.dumps({'tags': details, 'duration': duration, 'cover': bool(cover),
                       'cover_digest': cover_digest, 'signature': json.dumps(expected),
                       'modified': expected[3] // 1_000_000})


def cleanup(values):
    def format_value(name, value):
        if name == 'title':
            return canonical_track_title(clean_local_text(value))
        if name == 'album':
            return canonical_album_name(clean_local_text(value))
        if name in ('artist', 'albumartist', 'remixer'):
            return canonical_artist_name(canonical_artist_credit(clean_local_text(value)))
        return value

    return json.dumps({name: format_value(name, value) for name, value in json.loads(values).items()})


def rename_suggestion(filename, values):
    tags = json.loads(values)
    if not tags.get('artist', '').strip() or not tags.get('title', '').strip():
        raise ValueError('В записанных тегах не хватает исполнителя или названия.')
    suggested = Path(suggested_filename({**tags, 'path': filename}))
    stem, suffix = suggested.stem, suggested.suffix
    while len((stem + suffix).encode('utf-8')) > 255:
        stem = stem[:-1]
    return check_filename(filename, stem.rstrip(' .') + suffix)


def check_filename(original, name):
    if len(name.encode('utf-8')) > 255:
        raise ValueError('Имя файла слишком длинное для хранилища Android.')
    return validate_filename(name, Path(original).suffix)


def backup_path(directory, uri):
    return Path(directory) / (hashlib.sha256(uri.encode()).hexdigest() + '.bak')


def copy_original(descriptor, name, destination):
    with NamedReader(descriptor, name) as source, destination.open('wb') as target:
        source.seek(0)
        shutil.copyfileobj(source, target, BUFFER_SIZE)
        target.flush()
        os.fsync(target.fileno())


def check_write_target(reader, writer, original):
    # Some document providers expose a different inode for read and write access.
    if os.path.samestat(os.fstat(reader), os.fstat(writer)):
        return
    with original.open('rb') as source, NamedReader(writer, str(original)) as target:
        target.seek(0)
        if hashlib.file_digest(source, 'sha256').digest() == hashlib.file_digest(target, 'sha256').digest():
            return
    raise ValueError('Хранилище открыло для записи другую версию файла. Используйте «Сохранить копию».')


def edit_copy(path, updates, artwork_path, mime, width, height):
    audio = open_audio(path)
    easy = open_audio(path, easy=True) if isinstance(audio, MP4) else audio
    original_cover = pictures(audio)
    original_tags = {key: read_values(easy, key) for key in FIELDS}
    changed = {key: value for key, value in updates.items()
               if key in FIELDS and read_value(easy, key) != value}
    blob = Path(artwork_path).read_bytes() if artwork_path else b''
    if changed:
        if easy.tags is None:
            easy.add_tags()
        for field, value in changed.items():
            write_value(easy, field, value)
        save_audio(easy, path)
    if blob and original_cover[:1] != [blob]:
        audio = open_audio(path)
        set_front_cover(audio, blob, mime, width, height)
        save_audio(audio, path)

    audio = open_audio(path)
    easy = open_audio(path, easy=True) if isinstance(audio, MP4) else audio
    for field, old in original_tags.items():
        if field in changed:
            valid = read_value(easy, field) == changed[field]
        else:
            valid = read_values(easy, field) == old
        if not valid:
            raise ValueError(f'Тег «{field}» не прошёл проверку после записи. Проверьте его формат.')
    covers = pictures(audio)
    if (blob and covers[:1] != [blob]) or (not blob and covers != original_cover):
        raise ValueError('Обложка не прошла проверку после записи.')
    return bool(changed or (blob and original_cover[:1] != [blob]))


def save_audio(audio, path):
    if isinstance(audio.tags, ID3) and audio.tags.version[:2] == (2, 3):
        audio.save(path, v2_version=3, v23_sep=None)
    else:
        audio.save(path)


def write_contents(descriptor, staged):
    expected_hash = hashlib.sha256()
    with staged.open('rb') as source, io.FileIO(os.dup(descriptor), 'rb+') as target:
        target.seek(0)
        for chunk in iter(lambda: source.read(BUFFER_SIZE), b''):
            expected_hash.update(chunk)
            remaining = memoryview(chunk)
            while remaining:
                written = target.write(remaining)
                if not written:
                    raise OSError('Хранилище прервало запись файла.')
                remaining = remaining[written:]
        target.truncate()
        os.fsync(target.fileno())
        target.seek(0)
        if hashlib.file_digest(target, 'sha256').digest() != expected_hash.digest():
            raise OSError('Записанный файл не совпал с проверенной копией.')


def restore_times(descriptor, times):
    os.utime(descriptor, ns=times)
    if os.fstat(descriptor).st_mtime_ns != times[1]:
        raise OSError('Хранилище изменило дату файла.')


def shared_document_path(reader, writer):
    read_path = os.readlink(f'/proc/self/fd/{reader}')
    if not read_path.startswith('/storage/') or os.readlink(f'/proc/self/fd/{writer}') != read_path:
        raise OSError('Хранилище не предоставило локальный путь к выбранному файлу.')
    return read_path


def local_document_path(reader, writer):
    # A DocumentsProvider can expose different views of the same selected file.
    path = shared_document_path(reader, writer)
    path_stat = os.stat(path, follow_symlinks=False)
    if not (os.path.samestat(path_stat, os.fstat(writer)) or os.path.samestat(path_stat, os.fstat(reader))):
        raise OSError('Путь больше не указывает на выбранный файл.')
    return path


def restore_local_mtime(reader, writer, path, times):
    if local_document_path(reader, writer) != path:
        raise OSError('Путь к выбранному файлу изменился.')
    os.utime(path, ns=times, follow_symlinks=False)
    if (local_document_path(reader, writer) != path
            or os.fstat(reader).st_mtime_ns != times[1] or os.fstat(writer).st_mtime_ns != times[1]):
        raise OSError('Время изменения выбранного файла не прошло проверку.')


def can_restore_times(set_times, times):
    try:
        set_times(times)
    except OSError:
        return False
    return True


def timestamp_setter(reader, writer, times, local_access):
    via_descriptor = partial(restore_times, writer)
    if can_restore_times(via_descriptor, times):
        return via_descriptor
    if local_access is not None:
        try:
            path = local_document_path(reader, writer)
        except OSError:
            return None
        via_path = partial(restore_local_mtime, reader, writer, path)
        if can_restore_times(via_path, times):
            return via_path
        if local_access.grantEquivalentAccess() and can_restore_times(via_path, times):
            return via_path
    return None


def timestamp_blocked(reader, writer, local_access):
    if local_access is not None and local_access.canRequestAccess():
        try:
            shared_document_path(reader, writer)
        except OSError:
            pass
        else:
            return 'ACCESS_REQUIRED'
    return 'DATE_BLOCKED'


def order_timestamp(reader, writer, expected, target, local_access):
    check_signature(reader, expected)
    original = os.fstat(reader)
    destination = os.fstat(writer)
    if not os.path.samestat(original, destination):
        if local_access is None:
            raise ValueError('Хранилище открыло для записи другой файл.')
        shared_document_path(reader, writer)
        if (original.st_size, original.st_mtime_ns) != (destination.st_size, destination.st_mtime_ns):
            raise ValueError('Хранилище открыло для записи другую версию файла.')
    times = (original.st_atime_ns, original.st_mtime_ns)
    set_times = timestamp_setter(reader, writer, times, local_access)
    if set_times is None:
        return timestamp_blocked(reader, writer, local_access)
    if target != times[1]:
        try:
            set_times((times[0], target))
            os.fsync(writer)
            if os.fstat(reader).st_mtime_ns != target:
                raise OSError('Новое время изменения не прошло проверку.')
        except OSError:
            set_times(times)
            raise
    return 'UPDATED'


def write_with_times(descriptor, staged, set_times, times):
    write_contents(descriptor, staged)
    set_times(times)
    os.fsync(descriptor)
    if os.fstat(descriptor).st_mtime_ns != times[1]:
        raise OSError('Хранилище изменило дату файла после записи.')


def commit(descriptor, staged, original, set_times, times, failure_message):
    try:
        write_with_times(descriptor, staged, set_times, times)
    except Exception as error:
        try:
            write_with_times(descriptor, original, set_times, times)
        except Exception as rollback:
            raise OSError(failure_message) from rollback
        raise OSError('Запись отменена. Данные и время изменения восстановлены.') from error


def save_copy(source, reader, writer, staged, times, local_access):
    source_info = os.fstat(source)
    for descriptor in (reader, writer):
        info = os.fstat(descriptor)
        if os.path.samestat(source_info, info) or info.st_size != 0:
            raise ValueError('Выберите новый пустой файл для копии трека.')
    set_times = timestamp_setter(reader, writer, times, local_access)
    if set_times is None:
        return timestamp_blocked(reader, writer, local_access)
    if os.fstat(writer).st_size != 0:
        raise ValueError('Файл копии изменился во время подготовки записи.')
    empty = staged.with_name('empty')
    empty.touch(exist_ok=False)
    commit(writer, staged, empty, set_times, times, 'Запись копии прервана. Проверьте незавершённый файл.')
    return 'COPIED'


def edit(descriptor, name, expected, updates, artwork_path, mime, width, height,
         work_dir, backup_dir, uri, output_descriptor=-1, write_descriptor=-1, local_access=None):
    suffix = Path(name).suffix.lower()
    if suffix not in SUPPORTED_EXTENSIONS:
        raise ValueError('Формат не поддерживается.')
    check_signature(descriptor, expected)
    writer = descriptor if write_descriptor == -1 else write_descriptor
    target_signature = signature(writer) if output_descriptor == -1 else None
    timestamps = os.fstat(descriptor)
    times = (timestamps.st_atime_ns, timestamps.st_mtime_ns)
    backup = backup_path(backup_dir, uri)
    values = json.loads(updates)
    if output_descriptor == -1 and not values and not artwork_path:
        return 'UNCHANGED'
    # The original backup is copied once from the document provider. The working
    # copy is then made from private storage, avoiding a second slow SAF read.
    with tempfile.TemporaryDirectory(dir=work_dir) as directory:
        staged = Path(directory) / ('audio' + suffix)
        if output_descriptor != -1:
            copy_original(descriptor, name, staged)
            edit_copy(staged, values, artwork_path, mime, width, height)
            check_signature(descriptor, expected)
            return save_copy(descriptor, output_descriptor, writer, staged, times, local_access)
        with tempfile.TemporaryDirectory(dir=backup_dir, prefix='staging-') as backup_stage:
            original = Path(backup_stage) / 'original'
            copy_original(descriptor, name, original)
            check_signature(descriptor, expected)
            shutil.copyfile(original, staged)
            changed = edit_copy(staged, values, artwork_path, mime, width, height)
            check_signature(descriptor, expected)
            if not changed:
                return 'UNCHANGED'
            os.utime(original, ns=times)
            check_write_target(descriptor, writer, original)
            check_signature(descriptor, expected)
            if signature(writer) != target_signature:
                raise ValueError('Файл изменился во время подготовки записи. Выберите «Перечитать файл» в меню.')
            set_times = timestamp_setter(descriptor, writer, times, local_access)
            if set_times is None:
                return timestamp_blocked(descriptor, writer, local_access)
            os.replace(original, backup)
        commit(writer, staged, backup, set_times, times,
               'Запись прервана. Оригинал сохранён в резервной копии.')
    return 'UPDATED'


def restore(descriptor, name, expected, work_dir, backup_dir, uri, write_descriptor=-1, local_access=None):
    original = backup_path(backup_dir, uri)
    check_signature(descriptor, expected)
    if not original.is_file():
        raise FileNotFoundError('Резервная копия трека недоступна.')
    writer = descriptor if write_descriptor == -1 else write_descriptor
    target_signature = signature(writer)
    current_stat = os.fstat(descriptor)
    current_times = (current_stat.st_atime_ns, current_stat.st_mtime_ns)
    with tempfile.TemporaryDirectory(dir=work_dir) as directory:
        current = Path(directory) / 'current'
        copy_original(descriptor, name, current)
        check_write_target(descriptor, writer, current)
        check_signature(descriptor, expected)
        if signature(writer) != target_signature:
            raise ValueError('Файл изменился во время подготовки восстановления. Выберите «Перечитать файл» в меню.')
        set_times = timestamp_setter(descriptor, writer, current_times, local_access)
        if set_times is None:
            return timestamp_blocked(descriptor, writer, local_access)
        commit(writer, original, current, set_times, current_times,
               'Восстановление прервано. Оригинал сохранён в резервной копии.')
    return 'UPDATED'
