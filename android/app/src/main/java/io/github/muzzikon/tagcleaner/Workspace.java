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
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

final class Workspace {
    static final String[] FIELDS = {"title", "artist", "album", "albumartist", "date", "tracknumber", "discnumber", "remixer", "label"};
    static final String[] LABELS = {"Название", "Исполнитель", "Альбом", "Исполнитель альбома", "Дата", "Номер трека", "Номер диска", "Ремиксер", "Лейбл издания · LABEL"};
    static final int ARTISTS = 6;
    static final String[] FILTERS = {"Все треки", "С обложкой", "Не обработаны", "Обложка не найдена", "Очередь обложек", "Ошибки", "По исполнителю"};

    static final class Row {
        Documents.Track track;
        String key;
        Documents.Tags tags;
        String error;
        boolean noCandidate;
        String search;
        String participants;
        long modified;

        Row(Documents.Track track) {
            this.track = track;
            key = Documents.identity(track.uri());
            modified = track.modified();
            search = LibraryText.key(track.name());
        }

        void update(Documents.Tags tags) {
            if (this.tags != null && !this.tags.signature().equals(tags.signature())) noCandidate = false;
            this.tags = new Documents.Tags(tags.fields(), tags.duration(), tags.hasCover(), tags.signature(), tags.modified(), null);
            modified = tags.modified();
            participants = null;
            search = LibraryText.key(track.name() + " " + tags.fields().optString("title") + " "
                    + tags.fields().optString("artist") + " " + tags.fields().optString("album")
                    + " " + tags.fields().optString("albumartist") + " " + tags.fields().optString("remixer"));
            if (tags.hasCover()) noCandidate = false;
        }
    }

    record Detail(Row row, Documents.Tags tags, boolean backup, String readFailure) {}
    record PreparedCover(Documents.Artwork artwork, Bitmap preview) {}
    record StorageRequest(Runnable retry, boolean copy) {}
    private record Opened(Detail detail, Bitmap queuedPreview) {}
    private record Saved(Documents.Save result, Detail refreshed) {}
    private record Renamed(Documents.Rename result, Detail refreshed) {}
    private record Scan(Row row, Documents.Tags tags, String error) {}
    private record BatchRow(Row row, Documents.Artwork artwork) {}
    record RecognitionCheck(Row row, String signature, AudioRecognition.Result result, String error) {}
    record LocalComparison(Row reference, Row compared, AudioRecognition.Comparison result, String error) {}

    interface Task<T> { T run() throws Exception; }

    final List<Row> rows = new ArrayList<>();
    final Set<Row> selectedRows = new LinkedHashSet<>();
    final Map<Row, RecognitionCheck> audioChecks = new LinkedHashMap<>();
    private final Map<String, Documents.Artwork> queue = new LinkedHashMap<>();
    private final Map<Uri, Row> byUri = new HashMap<>();
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final AtomicBoolean cancelled = new AtomicBoolean();
    private final AtomicBoolean reconcileCancelled = new AtomicBoolean();
    private final Documents files;
    private final TrackOrder trackOrder;
    private final LibraryIndex libraryIndex;
    private final ReleaseCatalog catalog;
    private ReleaseCatalog searchTask;
    private static final ExecutorService SEARCH = Executors.newFixedThreadPool(2);
    private final AudioRecognition recognition;
    private final SharedPreferences preferences;
    private final SharedPreferences coverVerdicts;
    private final SharedPreferences albumChoices;
    private String proposedAlbum;
    private boolean indexed;
    private int persistedRevision = -1;
    int editorTab;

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
    JSONObject publicationNotice;
    String renameNotice;
    record Review(List<Row> rows, JSONObject report) {}
    Review reviewNotice;
    private JSONObject draftEdition;
    private final SharedPreferences editions;
    RecognitionCheck recognitionNotice;
    List<RecognitionCheck> recognitionBatchNotice;
    List<LocalComparison> comparisonNotice;
    Row reviewRecognition;
    boolean showReleaseResults, showCoverResults;
    JSONObject draft = new JSONObject();
    boolean busy;
    boolean canCancel;
    int listRevision;
    int detailRevision;
    String message = "";
    private MediaRefresh mediaRefresh;

    String statusMessage() {
        if (busy || mediaRefresh == null || message.isEmpty()) return message;
        String status = mediaRefresh.status();
        return status.isEmpty() ? message : message + "\n" + status;
    }
    String search = "";
    int filter;
    boolean showDetail;
    int listIndex;
    int listOffset;
    List<Row> orderPreview;
    int orderDone, orderTotal, scanDone, scanTotal;
    int recognitionDone, recognitionTotal;

