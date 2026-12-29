# SPDX-License-Identifier: GPL-2.0-or-later
"""A manual review for a single public page. No inference from price or uploader."""
import re

from core.imprints import REGISTRY
from core.release_evidence import clean, label_history
from core.release_provenance import _album, _caption, _key, version_hints


def history_note(name, issued):
    history = label_history(name, issued, REGISTRY)
    if history['state'] == 'review_date':
        return 'Год вне известного периода работы лейбла. Проверьте переиздание и исходную дату.'
    if history['state'] == 'ambiguous':
        return 'Название встречается у разных лейблов.'
    if history.get('parent'):
        parent = next((x['names'][0] for x in REGISTRY if x['id'] == history['parent']), '')
        return 'Импринт ' + parent + '. Сохраните название подразделения.'
    return ''


def review(row, local):
    offer = row['offer']
    collection = row['kind'] == 'playlist'
    name = clean(row['label_claim'])
    explicit = bool(name and not name.startswith('[') and len(name) <= 250 and name.isprintable())
    notes = []
    def add(key, value):
        if value:
            notes.append(key + ' · ' + str(value)[:420])

    add('Подборка' if collection else 'Трек', row['title'])
    add('Аккаунт', row['account'])
    add('Дата релиза', row['release_date'])
    add('Дата публикации', row['published'])
    add('Лейбл в источнике', name or 'не указан')
    add('Издатель', row['publisher'])
    issued = row['release_date'] or row['published']
    add('Альбом публикации', row.get('album'))
    historical = history_note(name, issued)
    add('История', historical)
    add('Условия', {
        'advertised': 'заявлена бесплатная раздача. Проверьте, действует ли она',
        'check_context': 'условия или срок раздачи требуют проверки',
        'collection_reference': 'упоминание раздачи относится к сборнику',
    }.get(offer['advertisement']))
    add('Скачивание на странице', {
        'off':'отключено', 'enabled':'включено автором, доступность не проверена',
        'limit_reached':'лимит исчерпан',
    }.get(offer['native_download']))
    if offer['external_link']:
        notes.append('Есть внешняя ссылка. Её назначение и доступность не проверены.')
    for term in offer['terms']:
        add('Условие', {'variable_price':'свободная цена', 'possible_gate':'возможна подписка',
                        'premiere_mentioned':'упомянута премьера'}.get(term))
    hints = set(row.get('statements', ())) | set(version_hints(row['title']))
    if 'self_release' in hints:
        notes.append('Есть упоминание самостоятельного релиза. Проверьте авторство и контекст.')
    if hints - {'self_release'}:
        notes.append('Упомянута особая версия или история публикации. Это не доказывает утечку.')
    if collection:
        matches = [x for x in row['members'] if _key(local.get('title')) and
                   _key(_caption(clean(x.get('title')).split(' - ')[-1],REGISTRY)) == _key(local.get('title'))]
        add('Совпадений названия в подборке', str(len(matches)))
        if not row['complete_titles']:
            notes.append('Треклист неполный.')
        notes.append('Сведения о подборке не переносятся на отдельный трек.')
        return {'text':'\n'.join(notes), 'candidate':''}

    parts = re.split(r'\s+[-–—]\s+', row['title'], maxsplit=1)
    credit, title = parts if len(parts) == 2 else (row['artist'], row['title'])
    same = (bool(_key(credit) and _key(title)) and _key(credit) == _key(local.get('artist'))
            and _key(_caption(title, REGISTRY)) == _key(local.get('title')))
    edition_ok = not (_album(local.get('album')) and _album(row.get('album'))
                      and _album(local['album']) != _album(row['album']))
    if not edition_ok:
        notes.append('Другой альбом. Не переносите данные между изданиями.')
    duration = local.get('duration')
    if duration and row.get('duration_ms') and abs(float(duration)*1000-row['duration_ms']) > 3000:
        same = False
        notes.append('Длительность отличается больше чем на три секунды.')
    if not same:
        notes.append('Совпадение трека и версии не подтверждено.')
    other = clean(local.get('label'))
    if other and _key(other) != _key(name):
        add('Сейчас в файле', other)
    if not row['verified_account']:
        notes.append('У аккаунта нет подтверждённой отметки в данных публикации.')
    state = label_history(name, issued, REGISTRY)['state']
    if explicit and same and edition_ok and row['verified_account'] and not hints and state not in ('review_date','ambiguous'):
        notes.append('Сверьте конкретное издание перед переносом в черновик.')
        return {'text':'\n'.join(notes), 'candidate':name}
    return {'text':'\n'.join(notes), 'candidate':''}


def search_links(page, artist, title):
    """Shortlist only matching versions in public SoundCloud search markup."""
    from html.parser import HTMLParser
    from urllib.parse import urljoin
    from core.release_evidence import _url

    class Links(HTMLParser):
        inside = False
        link = None

        def handle_starttag(self, tag, attrs):
            if tag == 'noscript':
                self.inside = True
            if tag == 'a' and self.inside:
                self.link = None
                try:
                    link = _url(urljoin('https://soundcloud.com/', dict(attrs).get('href') or ''))
                    if '/sets/' not in link:
                        self.link, self.parts = link, []
                except ValueError:
                    pass

        def handle_data(self, data):
            if self.link:
                self.parts.append(data)

        def handle_endtag(self, tag):
            if tag == 'noscript':
                self.inside = False
            if tag == 'a' and self.link:
                caption = _caption(' '.join(self.parts).strip(), REGISTRY)
                if _key(caption) in targets and self.link not in urls and len(urls) < 3:
                    urls.append(self.link)
                self.link = None

    if not _key(artist) or not _key(title):
        return []
    targets = {_key(title), _key(artist + ' ' + title)}
    urls = []
    Links().feed(page)
    return urls


def offer_summary(row, artist, title):
    """Expose only matching version candidates. No direct CDN or third-party URLs."""
    name = _caption(row['title'], REGISTRY)
    if _key(name) == _key(title):
        if _key(row['artist']) != _key(artist):
            return None
    elif _key(name) != _key(artist + ' ' + title):
        return None
    offer = row['offer']
    claimed = offer['advertisement'] == 'advertised'
    enabled = offer['native_download'] == 'enabled'
    verified = row['verified_account']
    caption = ('Скачивание включено' if enabled else 'Заявлена раздача' if claimed
               else 'Бесплатность не подтверждена')
    if not verified:
        caption += ' · аккаунт без отметки'
    summary = review(row, dict(artist=artist, title=title))
    lines = summary['text'].splitlines()
    if summary['candidate']:
        lines.pop()
    return dict(url=row['url'], title=row['title'], caption=caption,
                priority=(0 if verified else 3) + (0 if enabled else 1 if claimed else 2),
                text='\n\n'.join(lines))
