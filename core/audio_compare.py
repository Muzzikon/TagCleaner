"""Local comparison of separate parts of two recordings using Chromaprint."""
import hashlib
import json
from functools import lru_cache
import math
import shutil
import struct
import subprocess
import tempfile
from pathlib import Path

from core.cache_utils import file_signature


def flag_duplicate_identities(records):
    """Use already computed fingerprints to flag conflicting names at library scale."""
    from core.identity_fusion import identities_match
    from core.track_diagnostics import apply_identity_write_guard

    groups = {}
    code = 'DUPLICATE_AUDIO_IDENTITY'
    def warning_state(row):
        return (tuple(item.get('message') for item in row.get('track_diagnostics') or []
                      if isinstance(item, dict) and item.get('code') == code),
                (row.get('change_plan') or {}).get('identity'))
    before = [warning_state(row) for row in records]
    for row in records:
        for field in ('track_diagnostics', 'issues'):
            if isinstance(row.get(field), list):
                row[field] = [item for item in row[field] if not isinstance(item, dict) or item.get('code') != code]
        fingerprint = row.get('fingerprint')
        try:
            duration = float(row.get('fingerprint_duration') or row.get('duration') or 0)
        except (ValueError, TypeError):
            continue
        if (row.get('analysis_file_signature') and not row.get('_ui_write_recheck_required')
                and isinstance(fingerprint, str) and len(fingerprint) > 24 and math.isfinite(duration) and duration >= 20
                and row.get('title') and not (row.get('fingerprint_decode') or {}).get('decode_partial')):
            groups.setdefault(fingerprint, []).append(row)
    for group in groups.values():
        if len(group) < 2:
            continue
        first = group[0]
        other = next((row for row in group[1:] if not identities_match(first, row)), None)
        if other is None:
            continue
        for row in group:
            contrary = other if identities_match(first, row) else first
            message = (f"Совпадает аудиоотпечаток файла «{contrary['file']}», но записанные названия или исполнители расходятся. "
                       'Сравните звучание прежде, чем подтвердить версию.')
            if not isinstance(row.get('track_diagnostics'), list):
                row['track_diagnostics'] = []
            if not isinstance(row.get('issues'), list):
                row['issues'] = []
            row.setdefault('track_diagnostics', []).append({'code':code, 'severity':'WARNING',
                'source':'Chromaprint', 'other_file':contrary['file'], 'message':message})
            row.setdefault('issues', []).append({'code':code, 'severity':'WARNING', 'message':message})
            apply_identity_write_guard(row)
    return [index for index, row in enumerate(records) if warning_state(row) != before[index]]


def _tools():
    ffmpeg = shutil.which('ffmpeg')
    if not ffmpeg:
        raise ValueError('Для сравнения звучания нужен FFmpeg. Запустите TagCleaner.cmd --setup-only.')
    result = subprocess.run([ffmpeg, '-hide_banner', '-muxers'], capture_output=True, timeout=15,
                            creationflags=getattr(subprocess, 'CREATE_NO_WINDOW', 0))
    if b'chromaprint' in result.stdout:
        return ffmpeg, None
    fpcalc = shutil.which('fpcalc')
    if not fpcalc:
        from core.fingerprint import FPCALC_PATH
        if FPCALC_PATH.is_file():
            fpcalc = str(FPCALC_PATH)
    if not fpcalc:
        raise ValueError('Для сравнения звучания нужен Chromaprint. Запустите TagCleaner.cmd --setup-only.')
    return ffmpeg, fpcalc


def _window(path, start, length, tools):
    ffmpeg, fpcalc = tools
    command = [ffmpeg, '-nostdin', '-hide_banner', '-v', 'error', '-xerror', '-ss', str(start),
               '-i', str(path), '-map', '0:a:0', '-vn', '-t', str(length)]
    flags = getattr(subprocess, 'CREATE_NO_WINDOW', 0)
    if fpcalc is None:
        result = subprocess.run([*command, '-f', 'chromaprint', '-fp_format', 'raw', 'pipe:1'],
                                capture_output=True, timeout=60, creationflags=flags)
        if result.returncode or len(result.stdout) % 4:
            raise ValueError('Не удалось получить аудиоотпечаток: ' + result.stderr.decode('utf-8', 'replace').strip())
        return [value for value, in struct.iter_unpack('<I', result.stdout)]
    with tempfile.TemporaryDirectory(prefix='tagcleaner-compare-') as directory:
        pcm = Path(directory) / 'sample.wav'
        result = subprocess.run([*command, '-c:a', 'pcm_s16le', str(pcm)], capture_output=True,
                                timeout=60, creationflags=flags)
        if result.returncode:
            raise ValueError('Не удалось декодировать фрагмент: ' + result.stderr.decode('utf-8', 'replace').strip())
        result = subprocess.run([fpcalc, '-raw', '-json', str(pcm)], capture_output=True,
                                timeout=60, creationflags=flags)
        if result.returncode:
            raise ValueError('Chromaprint не смог прочитать фрагмент: ' + result.stderr.decode('utf-8', 'replace').strip())
        return [int(value) & 0xffffffff for value in json.loads(result.stdout)['fingerprint']]