    Workspace(Context context) {
        files = new Documents(context);
        catalog = new ReleaseCatalog(context.getCacheDir());
        recognition = new AudioRecognition(context);
        trackOrder = new TrackOrder(files, context.getFilesDir());
        libraryIndex = new LibraryIndex(context.getFilesDir());
        preferences = context.getSharedPreferences("workspace", Context.MODE_PRIVATE);
        editions = context.getSharedPreferences("review_editions", Context.MODE_PRIVATE);
        albumChoices = context.getSharedPreferences("album_choices", Context.MODE_PRIVATE);
        coverVerdicts = context.getSharedPreferences("cover_verdicts", Context.MODE_PRIVATE);
        editorTab = preferences.getInt("editor_tab", 0);
        search = preferences.getString("search", "");
        filter = Math.max(0, Math.min(FILTERS.length - 1, preferences.getInt("filter", 0)));
        listIndex = preferences.getInt("position", 0);
        listOffset = preferences.getInt("offset", 0);
        String selected = preferences.getString("selected", "");
        if (!selected.isEmpty()) reopen = Uri.parse(selected);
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

    void rememberView(int tab) {
        editorTab = tab;
        preferences.edit().putInt("editor_tab", tab).putString("search", search).putInt("filter", filter)
                .putInt("position", listIndex).putInt("offset", listOffset)
                .putString("selected", showDetail && detail != null ? detail.row().track.uri().toString() : "")
                .apply();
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

    private String sourceKey() {
        var items = new JSONArray();
        for (Uri uri : pickedFiles) items.put(uri.toString());
        return folder == null ? items.toString() : folder.toString();
    }

    void restoreLibrary() {
        if (folder == null && pickedFiles.isEmpty()) return;
        String source = sourceKey();
        submit("Восстанавливаем библиотеку…", false, () ->
                trackOrder.recover().isEmpty() ? libraryIndex.read(source) : null, entries -> {
            if (entries == null) {
                load();
                return;
            }
            for (LibraryIndex.Entry entry : entries) {
                Row row = new Row(entry.track());
                if (entry.tags() != null) row.update(entry.tags());
                row.error = entry.error();
                row.noCandidate = entry.noCandidate();
                rows.add(row);
                byUri.put(row.track.uri(), row);
            }
            reorder();
            indexed = true;
            listRevision++;
            persistedRevision = listRevision;
            message = "";
            reopenTrack();
            if (!busy) reconcileLibrary();
        });
    }

    private void reopenTrack() {
        if (reopen == null) return;
        Row row = byUri.get(reopen);
        reopen = null;
        if (row != null) open(row);
    }

    /** Compare document metadata in the background; only read audio that has changed. */
    private void reconcileLibrary() {
        reconcileCancelled.set(false);
        String source = sourceKey();
        Uri tree = folder;
        List<Uri> selected = new ArrayList<>(pickedFiles);
        int revision = listRevision;
        var previous = new HashMap<Uri, LibraryIndex.Entry>();
        for (Row row : rows) previous.put(row.track.uri(), snapshot(row));
        WORKER.execute(() -> {
            try {
                List<Documents.Track> tracks = tree == null ? files.fromFiles(selected, reconcileCancelled::get)
                        : files.fromTree(tree, reconcileCancelled::get);
                if (reconcileCancelled.get()) return;
                var changed = new ArrayList<LibraryIndex.Entry>();
                boolean different = tracks.size() != previous.size();
                for (Documents.Track track : tracks) {
                    if (reconcileCancelled.get()) return;
                    LibraryIndex.Entry old = previous.get(track.uri());
                    if (old != null && track.matchesCache(old)) {
                        changed.add(old);
                        continue;
                    }
                    different = true;
                    try {
                        changed.add(new LibraryIndex.Entry(track, files.inspect(track, false), null, false));
                    } catch (Exception error) {
                        changed.add(new LibraryIndex.Entry(track, null, errorText(error), false));
                    }
                }
                if (!different) return;
                ui.post(() -> {
                    if (reconcileCancelled.get() || busy || detail != null || !selectedRows.isEmpty() || revision != listRevision
                            || !source.equals(sourceKey())) return;
                    rows.clear();
                    byUri.clear();
                    for (LibraryIndex.Entry entry : changed) {
                        Row row = new Row(entry.track());
                        if (entry.tags() != null) {
                            row.update(entry.tags());
                            loadVerdict(row, entry.tags());
                        }
                        row.error = entry.error();
                        rows.add(row);
                        byUri.put(row.track.uri(), row);
                    }
                    reorder();
                    listRevision++;
                    notifyChange();
                });
            } catch (Exception error) {
                Log.w("TagCleaner", "Could not refresh the cached library", error);
            }
        });
    }

    private static LibraryIndex.Entry snapshot(Row row) {
        return new LibraryIndex.Entry(new Documents.Track(row.track.uri(), row.track.name(), row.modified,
                row.track.writable()), row.tags, row.error, row.noCandidate);
    }

    void load() {
        if (busy || (folder == null && pickedFiles.isEmpty())) return;
        indexed = false;
        selectedRows.clear();
        audioChecks.clear();
        reviewRecognition = null;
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
            indexed = !cancelled.get();
            listRevision++;
            message = !scan.recovery().isEmpty() ? scan.recovery()
                    : cancelled.get() ? "Сканирование остановлено · проверено " + scan.done() + " из " + rows.size()
                    : rows.isEmpty() ? "Аудиофайлы поддерживаемых форматов не найдены."
                    : failures() == 0 ? "" : "Не удалось прочитать: " + failures();
            reopenTrack();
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
            scanDone = done;
            scanTotal = total;
            message = "Читаем теги · " + done + " из " + total;
            notifyChange();
        });
    }

    boolean waitingForMedia() { return mediaRefresh != null && mediaRefresh.pending(); }
    String originalSignature;

