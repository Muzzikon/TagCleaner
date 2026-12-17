package io.github.muzzikon.tagcleaner;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import com.chaquo.python.PyException;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

final class Workspace {
    static final String[] FIELDS = {"title", "artist", "album", "albumartist", "date", "tracknumber", "discnumber", "remixer"};
    static final String[] LABELS = {"Название", "Исполнитель", "Альбом", "Исполнитель альбома", "Дата", "Номер трека", "Номер диска", "Ремиксер"};
    static final String[] FILTERS = {"Все треки", "С обложкой", "Не обработаны", "Обложка не найдена", "Очередь обложек", "Ошибки"};

    static final class Row {
        final Documents.Track track;
        final String key;
        Documents.Tags tags;
        String error;
        boolean noCandidate;
        String search;
        long modified;

        Row(Documents.Track track) {
            this.track = track;
            key = Documents.identity(track.uri());
            modified = track.modified();
            search = track.name().toLowerCase(Locale.ROOT);
        }

        void update(Documents.Tags tags) {
            if (this.tags != null && !this.tags.signature().equals(tags.signature())) noCandidate = false;
            this.tags = new Documents.Tags(tags.fields(), tags.duration(), tags.hasCover(), tags.signature(), tags.modified(), null);
            modified = tags.modified();
            search = (track.name() + " " + tags.fields().optString("title") + " "
                    + tags.fields().optString("artist") + " " + tags.fields().optString("album")).toLowerCase(Locale.ROOT);
            if (tags.hasCover()) noCandidate = false;
        }
    }

    record Detail(Row row, Documents.Tags tags, boolean backup, String readFailure) {}
    record PreparedCover(Documents.Artwork artwork, Bitmap preview) {}
    record StorageRequest(Runnable retry, boolean copy) {}
    private record Opened(Detail detail, Bitmap queuedPreview) {}
    private record Saved(Documents.Save result, Detail refreshed) {}
    private record Scan(Row row, Documents.Tags tags, String error) {}
    private record BatchRow(Row row, Documents.Artwork artwork) {}

    interface Task<T> { T run() throws Exception; }

    final List<Row> rows = new ArrayList<>();
    private final Map<String, Documents.Artwork> queue = new LinkedHashMap<>();
    private final Map<Uri, Row> byUri = new HashMap<>();
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final AtomicBoolean cancelled = new AtomicBoolean();
    private final Documents files;
    private final TrackOrder trackOrder;
    private final ReleaseCatalog catalog;
    private final SharedPreferences preferences;
    private final SharedPreferences coverVerdicts;

    Runnable listener;
    Uri folder;
    List<Uri> pickedFiles = new ArrayList<>();
    Uri reopen;
    Uri imageTarget;
    boolean exportCover;
    Detail detail;
    PreparedCover queued, coverPreview;
    Documents.BackupStats backupInfo;
    StorageRequest storageNotice, storageSettings;
    List<ReleaseCatalog.Cover> candidates = new ArrayList<>();
    List<ReleaseCatalog.Edition> releases = new ArrayList<>();
    ReleaseCatalog.Edition chosenEdition;
    ReleaseCatalog.Choice releaseNotice;
    boolean showReleaseResults, showCoverResults;
    JSONObject draft = new JSONObject();
    boolean busy;
    boolean canCancel;
    int listRevision;
    int detailRevision;
    String message = "";
    String search = "";
    int filter;
    boolean showDetail;
    int listIndex;
    int listOffset;
    List<Row> orderPreview;
    int orderDone, orderTotal;