def compare_fingerprints(first, second):
    """Find the best alignment; repeated or very short fingerprints are inconclusive."""
    if min(len(first), len(second)) < 36 or min(len(set(first)), len(set(second))) < 16:
        return None
    required = max(36, math.ceil(min(len(first), len(second)) * .7))
    best = None
    for offset in range(-32, 33):
        start_a, start_b = max(0, -offset), max(0, offset)
        count = min(len(first) - start_a, len(second) - start_b)
        if count < required:
            continue
        differences = sum((a ^ b).bit_count() for a, b in zip(first[start_a:start_a + count],
                                                               second[start_b:start_b + count]))
        similarity = 1 - differences / (32 * count)
        # Prefer the longer overlap and smaller offset when scores are tied.
        score = (similarity, count, -abs(offset))
        if best is None or score > best[0]:
            best = (score, offset)
    if best is None:
        return None
    return {'similarity': best[0][0], 'frames': best[0][1], 'offset': best[1]}


@lru_cache(maxsize=256)
def _cached_window(path, content_hash, start, length, tools):
    return tuple(_window(path, start, length, tools))


def compare_selected(records, progress=None, cancelled=None):
    """Compare the first selection to each remaining track; never write metadata."""
    if len(records) < 2:
        raise ValueError('Выберите два или больше треков для сравнения.')
    tools = _tools()
    reference = records[0]


    def checked_duration(record):
        signature = file_signature(record['path'])
        if signature != record.get('analysis_file_signature'):
            raise ValueError('Файл изменился после чтения тегов. Обновите папку.')
        duration = float(record.get('duration') or 0)
        if not math.isfinite(duration) or duration <= 0:
            from core.fingerprint import _probe_duration
            duration = _probe_duration(record['path'], tools[0])
        # Tag editors can restore the timestamp even when replacing audio.
        digest = hashlib.sha256()
        with open(record['path'], 'rb') as stream:
            for chunk in iter(lambda: stream.read(1024 * 1024), b''):
                if cancelled and cancelled():
                    raise InterruptedError('Сравнение отменено.')
                digest.update(chunk)
        return duration, signature, digest.digest()

    def fingerprints(record, signature, digest, windows):
        for start, length in windows:
            if cancelled and cancelled():
                raise InterruptedError('Сравнение отменено.')
            fingerprint = _cached_window(record['path'], digest, start, length, tools)
            if file_signature(record['path']) != signature:
                raise ValueError('Файл изменился во время сравнения.')
            yield fingerprint

    try:
        reference_duration, reference_signature, reference_hash = checked_duration(reference)
    except InterruptedError:
        return []
    results = []
    for index, record in enumerate(records[1:], 1):
        if cancelled and cancelled():
            break
        row = {'path': record['path'], 'file': record['file'], 'matches': False, 'windows': []}
        try:
            duration, signature, digest = checked_duration(record)
            common = min(reference_duration, duration)
            length = min(24, int(common / 2))
            if length < 9:
                raise ValueError('Для сравнения двух фрагментов требуется хотя бы 18 секунд аудио.')
            starts = (round(common / 4 - length / 2), round(common * 3 / 4 - length / 2))
            windows = [(max(0, start), length) for start in starts]
            first = fingerprints(reference, reference_signature, reference_hash, windows)
            second = fingerprints(record, signature, digest, windows)
            comparisons = [compare_fingerprints(a, b) for a, b in zip(first, second)]
            row['windows'] = comparisons
            row['duration_difference'] = round(abs(reference_duration - duration), 2)
            if all(comparison is not None for comparison in comparisons):
                strong = all(comparison['similarity'] >= .95 for comparison in comparisons)
                aligned = abs(comparisons[0]['offset'] - comparisons[1]['offset']) <= 3
                row['windows_match'] = all(comparison['similarity'] >= .90 for comparison in comparisons) and (strong or aligned)
                # Check the gap between the two probes only for likely matches.
                if row['windows_match'] and common >= 72:
                    middle = [(round(common / 2 - 6), 12)]
                    a = next(fingerprints(reference, reference_signature, reference_hash, middle))
                    b = next(fingerprints(record, signature, digest, middle))
                    center = compare_fingerprints(a, b)
                    comparisons.insert(1, center)
                    row['windows_match'] = center is not None and center['similarity'] >= .90
                row['matches'] = row['windows_match'] and row['duration_difference'] <= max(2.0, common * .03)
            if file_signature(reference['path']) != reference_signature:
                raise ValueError('Опорный файл изменился во время сравнения.')
        except InterruptedError:
            break
        except Exception as error:
            row.update(matches=False, error=str(error))
        results.append(row)
        if progress:
            progress(index, len(records) - 1, record['path'])
    return results