    void openFromPlayer(Context context, Uri media, String expected) {
        search = "";
        filter = 0;
        reopen = null;
        showDetail = true;
        submit("Открываем трек из Retro Personal…", false,
                () -> PlayerEditor.resolve(context, files, media, expected), track -> {
            Row row = new Row(track);
            rows.add(row);
            byUri.put(track.uri(), row);
            open(row);
        });
    }

    void acceptExternal(Workspace edited) {
        if (busy || edited.detail == null) return;
        var incoming = edited.detail;
        Row row = byUri.get(incoming.row().track.uri());
        if (row == null) return;
        queue.remove(row.key);
        if (edited.queue.containsKey(row.key)) queue.put(row.key, edited.queue.get(row.key));
        if (incoming.readFailure() == null) {
            row.update(incoming.tags());
            if (detail != null && detail.row() == row) {
                detail = new Detail(row, incoming.tags(), incoming.backup(), null);
                queued = edited.queued;
                resetCatalog();
                setDraftFromTags();
            }
            listRevision++;
            notifyChange();
        }
    }

    void open(Row row) {
        if (busy) return;
        if (detail != null && detail.row() == row) {
            showDetail = true;
            notifyChange();
            return;
        }
        openFresh(row, false);
    }

    void refreshTrack() {
        if (detail != null && !busy) openFresh(detail.row(), true);
    }

    private void openFresh(Row row, boolean rescan) {
        showDetail = true;
        detail = null;
        queued = null;
        resetCatalog();
        detailRevision++;
        Documents.Artwork cover = cover(row);
        submit("Открываем трек…", false, () -> {
            Detail data = readDetail(row);
            if (rescan && data.readFailure() == null) {
                files.refreshMedia(row.track.uri(), data.tags().fields());
            }
            Bitmap preview = cover == null ? null : Documents.preview(cover.file(), Documents.COVER_PREVIEW_EDGE);
            return new Opened(data, preview);
        }, result -> {
            detail = result.detail();
            if (originalSignature == null) originalSignature = detail.tags().signature();
            if (cover != null) queued = new PreparedCover(cover, result.queuedPreview());
            setDraftFromTags();
            message = rescan && detail.readFailure() == null ? "Файл перечитан." : "";
            if (reviewRecognition == row) {
                reviewRecognition = null;
                recognitionNotice = audioChecks.get(row);
            }
        });
    }

    private Detail readDetail(Row row) throws Exception {
        return readDetail(row, null);
    }

    private Detail readDetail(Row row, Documents.EmbeddedCover previous) throws Exception {
        boolean backup = files.hasBackup(row.track.uri());
        try {
            return new Detail(row, files.inspect(row.track, true, previous), backup, null);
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
        if (busy || orderPreview != null || !selectedRows.isEmpty() || rows.size() < 2 || filter != 0 || !search.trim().isEmpty()) return;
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
                stamp.millis(), tags.coverImage());
    }