    Workspace(Context context) {
        files = new Documents(context);
        catalog = new ReleaseCatalog(context.getCacheDir());
        trackOrder = new TrackOrder(files, context.getFilesDir());
        preferences = context.getSharedPreferences("workspace", Context.MODE_PRIVATE);
        coverVerdicts = context.getSharedPreferences("cover_verdicts", Context.MODE_PRIVATE);
        String tree = preferences.getString("folder", "");
        if (!tree.isEmpty()) folder = Uri.parse(tree);
        try {
            var savedFiles = new JSONArray(preferences.getString("files", "[]"));
            for (int i = 0; i < savedFiles.length(); i++) pickedFiles.add(Uri.parse(savedFiles.getString(i)));
            var savedQueue = new JSONObject(preferences.getString("queue", "{}"));
            var keys = savedQueue.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                JSONObject item = savedQueue.getJSONObject(key);
                var image = files.queuedFile(item.getString("file"));
                if (image.isFile()) queue.put(key, new Documents.Artwork(image, item.getString("mime"),
                        item.getInt("width"), item.getInt("height"), item.getString("signature")));
            }
        } catch (JSONException | IllegalArgumentException error) {
            Log.w("TagCleaner", "Invalid saved workspace", error);
        }
    }

    void setSource(Uri folder, List<Uri> pickedFiles) {
        this.folder = folder;
        this.pickedFiles = pickedFiles;
        var items = new JSONArray();
        for (Uri uri : pickedFiles) items.put(uri.toString());
        preferences.edit().putString("folder", folder == null ? "" : folder.toString())
                .putString("files", items.toString()).apply();
        listIndex = 0;
        listOffset = 0;
        reopen = null;
        load();
    }

    void load() {
        if (busy || (folder == null && pickedFiles.isEmpty())) return;
        detail = null;
        queued = null;
        resetCatalog();
        showDetail = false;
        rows.clear();
        byUri.clear();
        listRevision++;
        detailRevision++;
        Uri selectedFolder = folder;
        List<Uri> selectedFiles = pickedFiles;
        submit("Читаем папку…", true, () -> {
            String recovery = trackOrder.recover();
            List<Documents.Track> source = selectedFolder == null
                    ? files.fromFiles(selectedFiles, cancelled::get) : files.fromTree(selectedFolder, cancelled::get);
            var incoming = new ArrayList<Row>(source.size());
            for (Documents.Track track : source) incoming.add(new Row(track));
            ui.post(() -> {
                rows.addAll(incoming);
                for (Row row : incoming) byUri.put(row.track.uri(), row);
                listRevision++;
                notifyChange();
            });
            int done = 0;
            long lastUpdate = SystemClock.elapsedRealtime();
            var batch = new ArrayList<Scan>();
            for (Row row : incoming) {
                if (cancelled.get()) break;
                try {
                    batch.add(new Scan(row, files.inspect(row.track, false), null));
                } catch (Exception error) {
                    batch.add(new Scan(row, null, errorText(error)));
                }
                done++;
                long now = SystemClock.elapsedRealtime();
                if (now - lastUpdate >= 220 || batch.size() == 128) {
                    reportScan(batch, done, incoming.size());
                    lastUpdate = now;
                    batch = new ArrayList<>();
                }
            }
            if (!batch.isEmpty()) reportScan(batch, done, incoming.size());
            return new ScanSummary(done, recovery);
        }, scan -> {
            reorder();
            listRevision++;
            message = !scan.recovery().isEmpty() ? scan.recovery()
                    : cancelled.get() ? "Сканирование остановлено · проверено " + scan.done() + " из " + rows.size()
                    : rows.isEmpty() ? "Аудиофайлы поддерживаемых форматов не найдены."
                    : failures() == 0 ? "" : "Не удалось прочитать: " + failures();
            if (reopen != null) {
                Row row = byUri.get(reopen);
                reopen = null;
                if (row != null) open(row);
            }
        });
    }

    private void reportScan(List<Scan> batch, int done, int total) {
        ui.post(() -> {
            for (Scan item : batch) {
                item.row().error = item.error();
                if (item.tags() != null) {
                    item.row().update(item.tags());
                    loadVerdict(item.row(), item.tags());
                }
            }
            listRevision++;
            message = "Читаем теги · " + done + " из " + total;
            notifyChange();
        });
    }

    void open(Row row) {
        if (busy) return;
        if (detail != null && detail.row() == row) {
            showDetail = true;
            notifyChange();
            return;
        }
        openFresh(row);
    }

    void refreshTrack() {
        if (detail != null && !busy) openFresh(detail.row());
    }

    private void openFresh(Row row) {
        showDetail = true;
        detail = null;
        queued = null;
        resetCatalog();
        detailRevision++;
        Documents.Artwork cover = cover(row);
        submit("Открываем трек…", false, () -> {
            Detail data = readDetail(row);
            Bitmap preview = cover == null ? null : Documents.preview(cover.file(), 512);
            return new Opened(data, preview);
        }, result -> {
            detail = result.detail();
            if (cover != null) queued = new PreparedCover(cover, result.queuedPreview());
            setDraftFromTags();
            message = "";
        });
    }

    private Detail readDetail(Row row) throws Exception {
        boolean backup = files.hasBackup(row.track.uri());
        try {
            return new Detail(row, files.inspect(row.track, true), backup, null);
        } catch (Exception error) {
            String failure = errorText(error);
            String signature = backup ? files.signature(row.track) : "";
            return new Detail(row, new Documents.Tags(new JSONObject(), 0, false, signature, row.modified, null), backup, failure);
        }
    }

    private void setDraftFromTags() {
        if (detail.readFailure() == null) {
            long previous = detail.row().modified;
            detail.row().update(detail.tags());
            if (previous != detail.row().modified) reorder();
            loadVerdict(detail.row(), detail.tags());
        }
        if (detail.readFailure() != null || cover(detail.row()) == null) detail.row().error = detail.readFailure();
        draft = fieldsCopy(detail.tags().fields());
        detailRevision++;
        listRevision++;
    }

    private void loadVerdict(Row row, Documents.Tags tags) {
        if (!tags.hasCover() && tags.signature().equals(coverVerdicts.getString(row.key, ""))) row.noCandidate = true;
    }

    private void reorder() {
        rows.sort(Comparator.comparingLong((Row row) -> row.modified).reversed()
                .thenComparing(row -> row.track.name(), String.CASE_INSENSITIVE_ORDER));
    }

    private record ScanSummary(int done, String recovery) {}

    void startOrder() {
        if (busy || orderPreview != null || rows.size() < 2 || filter != 0 || !search.trim().isEmpty()) return;
        orderPreview = new ArrayList<>(rows);
        showDetail = false;
        listRevision++;
        setMessage("");
    }

    void moveTrack(Row row, int position) {
        if (busy || orderPreview == null || position < 0 || position >= orderPreview.size()) return;
        int from = orderPreview.indexOf(row);
        if (from < 0 || from == position) return;
        orderPreview.remove(from);
        orderPreview.add(position, row);
        listRevision++;
        notifyChange();
    }

    boolean orderChanged() { return orderPreview != null && !orderPreview.equals(rows); }

    void closeOrder() {
        if (busy || orderPreview == null) return;
        orderPreview = null;
        listRevision++;
        setMessage("");
    }

    void applyOrder() {
        if (busy || !orderChanged()) return;
        int first = 0, last = rows.size() - 1;
        while (orderPreview.get(first) == rows.get(first)) first++;
        while (orderPreview.get(last) == rows.get(last)) last--;
        long[] original = new long[rows.size()];
        for (int i = 0; i < original.length; i++) original[i] = rows.get(i).modified;
        long[] dates = TrackOrder.dates(original, first, last);
        while (first > 0 && dates[first - 1] != original[first - 1]) first--;
        var changes = new ArrayList<TrackOrder.Item>();
        var anchors = new ArrayList<TrackOrder.Item>();
        for (int i = Math.max(0, first - 1); i <= Math.min(last + 1, rows.size() - 1); i++) {
            Row row = orderPreview.get(i);
            Documents.Tags slot = dates[i] == original[i] ? rows.get(i).tags : null;
            var item = new TrackOrder.Item(row.track, row.modified,
                    row.tags == null ? null : row.tags.signature(), dates[i], slot == null ? null : slot.signature());
            (row.modified != dates[i] ? changes : anchors).add(item);
        }
        orderDone = 0;
        orderTotal = changes.size() * 2;
        submit("Проверяем доступ к трекам…", false, () -> {
            long[] lastUpdate = {0};
            return trackOrder.apply(changes, anchors, (writing, done, total) -> {
                long now = SystemClock.elapsedRealtime();
                if (done == 0 || done == total || now - lastUpdate[0] >= 100) {
                    lastUpdate[0] = now;
                    ui.post(() -> {
                        orderDone = (writing ? total : 0) + done;
                        setMessage((writing ? "Обновляем время" : "Проверяем доступ") + " · " + done + " из " + total
                                + " · " + (int) (orderDone * 100L / orderTotal) + "%");
                    });
                }
            });
        }, result -> {
            refreshOrderStamps(result.refreshed());
            orderTotal = 0;
            if (result.applied()) {
                // Equal dates can still exist outside the affected range.
                rows.clear();
                rows.addAll(orderPreview);
                reorder();
                orderPreview = null;
            }
            if (result.needsAccess()) storageNotice = new StorageRequest(this::applyOrder, false);
            listRevision++;
            message = result.message();
        });
    }

    private void refreshOrderStamps(Map<Uri, TrackOrder.Refresh> refreshed) {
        if (refreshed.isEmpty()) return;
        var verdicts = coverVerdicts.edit();
        boolean queueChanged = false;
        for (var entry : refreshed.entrySet()) {
            Row row = byUri.get(entry.getKey());
            TrackOrder.Refresh stamp = entry.getValue();
            row.modified = stamp.millis();
            if (row.tags != null) row.tags = withStamp(row.tags, stamp);
            queueChanged |= advanceQueue(row, stamp.previous(), stamp.signature());
            if (stamp.previous().equals(coverVerdicts.getString(row.key, ""))) {
                verdicts.putString(row.key, stamp.signature());
            }
            if (detail != null && detail.row() == row) {
                detail = new Detail(row, withStamp(detail.tags(), stamp), detail.backup(), detail.readFailure());
                detailRevision++;
            }
        }
        if (queueChanged) saveQueue();
        verdicts.apply();
    }

    private static Documents.Tags withStamp(Documents.Tags tags, TrackOrder.Refresh stamp) {
        return new Documents.Tags(tags.fields(), tags.duration(), tags.hasCover(), stamp.signature(),
                stamp.millis(), tags.preview());
    }

    void clean() {
        JSONObject snapshot = fieldsCopy(draft);
        submit("Проверяем текст тегов…", false, () -> files.clean(snapshot), result -> {
            boolean changed = !result.toString().equals(snapshot.toString());
            draft = result;
            message = changed ? "Черновик очищен. Проверьте поля и сохраните теги." : "Теги готовы к записи без очистки.";
            detailRevision++;
        });
    }

    void save(Uri export, boolean coverOnly) {
        if (detail == null || detail.readFailure() != null || busy) return;
        Detail selected = detail;
        JSONObject updates = coverOnly ? new JSONObject() : fieldsCopy(draft);
        Documents.Artwork cover = coverOnly ? cover(selected.row()) : null;
        if (coverOnly && (cover == null || !cover.signature().equals(selected.tags().signature()))) {
            setMessage("Выберите обложку заново перед сохранением копии.");
            return;
        }
        submit(export == null ? "Сохраняем теги…" : "Сохраняем копию…", false, () -> {
            Documents.Save result = files.edit(selected.row().track, selected.tags().signature(), updates, cover, export);
            return new Saved(result, result == Documents.Save.UPDATED ? readDetail(selected.row()) : null);
        }, saved -> {
            if (saved.refreshed() != null) {
                if (advanceQueue(selected.row(), selected.tags().signature(), saved.refreshed().tags().signature())) {
                    saveQueue();
                }
                detail = saved.refreshed();
                setDraftFromTags();
            }
            if (saved.result() == Documents.Save.ACCESS_REQUIRED) {
                storageNotice = new StorageRequest(export == null ? () -> {
                    if (detail == selected && fieldsCopy(draft).toString().equals(updates.toString())) {
                        save(null, false);
                    } else {
                        setMessage("Доступ включён. Повторите сохранение выбранного трека.");
                    }
                } : null, export != null);
            }
            message = switch (saved.result()) {
                case UNCHANGED -> "В тегах нет изменений.";
                case UPDATED -> "Теги сохранены. Дата изменения файла сохранена.";
                case COPIED -> coverOnly ? "Копия с вшитой обложкой сохранена с исходной датой."
                        : "Копия сохранена с исходной датой.";
                case ACCESS_REQUIRED -> "Для сохранения времени изменения нужен дополнительный доступ Android.";
                case DATE_BLOCKED -> export == null
                        ? "Запись отменена. Хранилище не позволяет сохранить время изменения трека."
                        : "Копия не сохранена. Выберите папку, где можно сохранить исходное время изменения.";
            };
        });
    }

    void showBackups() {
        submit("Проверяем резервные копии…", false, files::backupStats, result -> {
            backupInfo = result;
            message = "";
        });
    }

    void deleteBackups() {
        submit("Удаляем резервные копии…", false, () -> {
            files.deleteBackups();
            return null;
        }, unused -> {
            if (detail != null) detail = new Detail(detail.row(), detail.tags(), false, detail.readFailure());
            detailRevision++;
            message = "Резервные копии удалены.";
        });
    }

    void restore() {
        if (detail == null || busy) return;
        Detail selected = detail;
        submit("Восстанавливаем оригинал…", false, () -> {
            Documents.Save result = files.restore(selected.row().track, selected.tags().signature());
            return new Saved(result, result == Documents.Save.UPDATED ? readDetail(selected.row()) : null);
        }, restored -> {
            if (restored.result() == Documents.Save.ACCESS_REQUIRED) {
                storageNotice = new StorageRequest(() -> {
                    if (detail == selected) restore();
                    else setMessage("Доступ включён. Откройте трек для восстановления.");
                }, false);
                message = "Для восстановления с исходным временем изменения нужен дополнительный доступ Android.";
                return;
            }
            if (restored.refreshed() == null) {
                message = "Восстановление отменено. Хранилище не позволяет сохранить время изменения трека.";
                return;
            }
            removeQueue(selected.row());
            detail = restored.refreshed();
            setDraftFromTags();
            message = "Оригинал восстановлен. Время изменения файла сохранено.";
        });
    }

    private void resetCatalog() {
        discardCoverPreview();
        releases = new ArrayList<>();
        replaceCoverResults(new ArrayList<>());
        chosenEdition = null;
        releaseNotice = null;
        showReleaseResults = false;
        showCoverResults = false;
    }

    private void replaceCoverResults(List<ReleaseCatalog.Cover> results) {
        for (ReleaseCatalog.Cover cover : candidates) cover.cachedImage().delete();
        candidates = results;
    }

    ReleaseCatalog.Query catalogQuery(String artist, String title, String edition) {
        return new ReleaseCatalog.Query(artist.trim(), title.trim(), edition.trim(), draft.optString("album").trim(),
                Math.round(detail.tags().duration() * 1000));
    }

    void searchReleases(ReleaseCatalog.Query query) {
        if (detail == null || busy) return;
        submit("Ищем релизы в MusicBrainz и Apple Music…", true, () -> catalog.releases(query, cancelled::get), result -> {
            if (cancelled.get()) {
                message = "Поиск остановлен.";
                return;
            }
            releases = result.items();
            showReleaseResults = !releases.isEmpty();
            String found = releases.isEmpty() ? "Релизы для этого трека не найдены." : "Найдено релизов · " + releases.size();
            message = result.warning().isEmpty() ? found
                    : releases.isEmpty() ? result.warning() : found + "\n" + result.warning();
            detailRevision++;
        });
    }

    void resolveRelease(ReleaseCatalog.Edition edition) {
        if (detail == null || busy || !releases.contains(edition)) return;
        submit("Читаем треклист релиза…", true, () -> catalog.resolve(edition, cancelled::get), choice -> {
            if (cancelled.get()) message = "Запрос остановлен.";
            else {
                releaseNotice = choice;
                message = "";
            }
        });
    }

    void useRelease(ReleaseCatalog.Choice choice) {
        if (detail == null || busy || !releases.contains(choice.edition())) return;
        for (String field : FIELDS) {
            String value = choice.tags().get(field);
            if (value != null && !value.isEmpty()) put(draft, field, value);
        }
        chosenEdition = choice.edition();
        detailRevision++;
        setMessage("Данные релиза в черновике. Проверьте поля и подтвердите правки галочкой.");
    }

    void searchCovers(ReleaseCatalog.Query query, ReleaseCatalog.Edition selected) {
        if (detail == null || busy) return;
        Row row = detail.row();
        submit(selected == null ? "Ищем обложки в трёх каталогах…" : "Ищем обложку издания…", true,
                () -> catalog.covers(query, selected, cancelled::get), result -> {
                    if (cancelled.get()) {
                        for (ReleaseCatalog.Cover cover : result.items()) cover.cachedImage().delete();
                        message = "Поиск остановлен.";
                        return;
                    }
                    replaceCoverResults(result.items());
                    showCoverResults = !candidates.isEmpty();
                    JSONObject saved = detail.tags().fields();
                    boolean wholeTrack = selected == null && query.edition().isEmpty()
                            && query.artist().equals(saved.optString("artist").trim())
                            && query.title().equals(saved.optString("title").trim())
                            && query.preferredAlbum().equals(saved.optString("album").trim());
                    if (!candidates.isEmpty() || (wholeTrack && result.warning().isEmpty())) {
                        row.noCandidate = candidates.isEmpty();
                        SharedPreferences.Editor update = coverVerdicts.edit().remove(row.key);
                        if (row.noCandidate && !detail.tags().hasCover()) update.putString(row.key, detail.tags().signature());
                        update.apply();
                    }
                    String empty = selected == null ? "Подходящие обложки не найдены."
                            : "Обложка этого издания не найдена в каталоге.";
                    String found = candidates.isEmpty() ? empty : "Выберите обложку для предпросмотра.";
                    message = result.warning().isEmpty() ? found
                            : candidates.isEmpty() ? result.warning() : found + "\n" + result.warning();
                    listRevision++;
                    detailRevision++;
                });
    }

    void chooseCover(Uri image, ReleaseCatalog.Cover candidate) {
        if (detail == null || busy) return;
        discardCoverPreview();
        Detail selected = detail;
        String signature = selected.tags().signature();
        submit("Подготавливаем обложку…", false, () -> {
            Documents.Artwork artwork = candidate == null ? files.prepareArtwork(image, signature)
                    : files.prepareArtwork(catalog.artwork(candidate), signature);
            Bitmap preview = Documents.preview(artwork.file(), 512);
            if (preview == null) {
                artwork.file().delete();
                throw new IllegalArgumentException("Не удалось открыть предпросмотр обложки.");
            }
            return new PreparedCover(artwork, preview);
        }, item -> {
            if (cancelled.get() || detail != selected) {
                item.artwork().file().delete();
                return;
            }
            coverPreview = item;
            message = "";
        });
    }

    void discardCoverPreview() {
        if (coverPreview == null) return;
        coverPreview.artwork().file().delete();
        coverPreview = null;
    }

    void queueCoverPreview() {
        if (detail == null || busy || coverPreview == null) return;
        Detail selected = detail;
        PreparedCover preview = coverPreview;
        coverPreview = null;
        submit("Добавляем обложку в очередь…", false, () -> {
            try {
                return new PreparedCover(files.queueArtwork(preview.artwork()), preview.preview());
            } finally {
                preview.artwork().file().delete();
            }
        }, item -> {
            Documents.Artwork previous = queue.put(key(selected.row()), item.artwork());
            saveQueue();
            if (previous != null) previous.file().delete();
            queued = item;
            selected.row().noCandidate = false;
            coverVerdicts.edit().remove(selected.row().key).apply();
            listRevision++;
            detailRevision++;
            message = "Обложка выбрана. Нажмите галочку, чтобы применить её.";
        });
    }

    private boolean advanceQueue(Row row, String oldSignature, String newSignature) {
        Documents.Artwork old = cover(row);
        if (old == null || !old.signature().equals(oldSignature)) return false;
        var next = new Documents.Artwork(old.file(), old.mime(), old.width(), old.height(), newSignature);
        queue.put(key(row), next);
        if (queued != null && queued.artwork().equals(old)) queued = new PreparedCover(next, queued.preview());
        return true;
    }

    void removeQueue(Row row) {
        Documents.Artwork removed = queue.remove(key(row));
        if (removed == null) return;
        saveQueue();
        removed.file().delete();
        if (detail != null && detail.row() == row) queued = null;
        listRevision++;
        detailRevision++;
        notifyChange();
    }

    int queueSize() {
        if (queue.isEmpty()) return 0;
        int count = 0;
        for (Row row : rows) if (cover(row) != null) count++;
        return count;
    }

    void applyQueue(Row only) {
        var batch = new ArrayList<BatchRow>();
        for (Row row : rows) {
            Documents.Artwork cover = cover(row);
            if (cover != null && (only == null || only == row)) batch.add(new BatchRow(row, cover));
        }
        int total = batch.size();
        if (total == 0 || busy) return;
        Detail selected = detail;
        submit("Вшиваем обложки…", total > 1, () -> {
            int done = 0;
            int errors = 0;
            boolean needsAccess = false;
            for (BatchRow item : batch) {
                if (cancelled.get()) break;
                Row row = item.row();
                try {
                    Documents.Save result = files.edit(row.track, item.artwork().signature(), new JSONObject(),
                            item.artwork(), null);
                    if (result == Documents.Save.ACCESS_REQUIRED) {
                        needsAccess = true;
                        throw new IllegalStateException("Для сохранения времени изменения нужен дополнительный доступ Android.");
                    }
                    if (result == Documents.Save.DATE_BLOCKED) {
                        throw new IllegalStateException("Обложка не вшита. Хранилище не позволяет сохранить время изменения трека.");
                    }
                    refreshWrittenCover(row, selected != null && selected.row() == row);
                } catch (Exception error) {
                    String failure = errorText(error);
                    ui.post(() -> {
                        row.error = failure;
                        listRevision++;
                        detailRevision++;
                    });
                    errors++;
                }
                int progress = ++done;
                ui.post(() -> setMessage("Вшиваем обложки · " + progress + " из " + total));
            }
            return new int[]{done, errors, needsAccess ? 1 : 0};
        }, result -> {
            if (!cancelled.get() && total == 1 && result[1] == 0) {
                message = "Обложка вшита в аудиофайл. Дата изменения сохранена.";
            } else {
                message = (cancelled.get() ? "Остановлено · " : "Готово · ")
                        + (result[0] - result[1]) + " из " + total + (result[1] == 0 ? "" : " · ошибок: " + result[1]);
            }
            if (!cancelled.get() && result[2] != 0) {
                storageNotice = new StorageRequest(() -> applyQueue(only), false);
            }
        });
    }

    private void refreshWrittenCover(Row row, boolean isOpen) {
        try {
            Documents.Tags tags = files.inspect(row.track, isOpen);
            boolean backup = isOpen && files.hasBackup(row.track.uri());
            ui.post(() -> {
                long previous = row.modified;
                row.update(tags);
                if (previous != row.modified) reorder();
                row.error = null;
                if (isOpen) detail = new Detail(row, tags, backup, null);
                removeQueue(row);
            });
        } catch (Exception error) {
            Log.w("TagCleaner", "Could not reread track after writing artwork", error);
            ui.post(() -> {
                row.error = "Обложка вшита. Нажмите «Открыть заново», чтобы обновить карточку.";
                removeQueue(row);
            });
        }
    }

    private void saveQueue() {
        var data = new JSONObject();
        for (var entry : queue.entrySet()) {
            Documents.Artwork value = entry.getValue();
            var item = new JSONObject();
            put(item, "file", value.file().getName());
            put(item, "mime", value.mime());
            put(item, "width", value.width());
            put(item, "height", value.height());
            put(item, "signature", value.signature());
            put(data, entry.getKey(), item);
        }
        preferences.edit().putString("queue", data.toString()).apply();
    }

    Documents.Artwork cover(Row row) { return queue.get(key(row)); }
    private static String key(Row row) { return row.key; }

    List<Row> filtered() {
        String query = search.trim().toLowerCase(Locale.ROOT);
        var result = new ArrayList<Row>();
        for (Row row : rows) {
            if (!row.search.contains(query)) continue;
            boolean hasCover = row.tags != null && row.tags.hasCover();
            boolean include = switch (filter) {
                case 1 -> hasCover;
                case 2 -> !hasCover && !row.noCandidate && row.error == null && cover(row) == null;
                case 3 -> row.noCandidate && !hasCover;
                case 4 -> cover(row) != null;
                case 5 -> row.error != null;
                default -> true;
            };
            if (include) result.add(row);
        }
        return result;
    }

    private int failures() {
        int failures = 0;
        for (Row row : rows) if (row.error != null) failures++;
        return failures;
    }

    void cancel() {
        cancelled.set(true);
        setMessage("Останавливаем после текущего файла или запроса…");
    }

    void close() {
        cancelled.set(true);
        listener = null;
        discardCoverPreview();
        replaceCoverResults(new ArrayList<>());
    }

    private <T> void submit(String progress, boolean canCancel, Task<T> task, Consumer<T> success) {
        if (busy) return;
        busy = true;
        this.canCancel = canCancel;
        cancelled.set(false);
        setMessage(progress);
        WORKER.execute(() -> {
            try {
                T result = task.run();
                ui.post(() -> {
                    busy = false;
                    success.accept(result);
                    notifyChange();
                });
            } catch (Exception error) {
                String failure = errorText(error);
                ui.post(() -> {
                    busy = false;
                    setMessage(failure);
                });
            }
        });
    }

    void setMessage(String text) {
        message = text;
        notifyChange();
    }

    void notifyChange() { if (listener != null) listener.run(); }

    static JSONObject fieldsCopy(JSONObject source) {
        var result = new JSONObject();
        for (String field : FIELDS) put(result, field, source.optString(field));
        return result;
    }

    static void put(JSONObject target, String key, Object value) {
        try {
            target.put(key, value);
        } catch (JSONException impossible) {
            throw new IllegalArgumentException(impossible);
        }
    }

    private static String errorText(Exception error) {
        Log.w("TagCleaner", "Operation failed", error);
        String message = error.getMessage();
        if (error instanceof PyException && message != null) message = message.replaceFirst("^[\\w.]+: ", "");
        return message == null || message.isEmpty() ? "Операция прервана. Повторите попытку." : message;
    }
}