    void reviewLibrary(boolean saved, JSONArray receipts) {
        if (busy) return;
        var snapshot = new ArrayList<>(rows);
        var checks = new HashMap<>(audioChecks);
        submit("Проверяем библиотеку…", true, () -> {
            JSONArray payload = new JSONArray();
            for (Row row : snapshot) {
                if (cancelled.get()) return null;
                if (row.tags == null || row.error != null) {
                    payload.put(new JSONObject().put("path", row.key).put("error",true));
                    continue;
                }
                var item = fieldsCopy(row.tags.fields());
                String signature = row.tags.signature();
                item.put("path",row.key).put("file",row.track.name()).put("signature",signature)
                        .put("duration", row.tags.duration());
                var size = row.tags.fields().optJSONArray("_coverSize");
                var cover = new JSONObject().put("missing",!row.tags.hasCover());
                if (size != null) cover.put("width",size.optInt(0)).put("height",size.optInt(1));
                item.put("cover",cover);
                var check = checks.get(row);
                if (check != null && signature.equals(check.signature()) && check.result()!=null
                        && !check.result().candidates().isEmpty()) {
                    var top = check.result().candidates().get(0);
                    var match = new JSONObject().put("artist",top.artist()).put("title",top.title())
                            .put("source","Shazam · " + top.votes() + " из " + check.result().attempts())
                            .put("uncertain",top.skewed() || check.result().candidates().size()>1);
                    item.put("audio",new JSONArray().put(match));
                }
                String stored = editions.getString(row.key,"");
                if (!stored.isEmpty()) {
                    JSONObject release = new JSONObject(stored);
                    if (signature.equals(release.optString("signature"))) item.put("edition",release);
                }
                payload.put(item);
            }
            var report = files.reviewLibrary(payload,saved,receipts);
            return new Review(snapshot, report);
        }, review -> {
            reviewNotice = cancelled.get() ? null : review;
            message = reviewNotice == null ? "Проверка остановлена." : "Проверено треков · " + snapshot.size();
        });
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

    void suggestRename() {
        if (detail == null || detail.readFailure() != null || busy) return;
        Detail selected = detail;
        submit("Подготавливаем новое имя…", false,
                () -> files.renameSuggestion(selected.row().track, selected.tags().fields()), name -> {
            renameNotice = name;
            message = "";
        });
    }

    void rename(String name) {
        if (detail == null || detail.readFailure() != null || busy) return;
        Detail selected = detail;
        Row row = selected.row();
        Documents.Track old = row.track;
        String oldKey = row.key;
        submit("Переименовываем файл…", false, () -> {
            Documents.Rename result = files.rename(old, selected.tags().signature(), name);
            Row replacement = new Row(result.track());
            try {
                return new Renamed(result, readDetail(replacement, selected.tags().coverImage()));
            } catch (Exception error) {
                return new Renamed(result, new Detail(replacement, new Documents.Tags(selected.tags().fields(),
                        selected.tags().duration(), selected.tags().hasCover(), result.signature(),
                        selected.tags().modified(), selected.tags().coverImage()), false, errorText(error)));
            }
        }, renamed -> {
            Documents.Rename result = renamed.result();
            Detail refreshed = renamed.refreshed();
            byUri.remove(old.uri());
            row.track = result.track();
            row.key = Documents.identity(row.track.uri());
            byUri.put(row.track.uri(), row);
            if (folder == null && !old.uri().equals(row.track.uri())) {
                for (int i = 0; i < pickedFiles.size(); i++) {
                    if (pickedFiles.get(i).equals(old.uri())) pickedFiles.set(i, row.track.uri());
                }
                var items = new JSONArray();
                for (Uri uri : pickedFiles) items.put(uri.toString());
                preferences.edit().putString("files", items.toString()).apply();
            }
            Documents.Artwork previous = queue.remove(oldKey);
            if (previous != null) {
                String signature = previous.signature().equals(selected.tags().signature()) && refreshed.readFailure() == null
                        ? refreshed.tags().signature() : previous.signature();
                Documents.Artwork next = new Documents.Artwork(previous.file(), previous.mime(), previous.width(),
                        previous.height(), signature);
                queue.put(row.key, next);
                if (queued != null) queued = new PreparedCover(next, queued.preview());
                saveQueue();
            }
            String verdict = coverVerdicts.getString(oldKey, "");
            if (verdict.equals(selected.tags().signature()) && refreshed.readFailure() == null) {
                coverVerdicts.edit().remove(oldKey).putString(row.key, refreshed.tags().signature()).apply();
            }
            detail = new Detail(row, refreshed.tags(), refreshed.backup(), refreshed.readFailure());
            setDraftFromTags();
            reorder();
            rememberView(editorTab);
            message = result.warning().isEmpty() ? "Имя файла обновлено. Дата изменения сохранена."
                    : result.warning();
        });
    }

    record Album(String artist, String name, String scope) {}

    private static String albumScope(JSONObject fields) {
        return LibraryText.scope(fields.optString("date"), fields.optString("tracknumber"), fields.optString("discnumber"));
    }

    Map<Album, List<Row>> albumGroups() {
        var groups = new LinkedHashMap<Album, List<Row>>();
        var names = new LinkedHashMap<String, Album>();
        for (Row row : rows) {
            if (row.tags == null || row.error != null) continue;
            JSONObject fields = row.tags.fields();
            String artist = fields.optString("albumartist").trim();
            if (artist.isEmpty()) artist = fields.optString("artist").trim();
            String name = LibraryText.base(fields.optString("album"));
            if (artist.isEmpty() || name.isEmpty()) continue;
            String scope = albumScope(fields);
            var proposed = new Album(artist, name, scope);
            String key = (artist + "\n" + name + "\n" + scope).toLowerCase(Locale.ROOT);
            var album = names.computeIfAbsent(key, ignored -> proposed);
            groups.computeIfAbsent(album, ignored -> new ArrayList<>()).add(row);
        }
        groups.values().removeIf(group -> group.stream()
                .map(row -> row.tags.fields().optString("album")).distinct().limit(2).count() < 2
                && !LibraryText.repeatedType(group.get(0).tags.fields().optString("album")));
        return groups;
    }

    private static String albumKey(JSONObject fields) {
        String artist = fields.optString("albumartist").trim();
        if (artist.isEmpty()) artist = fields.optString("artist").trim();
        String base = LibraryText.base(fields.optString("album"));
        if (artist.isEmpty() || artist.equalsIgnoreCase("Various Artists") || base.isEmpty()) return "";
        String scope = albumScope(fields);
        return (artist + "\n" + base + (scope.isEmpty() ? "" : "\n" + scope)).toLowerCase(Locale.ROOT);
    }

    private void rememberAlbum(JSONObject fields, boolean explicit) {
        String key = albumKey(fields);
        if (key.isEmpty()) return;
        String name = fields.optString("album");
        String title = fields.optString("title").trim().toLowerCase(Locale.ROOT);
        if (explicit) {
            albumChoices.edit().putString("choice:" + key, name).apply();
        } else if (!title.isEmpty()) {
            String previous = albumChoices.getString("sample:" + key, "");
            String otherTitle = albumChoices.getString("title:" + key, "");
            var edit = albumChoices.edit();
            if (previous.equals(name) && !otherTitle.equals(title)) edit.putString("learned:" + key, name);
            else if (!previous.equals(name)) edit.remove("learned:" + key);
            edit.putString("sample:" + key, name).putString("title:" + key, title).apply();
        }
    }

    String preferredAlbum(JSONObject fields) {
        String key = albumKey(fields);
        if (key.isEmpty()) return "";
        return albumChoices.getString("choice:" + key, albumChoices.getString("learned:" + key, ""));
    }

    void renameAlbum(List<Row> group, String name) {
        if (busy) return;
        var changes = new LinkedHashMap<Row, String>();
        for (Row row : group) {
            if (!name.equals(row.tags.fields().optString("album"))) changes.put(row, row.tags.signature());
        }
        if (changes.isEmpty()) {
            rememberAlbum(group.get(0).tags.fields(), true);
            setMessage("Название сохранено для этого альбома.");
            return;
        }
        Detail opened = detail;
        submit("Обновляем название альбома…", true, () -> {
            int saved = 0;
            int processed = 0;
            boolean access = false;
            for (var entry : changes.entrySet()) {
                if (cancelled.get()) break;
                Row row = entry.getKey();
                try {
                    var updates = new JSONObject().put("album", name);
                    Documents.Save result = files.edit(row.track, entry.getValue(), updates, null, null);
                    if (result == Documents.Save.ACCESS_REQUIRED) {
                        access = true;
                        break;
                    }
                    if (result == Documents.Save.DATE_BLOCKED) {
                        throw new IllegalStateException("Хранилище не позволяет сохранить дату файла.");
                    }
                    boolean visible = opened != null && opened.row() == row;
                    var tags = files.inspect(row.track, visible);
                    boolean backup = visible && files.hasBackup(row.track.uri());
                    ui.post(() -> {
                        if (advanceQueue(row, entry.getValue(), tags.signature())) saveQueue();
                        row.update(tags);
                        row.error = null;
                        if (visible) {
                            detail = new Detail(row, tags, backup, null);
                            setDraftFromTags();
                        }
                        listRevision++;
                    });
                    saved++;
                } catch (Exception error) {
                    String reason = errorText(error);
                    ui.post(() -> {
                        row.error = reason;
                        listRevision++;
                    });
                }
                int count = ++processed;
                ui.post(() -> setMessage("Проверено треков · " + count + " из " + changes.size()));
            }
            return new int[]{saved, access ? 1 : 0};
        }, result -> {
            message = (cancelled.get() ? "Остановлено. " : "") + "Обновлено треков · " + result[0]
                    + " из " + changes.size();
            if (result[0] == changes.size()) rememberAlbum(group.get(0).tags.fields(), true);
            if (result[1] == 1) storageNotice = new StorageRequest(() -> renameAlbum(group, name), false);
            else if (!cancelled.get() && result[0] < changes.size()) message += ". Проверьте фильтр «Ошибки».";
        });
    }

    void save(Uri export, boolean coverOnly) {
        if (detail == null || detail.readFailure() != null || busy) return;
        Detail selected = detail;
        JSONObject evidence = coverOnly ? null : draftEdition;
        JSONObject updates = coverOnly ? new JSONObject() : fieldsCopy(draft);
        Documents.Artwork cover = coverOnly ? cover(selected.row()) : null;
        if (coverOnly && (cover == null || !cover.signature().equals(selected.tags().signature()))) {
            setMessage("Выберите обложку заново перед сохранением копии.");
            return;
        }
        submit(export == null ? "Сохраняем теги…" : "Сохраняем копию…", false, () -> {
            JSONObject changed = new JSONObject();
            for (String field : FIELDS) {
                if (updates.has(field) && !updates.optString(field).equals(selected.tags().fields().optString(field))) {
                    put(changed, field, updates.optString(field));
                }
            }
            Documents.Save result = files.edit(selected.row().track, selected.tags().signature(), files.clean(changed), cover, export);
            return new Saved(result, result == Documents.Save.UPDATED ? readDetail(selected.row()) : null);
        }, saved -> {
            if (saved.refreshed() != null) {
                if (advanceQueue(selected.row(), selected.tags().signature(), saved.refreshed().tags().signature())) {
                    saveQueue();
                }
                detail = saved.refreshed();
                if (detail.readFailure() == null && !coverOnly
                        && !updates.optString("album").equals(selected.tags().fields().optString("album"))
                        && !updates.optString("album").equals(proposedAlbum)) {
                    rememberAlbum(detail.tags().fields(), false);
                }
                proposedAlbum = null;
                setDraftFromTags();
            } else if (saved.result() == Documents.Save.UNCHANGED) {
                draft = fieldsCopy(selected.tags().fields());
                detailRevision++;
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
            if (evidence != null && (saved.result() == Documents.Save.UPDATED || saved.result() == Documents.Save.UNCHANGED)
                    && detail != null && detail.readFailure() == null) {
                put(evidence, "signature", detail.tags().signature());
                editions.edit().putString(detail.row().key, evidence.toString()).apply();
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

    void deleteTrackBackup(Detail selected) {
        if (selected == null || detail != selected || !selected.backup() || busy) return;
        submit("Удаляем резервную копию трека…", false, () -> {
            files.deleteBackup(selected.row().track.uri());
            return null;
        }, unused -> {
            if (detail == selected) {
                detail = new Detail(selected.row(), selected.tags(), false, selected.readFailure());
                detailRevision++;
            }
            message = "Резервная копия трека удалена.";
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
        draftEdition = null;
        proposedAlbum = null;
        releaseNotice = null;
        showReleaseResults = false;
        showCoverResults = false;
    }

    private void replaceCoverResults(List<ReleaseCatalog.Cover> results) {
        for (ReleaseCatalog.Cover cover : candidates) cover.cachedImage().delete();
        candidates = results;
    }

    ReleaseCatalog.Query catalogQuery(String artist, String title, String edition) {
        String number = draft.optString("tracknumber").split("/", 2)[0].trim();
        int position = number.matches("[0-9]{1,6}") ? Integer.parseInt(number) : 0;
        return new ReleaseCatalog.Query(artist.trim(), title.trim(), edition.trim(), draft.optString("album").trim(),
                Math.round(detail.tags().duration() * 1000), position);
    }

    void inspectPublication(String address) {
        if (detail == null || busy) return;
        Detail selected = detail;
        JSONObject local = new JSONObject();
        for (String field : new String[]{"title", "artist", "label", "album"}) put(local, field, draft.optString(field));
        put(local, "duration", selected.tags().duration());
        ReleaseCatalog request = catalog.newSearch();
        searchTask = request;
        busy = canCancel = true;
        setMessage("Читаем публикацию SoundCloud…");
        SEARCH.execute(() -> {
            if (request.stopped()) return;
            try {
                JSONObject result;
                if (address == null) {
                    var links = files.publicationLinks(request, local);
                    result = new JSONObject().put("links", links);
                } else {
                    String url = files.publicationUrl(address);
                    result = files.reviewPublication(request.publication(url), url, local);
                }
                ui.post(() -> {
                    if (searchTask != request) return;
                    searchTask = null;
                    busy = canCancel = false;
                    if (detail == selected) publicationNotice = result;
                    setMessage("");
                });
            } catch (Exception error) {
                ui.post(() -> {
                    if (searchTask != request) return;
                    searchTask = null;
                    busy = canCancel = false;
                    setMessage("Не удалось прочитать публикацию. Проверьте полную ссылку SoundCloud и доступ к странице.");
                });
            }
        });
    }

    void searchReleases(ReleaseCatalog.Query query) {
        if (detail == null || busy) return;
        reconcileCancelled.set(true);
        ReleaseCatalog request = catalog.newSearch();
        searchTask = request;
        busy = canCancel = true;
        setMessage("Ищем релизы в трёх каталогах…");
        SEARCH.execute(() -> {
            if (request.stopped()) return;
            try {
                var result = request.releases(query, request::stopped);
                ui.post(() -> {
                    if (searchTask != request) return;
                    searchTask = null;
                    busy = canCancel = false;
                    showReleases(result);
                    notifyChange();
                });
            } catch (RuntimeException error) {
                ui.post(() -> {
                    if (searchTask != request) return;
                    searchTask = null;
                    busy = canCancel = false;
                    setMessage(errorText(error));
                });
            }
        });
    }

    private void showReleases(ReleaseCatalog.Result<ReleaseCatalog.Edition> result) {
        releases = result.items();
        showReleaseResults = !releases.isEmpty();
        String found = releases.isEmpty() ? "Релизы для этого трека не найдены." : "Найдено релизов · " + releases.size();
        message = result.warning().isEmpty() ? found
                : releases.isEmpty() ? result.warning() : found + "\n" + result.warning();
        detailRevision++;
    }

    void recognizeAudio(List<Row> requested) {
        if (busy || requested.isEmpty()) return;
        var targets = new ArrayList<>(new LinkedHashSet<>(requested));
        recognitionTotal = targets.size();
        recognitionDone = 0;
        submit("Подготавливаем распознавание…", true, () -> {
            var completed = new ArrayList<RecognitionCheck>();
            for (Row row : targets) {
                if (cancelled.get()) break;
                String signature = "";
                try {
                    signature = files.signature(row.track);
                    int number = completed.size() + 1;
                    double duration = row.tags == null ? 0 : row.tags.duration();
                    AudioRecognition.Result result = recognition.recognize(row.track.uri(), duration, cancelled::get,
                            progress -> ui.post(() -> setMessage(progress + "\nТрек " + number + " из " + targets.size())));
                    if (cancelled.get()) break;
                    if (!signature.equals(files.signature(row.track))) {
                        throw new IllegalStateException("Файл изменился во время распознавания. Повторите поиск.");
                    }
                    completed.add(new RecognitionCheck(row, signature, result, ""));
                    if (result.warning().contains("ограничил")) break;
                } catch (Exception error) {
                    if (cancelled.get()) break;
                    completed.add(new RecognitionCheck(row, signature, null, errorText(error)));
                }
                int done = completed.size();
                ui.post(() -> {
                    recognitionDone = done;
                    setMessage("Распознавание · " + done + " из " + targets.size());
                });
            }
            return completed;
        }, completed -> {
            recognitionDone = completed.size();
            recognitionTotal = 0;
            for (RecognitionCheck check : completed) audioChecks.put(check.row(), check);
            int matched = 0;
            for (RecognitionCheck check : completed) {
                if (check.result() != null && !check.result().candidates().isEmpty()) matched++;
            }
            message = (cancelled.get() ? "Остановлено" : "Распознавание завершено")
                    + " · найдено " + matched + " из " + completed.size();
            if (targets.size() == 1 && !completed.isEmpty() && selectedRows.isEmpty()) recognitionNotice = completed.get(0);
            else if (!completed.isEmpty()) recognitionBatchNotice = completed;
            detailRevision++;
        });
    }

    void reviewAudio(RecognitionCheck check) {
        if (busy || !rows.contains(check.row())) return;
        selectedRows.clear();
        if (detail != null && detail.row() == check.row()) {
            showDetail = true;
            recognitionNotice = check;
            notifyChange();
        } else {
            reviewRecognition = check.row();
            open(check.row());
        }
    }

    void compareAudio(List<Row> requested) {
        if (busy || requested.size() < 2) return;
        var targets = new ArrayList<>(requested);
        Row reference = targets.remove(0);
        recognitionTotal = targets.size();
        recognitionDone = 0;
        submit("Сравниваем звучание выбранных треков…", true, () -> {
            var results = new ArrayList<LocalComparison>();
            var windows = new AudioRecognition.ReferenceWindows();
            String referenceSignature = files.signature(reference.track);
            for (Row row : targets) {
                if (cancelled.get()) break;
                try {
                    String signature = files.signature(row.track);
                    AudioRecognition.Comparison match = recognition.compare(reference.track.uri(), row.track.uri(), windows, cancelled::get);
                    if (!signature.equals(files.signature(row.track)) || !referenceSignature.equals(files.signature(reference.track))) {
                        throw new IllegalStateException("Файл изменился во время сравнения.");
                    }
                    results.add(new LocalComparison(reference, row, match, ""));
                } catch (Exception error) {
                    if (cancelled.get()) break;
                    results.add(new LocalComparison(reference, row, null, errorText(error)));
                }
                int done = results.size();
                ui.post(() -> {
                    recognitionDone = done;
                    setMessage("Сравниваем звучание · " + done + " из " + targets.size());
                });
            }
            return results;
        }, results -> {
            recognitionDone = results.size();
            recognitionTotal = 0;
            if (!results.isEmpty()) comparisonNotice = results;
            message = (cancelled.get() ? "Сравнение остановлено" : "Сравнение завершено")
                    + " · " + results.size() + " из " + targets.size();
        });
    }

    void useAudioMatch(RecognitionCheck check, AudioRecognition.Candidate candidate) {
        if (detail == null || busy || detail.row() != check.row()) return;
        if (!detail.tags().signature().equals(check.signature())) {
            setMessage("Трек изменился. Выберите «Перечитать файл» в меню и повторите распознавание.");
            return;
        }
        ReleaseCatalog.Query original = catalogQuery(detail.tags().fields().optString("artist"),
                detail.tags().fields().optString("title"), "");
        boolean same = ReleaseCatalog.matches(original, candidate.title(), candidate.artist());
        JSONObject updates = fieldsCopy(draft);
        put(updates, "title", candidate.title());
        put(updates, "artist", candidate.artist());
        if (!same) {
            for (String field : new String[]{"album", "albumartist", "date", "tracknumber", "discnumber", "remixer"}) {
                put(updates, field, "");
            }
        }
        if (!candidate.album().isEmpty() && (!same || updates.optString("album").isEmpty())) put(updates, "album", candidate.album());
        if (!candidate.year().isEmpty() && (!same || updates.optString("date").isEmpty())) put(updates, "date", candidate.year());
        String remixer = ReleaseCatalog.remixer(candidate.title());
        if (!remixer.isEmpty()) put(updates, "remixer", remixer);
        submit("Подготавливаем найденные теги…", false, () -> files.clean(updates), formatted -> {
            if (!same) resetCatalog();
            draft = formatted;
            showDetail = true;
            detailRevision++;
            message = "Результат по звучанию в черновике. Проверьте релиз и подтвердите теги галочкой.";
        });
    }

    void rereadSelected(List<Row> requested) {
        if (busy || requested.isEmpty()) return;
        var targets = new ArrayList<>(requested);
        submit("Перечитываем теги выбранных треков…", true, () -> {
            int count = 0;
            for (Row row : targets) {
                if (cancelled.get()) break;
                try {
                    Documents.Tags tags = files.inspect(row.track, false);
                    ui.post(() -> {
                        row.update(tags);
                        row.error = null;
                        loadVerdict(row, tags);
                        listRevision++;
                    });
                } catch (Exception error) {
                    String failure = errorText(error);
                    ui.post(() -> {
                        row.error = failure;
                        listRevision++;
                    });
                }
                int done = ++count;
                ui.post(() -> setMessage("Перечитываем теги · " + done + " из " + targets.size()));
            }
            return count;
        }, done -> {
            reorder();
            listRevision++;
            message = "Прочитано · " + done + " из " + targets.size();
        });
    }

    void resolveRelease(ReleaseCatalog.Edition edition) {
        if (detail == null || busy || !releases.contains(edition)) return;
        JSONObject local = detail.tags().fields();
        submit("Читаем треклист релиза…", true, () -> {
            ReleaseCatalog.Choice choice = catalog.resolve(edition, cancelled::get, files);
            if (choice == null) return null;
            JSONObject formatted = files.releaseFields(new JSONObject(choice.tags()),
                    choice.tags().getOrDefault("_trackItems", "[]"), choice.tags().getOrDefault("_albumItems", "[]"));
            var tags = new LinkedHashMap<String, String>();
            for (String field : FIELDS) tags.put(field, formatted.optString(field));
            String preferred = preferredAlbum(formatted);
            if (!preferred.isEmpty()) tags.put("album", preferred);
            String review = files.reviewEdition(local, formatted, choice.later(), choice.types());
            if (!tags.get("label").isEmpty()) {
                review = (review + " " + files.imprintHistory(tags.get("label"), formatted.optString("date"))).trim();
                String warning = files.imprintWarning(local, choice);
                if (!warning.isEmpty()) {
                    review = (review + " " + tags.remove("label") + " · " + warning).trim();
                }
            }
            JSONObject history = files.historyPreview(edition, formatted);
            Map<String, String> storeTags = null;
            if (history.has("artist") && (!formatted.optString("artist").equals(history.optString("artist"))
                    || !formatted.optString("albumartist").equals(history.optString("albumartist")))) {
                storeTags = new LinkedHashMap<>(tags);
                for (String field : new String[]{"artist", "albumartist"}) tags.put(field, history.optString(field));
            }
            review = (history.optString("note") + " " + review).trim();
            boolean preserved = false;
            for (String field : new String[]{"artist", "albumartist", "remixer"}) {
                String original = local.optString(field);
                if (!original.contains(";")) continue;
                tags.put(field, original);
                if (storeTags != null) storeTags.put(field, original);
                preserved = true;
            }
            if (preserved) review = (review + " Поля с несколькими значениями сохранены. Измените их вручную в редакторе.").trim();
            if (tags.equals(storeTags)) storeTags = null;
            return new ReleaseCatalog.Choice(choice.edition(), tags, choice.barcode(), choice.later(), choice.types(), review, storeTags);
        }, choice -> {
            if (cancelled.get()) message = "Запрос остановлен.";
            else {
                releaseNotice = choice;
                message = "";
            }
        });
    }

    void useRelease(ReleaseCatalog.Choice choice, Map<String, String> tags) {
        if (detail == null || busy || !releases.contains(choice.edition())) return;
        for (String field : FIELDS) {
            String value = tags.get(field);
            if (value != null && !value.isEmpty()) put(draft, field, value);
        }
        proposedAlbum = choice.tags().get("album");
        chosenEdition = choice.edition();
        draftEdition = new JSONObject(tags);
        put(draftEdition, "source", chosenEdition.provider().label + " · " + chosenEdition.id());
        put(draftEdition, "duration", chosenEdition.length()/1000.0);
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
                    message = candidates.isEmpty() && result.warning().isEmpty() ? empty : result.warning();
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
            Bitmap preview = Documents.preview(artwork.file(), Documents.COVER_PREVIEW_EDGE);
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
        applyQueueFor(only == null ? null : Collections.singleton(only));
    }

    void applyQueueFor(Set<Row> selected) {
        var batch = new ArrayList<BatchRow>();
        for (Row row : rows) {
            Documents.Artwork cover = cover(row);
            if (cover != null && (selected == null || selected.contains(row))) batch.add(new BatchRow(row, cover));
        }
        int total = batch.size();
        if (total == 0 || busy) return;
        Detail opened = detail;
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
                    refreshWrittenCover(row, opened != null && opened.row() == row);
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
                storageNotice = new StorageRequest(() -> applyQueueFor(selected), false);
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
                row.error = "Обложка вшита. Выберите «Перечитать файл» в меню, чтобы обновить карточку.";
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
        String[] words = LibraryText.key(search).split(" ");
        var result = new ArrayList<Row>();
        for (Row row : rows) {
            if (filter == ARTISTS) {
                if (row.tags == null) continue;
                if (row.participants == null) {
                    var fields = row.tags.fields();
                    row.participants = LibraryText.participants(fields.optString("artist"),
                            fields.optString("remixer"), fields.optString("title"));
                }
                if (!LibraryText.contains(row.participants, words)) continue;
            } else if (!LibraryText.contains(row.search, words)) continue;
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
        if (searchTask != null) {
            searchTask.stop();
            searchTask = null;
            busy = canCancel = false;
            setMessage("Поиск остановлен.");
            return;
        }
        cancelled.set(true);
        setMessage("Останавливаем после текущего файла или запроса…");
    }

    void close() {
        if (searchTask != null) cancel();
        reconcileCancelled.set(true);
        if (canCancel) cancelled.set(true);
        listener = null;
        discardCoverPreview();
        replaceCoverResults(new ArrayList<>());
    }

    private <T> void submit(String progress, boolean canCancel, Task<T> task, Consumer<T> success) {
        if (busy) return;
        scanDone = scanTotal = 0;
        mediaRefresh = files.beginRefresh(() -> {
            if (!busy && listener != null) listener.run();
        });
        reconcileCancelled.set(true);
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
                    recognitionTotal = 0;
                    setMessage(failure);
                });
            }
        });
    }

    void setMessage(String text) {
        if (!busy) mediaRefresh = null;
        message = text;
        notifyChange();
    }

    void notifyChange() {
        if (indexed && !busy && persistedRevision != listRevision) {
            persistedRevision = listRevision;
            String source = sourceKey();
            var entries = new ArrayList<LibraryIndex.Entry>(rows.size());
            for (Row row : rows) entries.add(snapshot(row));
            WORKER.execute(() -> libraryIndex.write(source, entries));
        }
        if (listener != null) listener.run();
    }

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
