package io.github.muzzikon.tagcleaner;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;

import com.chaquo.python.PyException;
import com.chaquo.python.PyObject;
import com.chaquo.python.Python;
import com.chaquo.python.android.AndroidPlatform;

import org.json.JSONObject;
import org.json.JSONArray;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.BooleanSupplier;

final class Documents {
    static final int IMAGE_LIMIT = 16 * 1024 * 1024;
    static final int COVER_PREVIEW_EDGE = 2048;
    private static final String AUDIO_EXTENSIONS = "|mp3|flac|m4a|mp4|ogg|opus|wav|aiff|aif|";
    private static final String[] FILE_COLUMNS = {
            Document.COLUMN_DISPLAY_NAME, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS, Document.COLUMN_SIZE
    };
    private static final String[] TREE_COLUMNS = {
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS, Document.COLUMN_SIZE
    };
    private static final String[] CHILD_NAMES = {Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME};

    record Track(Uri uri, String name, long modified, boolean writable, long size) {
        Track(Uri uri, String name, long modified, boolean writable) {
            this(uri, name, modified, writable, -1);
        }

        boolean matchesCache(LibraryIndex.Entry cached) {
            Track old = cached.track();
            if (!uri.equals(old.uri()) || !name.equals(old.name()) || modified != old.modified()
                    || writable != old.writable() || cached.tags() == null) return false;
            if (size < 0) return true;
            // Use the size actually read after the last edit, including older index files.
            try {
                return size == new JSONArray(cached.tags().signature()).getLong(2);
            } catch (org.json.JSONException invalid) {
                return false;
            }
        }
    }
    record Tags(JSONObject fields, double duration, boolean hasCover, String signature, long modified, EmbeddedCover coverImage) {}
    record EmbeddedCover(Bitmap bitmap, int width, int height, String digest) {}
    record Artwork(File file, String mime, int width, int height, String signature) {}
    record CatalogPreview(Bitmap bitmap, int width, int height) {}
    record BackupStats(int count, long bytes) {}
    record Rename(Track track, String signature, String warning) {}
    enum Save { UNCHANGED, UPDATED, COPIED, DATE_BLOCKED, ACCESS_REQUIRED }

    private final Context context;
    private final ContentResolver resolver;
    private final File workspace;
    private final File backups;
    private final File artwork;
    private final File artworkPreview;
    private PyObject python;
    private MediaRefresh refresh;

    MediaRefresh beginRefresh(Runnable changed) {
        return refresh = new MediaRefresh(context, changed);
    }

    void refreshMedia(Uri document, JSONObject tags) {
        if (refresh == null) return;
        if (localDateAccess(document) == null) refresh.unsupported();
        else refresh.request(document, tags);
    }

    Documents(Context context) {
        this.context = context;
        resolver = context.getContentResolver();
        workspace = new File(context.getCacheDir(), "audio");
        backups = new File(context.getFilesDir(), "originals");
        artwork = new File(context.getFilesDir(), "queue");
        artworkPreview = new File(context.getCacheDir(), "cover-preview");
    }

    static synchronized PyObject sharedModule(Context context) {
        if (!Python.isStarted()) Python.start(new AndroidPlatform(context.getApplicationContext()));
        return Python.getInstance().getModule("mobile_tags");
    }

    private PyObject python() throws IOException {
        if (python == null) {
            // This cache can contain staging files left by a terminated process.
            makeDirectory(workspace);
            removeTemporaryFiles(workspace);
            File[] abandoned = backups.listFiles(file -> file.isDirectory() && file.getName().startsWith("staging-"));
            if (abandoned != null) {
                for (File temporary : abandoned) {
                    removeTemporaryFiles(temporary);
                    temporary.delete();
                }
            }
            python = sharedModule(context);
        }
        return python;
    }

    List<Track> fromTree(Uri tree, BooleanSupplier cancelled) throws IOException {
        var tracks = new ArrayList<Track>();
        var visited = new HashSet<String>();
        var pending = new ArrayDeque<String>();
        String root = DocumentsContract.getTreeDocumentId(tree);
        pending.add(root);
        visited.add(root);
        while (!pending.isEmpty() && !cancelled.getAsBoolean()) {
            Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, pending.remove());
            try (Cursor cursor = resolver.query(children, TREE_COLUMNS, null, null, null)) {
                if (cursor == null) throw new IOException("Не удалось прочитать папку.");
                while (!cancelled.getAsBoolean() && cursor.moveToNext()) {
                    String id = cursor.getString(0);
                    if (id == null || !visited.add(id)) continue;
                    if (Document.MIME_TYPE_DIR.equals(cursor.getString(2))) {
                        pending.add(id);
                    } else {
                        String name = cursor.getString(1);
                        if (supported(name)) {
                            tracks.add(track(DocumentsContract.buildDocumentUriUsingTree(tree, id),
                                    name, cursor.getLong(3), cursor.getInt(4), size(cursor, 5)));
                        }
                    }
                }
            }
        }
        return sorted(tracks);
    }

    List<Track> fromFiles(List<Uri> files, BooleanSupplier cancelled) {
        var tracks = new ArrayList<Track>();
        Set<Uri> seen = new HashSet<>();
        for (Uri uri : files) {
            if (cancelled.getAsBoolean()) break;
            if (!seen.add(uri)) continue;
            try (Cursor cursor = resolver.query(uri, FILE_COLUMNS, null, null, null)) {
                if (cursor != null && cursor.moveToFirst() && supported(cursor.getString(0))) {
                    tracks.add(track(uri, cursor.getString(0), cursor.getLong(1), cursor.getInt(2), size(cursor, 3)));
                }
            } catch (SecurityException ignored) {
                // A persisted grant can be revoked independently for each file.
            }
        }
        return sorted(tracks);
    }

    private static List<Track> sorted(List<Track> tracks) {
        tracks.sort(Comparator.comparingLong(Track::modified).reversed()
                .thenComparing(Track::name, String.CASE_INSENSITIVE_ORDER));
        return tracks;
    }

    private static long size(Cursor cursor, int column) {
        return cursor.getColumnCount() <= column || cursor.isNull(column) ? -1 : cursor.getLong(column);
    }

    private static Track track(Uri uri, String name, long modified, int flags, long size) {
        return new Track(uri, name, modified, (flags & Document.FLAG_SUPPORTS_WRITE) != 0, size);
    }

    static boolean supported(String name) {
        if (name == null) return false;
        int dot = name.lastIndexOf('.');
        return dot >= 0 && AUDIO_EXTENSIONS.contains("|" + name.substring(dot + 1).toLowerCase(Locale.ROOT) + "|");
    }

    Tags inspect(Track track, boolean preview) throws Exception {
        return inspect(track, preview, null);
    }

    Tags inspect(Track track, boolean preview, EmbeddedCover previous) throws Exception {
        PyObject engine = python();
        File image = preview ? File.createTempFile("preview-", ".image", workspace) : null;
        try {
            for (int attempt = 0; ; attempt++) {
                try (ParcelFileDescriptor descriptor = open(track.uri(), "r")) {
                    var data = new JSONObject(engine.callAttr("inspect", descriptor.getFd(), track.name(),
                            image == null ? "" : image.getPath(), previous == null ? "" : previous.digest()).toString());
                    String digest = data.optString("cover_digest");
                    EmbeddedCover cover = null;
                    if (previous != null && !digest.isEmpty() && digest.equals(previous.digest())) {
                        cover = previous;
                    } else if (image != null && image.length() != 0) {
                        cover = embeddedCover(image, digest);
                    }
                    data.getJSONObject("tags").put("_coverSize",data.getJSONArray("cover_size"));
                    return new Tags(data.getJSONObject("tags"), data.getDouble("duration"),
                            data.getBoolean("cover"), data.getString("signature"), data.getLong("modified"), cover);
                } catch (PyException error) {
                    String message = error.getMessage();
                    if (attempt >= 3 || message == null || !message.endsWith("Файл изменился во время чтения.")) {
                        throw error;
                    }
                    // Closing a writable Android document can trigger a deferred provider refresh.
                    Thread.sleep(100L * (attempt + 1));
                }
            }
        } finally {
            if (image != null) image.delete();
        }
    }

    JSONObject positions(String provider, JSONObject album, String song, org.json.JSONArray tracks) throws Exception {
        return new JSONObject(python().callAttr("edition_numbers", provider, album.toString(), song,
                tracks == null ? "[]" : tracks.toString()).toString());
    }

    JSONObject reviewLibrary(org.json.JSONArray payload, boolean saved, org.json.JSONArray receipts) throws Exception {
        File decisions = new File(context.getFilesDir(), "library-review.json");
        return new JSONObject(python().callAttr("review_library", payload.toString(), decisions.getPath(),
                saved, receipts.toString()).toString());
    }

    JSONObject releaseFields(JSONObject tags, String trackItems, String albumItems) throws Exception {
        return new JSONObject(python().callAttr("release_fields", tags.toString(), trackItems, albumItems).toString());
    }

    JSONObject historyPreview(ReleaseCatalog.Edition edition, JSONObject selected) throws Exception {
        return new JSONObject(python().callAttr("history_preview", edition.provider().name(), edition.id(),
                edition.trackId(), selected.toString()).toString());
    }

    org.json.JSONArray publicationLinks(ReleaseCatalog request, JSONObject local) throws Exception {
        return request.publicationLinks(context, local.getString("artist"), local.getString("title"));
    }

    String publicationUrl(String value) throws Exception {
        return python().callAttr("publication_url", value).toString();
    }

    JSONObject reviewPublication(String page, String url, JSONObject local) throws Exception {
        return new JSONObject(python().callAttr("publication_review", page, url, local.toString()).toString());
    }

    String imprintHistory(String name, String date) throws Exception {
        return python().callAttr("label_history_note", name, date).toString();
    }

    String imprintWarning(JSONObject local, ReleaseCatalog.Choice choice) throws Exception {
        return python().callAttr("label_warning", local.toString(), choice.edition().id(),
                choice.barcode(), choice.tags().getOrDefault("_catalog", "")).toString();
    }

    String reviewEdition(JSONObject local, JSONObject selected, boolean later, String types) throws Exception {
        return python().callAttr("review_edition", local.toString(), selected.toString(), later, types).toString();
    }

    JSONObject clean(JSONObject fields) throws Exception {
        return new JSONObject(python().callAttr("cleanup", fields.toString()).toString());
    }

    String renameSuggestion(Track track, JSONObject savedTags) throws Exception {
        return python().callAttr("rename_suggestion", track.name(), savedTags.toString()).toString();
    }

    Rename rename(Track track, String expected, String name) throws Exception {
        python().callAttr("check_filename", track.name(), name);
        if (name.equals(track.name())) throw new IOException("Файл уже имеет это имя.");
        if (!"com.android.externalstorage.documents".equals(track.uri().getAuthority())) {
            throw new IOException("Для переименования откройте локальную папку с музыкой.");
        }
        try (Cursor cursor = resolver.query(track.uri(), FILE_COLUMNS, null, null, null)) {
            if (cursor == null || !cursor.moveToFirst() || (cursor.getInt(2) & Document.FLAG_SUPPORTS_RENAME) == 0) {
                throw new IOException("Хранилище не разрешает переименование этого файла.");
            }
            if (!track.name().equals(cursor.getString(0))) throw new IOException("Имя файла изменилось. Пересканируйте библиотеку.");
        }
        checkRenameCollision(track, name);
        if (!expected.equals(signature(track))) throw new IOException("Файл изменился. Выберите «Перечитать файл» в меню.");
        Uri renamed = DocumentsContract.renameDocument(resolver, track.uri(), name);
        if (renamed == null) throw new IOException("Хранилище отказало в переименовании.");
        if (DocumentsContract.isTreeUri(track.uri())) {
            renamed = DocumentsContract.buildDocumentUriUsingTree(track.uri(), DocumentsContract.getDocumentId(renamed));
        }
        Track destination = readTrack(renamed, name, track);
        try {
            if (!name.equals(destination.name())) throw new IOException("В папке уже есть файл с таким именем.");
            String current = verifyRename(destination, expected);
            String warning = migrateBackup(track.uri(), renamed);
            persistRenamed(renamed);
            refreshMedia(renamed, null);
            return new Rename(destination, current, warning);
        } catch (Exception failure) {
            String warning = "Переименование отменено. " + failure.getMessage();
            try {
                Uri restored = DocumentsContract.renameDocument(resolver, renamed, track.name());
                if (restored == null) throw new IOException("Не удалось вернуть прежнее имя.");
                if (DocumentsContract.isTreeUri(track.uri())) {
                    restored = DocumentsContract.buildDocumentUriUsingTree(track.uri(), DocumentsContract.getDocumentId(restored));
                }
                destination = readTrack(restored, track.name(), track);
                if (!track.name().equals(destination.name())) throw new IOException("Хранилище изменило имя при возврате.");
                String current = verifyRename(destination, expected);
                persistRenamed(restored);
                refreshMedia(restored, null);
                return new Rename(destination, current, warning);
            } catch (Exception rollback) {
                persistRenamed(destination.uri());
                String current = "";
                try { current = signature(destination); } catch (Exception ignored) {}
                return new Rename(destination, current, warning + " Проверьте фактическое имя: " + destination.name());
            }
        }
    }

    private Track readTrack(Uri uri, String fallback, Track source) {
        try (Cursor cursor = resolver.query(uri, FILE_COLUMNS, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) return track(uri, cursor.getString(0), cursor.getLong(1),
                    cursor.getInt(2), size(cursor, 3));
        } catch (Exception ignored) {}
        String id = DocumentsContract.getDocumentId(uri);
        int separator = Math.max(id.indexOf(':'), id.lastIndexOf('/'));
        String actual = separator < 0 ? fallback : id.substring(separator + 1);
        return new Track(uri, actual, source.modified(), source.writable());
    }

    private void checkRenameCollision(Track track, String name) throws IOException {
        String[] siblings = localSiblingNames(track);
        if (siblings != null) {
            for (String sibling : siblings) {
                if (!track.name().equals(sibling) && name.equalsIgnoreCase(sibling)) {
                    throw new IOException("В папке уже есть файл с таким именем.");
                }
            }
            return;
        }
        if (!DocumentsContract.isTreeUri(track.uri())) return;
        String id = DocumentsContract.getDocumentId(track.uri());
        int separator = Math.max(id.lastIndexOf('/'), id.lastIndexOf(':'));
        if (separator < 0) return;
        String parent = id.substring(0, separator + (id.charAt(separator) == ':' ? 1 : 0));
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(track.uri(), parent);
        try (Cursor cursor = resolver.query(children, CHILD_NAMES, null, null, null)) {
            if (cursor == null) throw new IOException("Не удалось проверить имена в папке.");
            while (cursor.moveToNext()) {
                if (!id.equals(cursor.getString(0)) && name.equalsIgnoreCase(cursor.getString(1))) {
                    throw new IOException("В папке уже есть файл с таким именем.");
                }
            }
        }
    }

    private String[] localSiblingNames(Track track) {
        if (!DocumentTimes.hasFullAccess()) return null;
        try (ParcelFileDescriptor descriptor = open(track.uri(), "r")) {
            String path = Os.readlink("/proc/self/fd/" + descriptor.getFd());
            if (!path.startsWith("/storage/") && !path.startsWith("/mnt/user/")) return null;
            var opened = Os.fstat(descriptor.getFileDescriptor());
            String[] names = verifiedSiblingNames(new File(path), track.name(), opened);
            if (names != null) return names;
            if (path.startsWith("/mnt/user/")) {
                // Android's external-storage provider may open the per-user mount instead of /storage.
                int volume = path.indexOf('/', "/mnt/user/".length());
                if (volume >= 0) {
                    return verifiedSiblingNames(new File("/storage" + path.substring(volume)), track.name(), opened);
                }
            }
        } catch (ErrnoException | IOException | SecurityException unavailable) {
            // Scoped storage and some document providers expose a different filesystem view.
        }
        return null;
    }

    private static String[] verifiedSiblingNames(File source, String filename, StructStat opened) {
        if (!filename.equals(source.getName())) return null;
        try {
            var local = Os.lstat(source.getPath());
            if (!OsConstants.S_ISREG(local.st_mode) || opened.st_dev != local.st_dev || opened.st_ino != local.st_ino) return null;
            File parent = source.getParentFile();
            String[] names = parent == null ? null : parent.list();
            if (names == null) return null;
            // The direct view must contain the selected document before it can replace the provider query.
            for (String name : names) if (filename.equals(name)) return names;
        } catch (ErrnoException | SecurityException unavailable) {
            // The same document can be inaccessible by path on scoped storage.
        }
        return null;
    }

    private String verifyRename(Track track, String original) throws Exception {
        JSONArray before = new JSONArray(original);
        String current = signature(track);
        JSONArray after = new JSONArray(current);
        for (int i = 0; i < 3; i++) {
            if (before.getLong(i) != after.getLong(i)) throw new IOException("Хранилище заменило исходный файл.");
        }
        if (before.getLong(3) != after.getLong(3)) {
            if (orderTimestamp(track, current, before.getLong(3)) != Save.UPDATED) {
                throw new IOException("Не удалось сохранить исходную дату изменения.");
            }
            current = signature(track);
            if (new JSONArray(current).getLong(3) != before.getLong(3)) {
                throw new IOException("Дата изменения не прошла проверку.");
            }
        }
        return current;
    }

    private void persistRenamed(Uri uri) {
        if (DocumentsContract.isTreeUri(uri)) return;
        try {
            resolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        } catch (SecurityException ignored) {
            // The provider may only transfer a session grant.
        }
    }

    private String migrateBackup(Uri oldUri, Uri newUri) throws Exception {
        if (identity(oldUri).equals(identity(newUri))) return "";
        File old = new File(python().callAttr("backup_path", backups.getPath(), identity(oldUri)).toString());
        if (!old.isFile()) return "";
        File target = new File(python().callAttr("backup_path", backups.getPath(), identity(newUri)).toString());
        return !target.exists() && old.renameTo(target) ? "" : "Резервная копия сохранена под прежним именем.";
    }

    Artwork prepareArtwork(Uri uri, String signature) throws IOException {
        if (!ContentResolver.SCHEME_CONTENT.equals(uri.getScheme())) {
            throw new IOException("Откройте картинку через галерею или системный выбор файлов.");
        }
        byte[] image;
        try (InputStream source = resolver.openInputStream(uri)) {
            image = readLimited(source, IMAGE_LIMIT, "Для обложки выберите картинку до 16 МиБ.");
        }
        makeDirectory(artworkPreview);
        CoverImage.Decoded decoded = CoverImage.decode(image);
        Bitmap bitmap = decoded.bitmap();
        File file = null;
        boolean saved = false;
        try {
            file = File.createTempFile("cover-", ".image", artworkPreview);
            try (var out = new FileOutputStream(file)) {
                if (!bitmap.compress(decoded.format(), 92, out)) throw new IOException("Не удалось подготовить обложку.");
                out.getFD().sync();
            }
            if (file.length() > IMAGE_LIMIT) throw new IOException("Обложка превышает допустимый размер 16 МиБ.");
            saved = true;
            return new Artwork(file, decoded.mime(), bitmap.getWidth(), bitmap.getHeight(), signature);
        } finally {
            bitmap.recycle();
            if (!saved && file != null) file.delete();
        }
    }

    Artwork prepareArtwork(byte[] image, String signature) throws IOException {
        BitmapFactory.Options options = catalogBounds(image);
        makeDirectory(artworkPreview);
        File file = File.createTempFile("cover-", ".image", artworkPreview);
        try (var out = new FileOutputStream(file)) {
            out.write(image);
            out.getFD().sync();
        } catch (IOException error) {
            file.delete();
            throw error;
        }
        return new Artwork(file, options.outMimeType, options.outWidth, options.outHeight, signature);
    }

    Artwork queueArtwork(Artwork preview) throws IOException {
        makeDirectory(artwork);
        File destination = queuedFile(preview.file().getName());
        if (destination.exists() || !preview.file().renameTo(destination)) {
            throw new IOException("Не удалось добавить обложку в очередь. Выберите её заново.");
        }
        return new Artwork(destination, preview.mime(), preview.width(), preview.height(), preview.signature());
    }

    File queuedFile(String name) {
        if (!name.matches("cover-[0-9]+\\.image")) throw new IllegalArgumentException("Неизвестная обложка.");
        return new File(artwork, name);
    }

    Save edit(Track track, String signature, JSONObject tags, Artwork cover, Uri export) throws Exception {
        if (export != null && identity(export).equals(identity(track.uri()))) {
            throw new IOException("Выберите другое имя для копии трека.");
        }
        PyObject engine = python();
        Uri destination = export == null ? track.uri() : export;
        if (export == null) makeDirectory(backups);
        boolean created = false;
        Save result = null;
        try (ParcelFileDescriptor input = open(track.uri(), "r");
             ParcelFileDescriptor outputReader = export == null ? null : open(export, "r")) {
            created = outputReader != null && outputReader.getStatSize() == 0 && input.getStatSize() > 0;
            try (ParcelFileDescriptor writer = open(destination, "rw")) {
                result = Save.valueOf(engine.callAttr("edit", input.getFd(), track.name(), signature, tags.toString(),
                        cover == null ? "" : cover.file().getPath(), cover == null ? "" : cover.mime(),
                        cover == null ? 0 : cover.width(), cover == null ? 0 : cover.height(), workspace.getPath(),
                        backups.getPath(), identity(track.uri()), outputReader == null ? -1 : outputReader.getFd(),
                        writer.getFd(), localDateAccess(destination)).toString());
            }
        } finally {
            if (created && result != Save.COPIED) discardEmptyExport(export);
        }
        if (result == Save.UPDATED || result == Save.COPIED) refreshMedia(destination, tags);
        return result;
    }

    private void discardEmptyExport(Uri export) {
        try {
            try (ParcelFileDescriptor output = open(export, "r")) {
                if (output.getStatSize() != 0) return;
            }
            // ACTION_CREATE_DOCUMENT creates a new file for this save request.
            DocumentsContract.deleteDocument(resolver, export);
        } catch (IOException | IllegalArgumentException | SecurityException | UnsupportedOperationException ignored) {
            // The provider may prohibit deleting even an empty placeholder.
        }
    }

    String signature(Track track) throws Exception {
        try (ParcelFileDescriptor descriptor = open(track.uri(), "r")) {
            return python().callAttr("describe", descriptor.getFd()).toString();
        }
    }

    Save orderTimestamp(Track track, String expected, long targetNanos) throws Exception {
        try (ParcelFileDescriptor reader = open(track.uri(), "r");
             ParcelFileDescriptor writer = open(track.uri(), "rw")) {
            return Save.valueOf(python().callAttr("order_timestamp", reader.getFd(), writer.getFd(),
                    expected, targetNanos, localDateAccess(track.uri())).toString());
        }
    }

    boolean hasBackup(Uri uri) throws Exception {
        return new File(python().callAttr("backup_path", backups.getPath(), identity(uri)).toString()).isFile();
    }

    void deleteBackup(Uri uri) throws Exception {
        File file = new File(python().callAttr("backup_path", backups.getPath(), identity(uri)).toString());
        if (!file.isFile() || !file.delete()) throw new IOException("Не удалось удалить копию трека.");
    }

    BackupStats backupStats() {
        File[] originals = backupFiles();
        long bytes = 0;
        for (File file : originals) bytes += file.length();
        return new BackupStats(originals.length, bytes);
    }

    void deleteBackups() throws IOException {
        int failed = 0;
        for (File file : backupFiles()) if (!file.delete()) failed++;
        if (failed != 0) throw new IOException("Не удалось удалить резервные копии: " + failed);
    }

    private File[] backupFiles() {
        File[] originals = backups.listFiles(file -> file.isFile() && file.getName().endsWith(".bak"));
        return originals == null ? new File[0] : originals;
    }

    Save restore(Track track, String signature) throws Exception {
        Save result;
        try (ParcelFileDescriptor source = open(track.uri(), "r");
             ParcelFileDescriptor target = open(track.uri(), "rw")) {
            result = Save.valueOf(python().callAttr("restore", source.getFd(), track.name(), signature,
                    workspace.getPath(), backups.getPath(), identity(track.uri()), target.getFd(),
                    localDateAccess(track.uri())).toString());
        }
        if (result == Save.UPDATED) refreshMedia(track.uri(), null);
        return result;
    }

    static String identity(Uri uri) {
        try {
            return uri.getAuthority() + "/" + DocumentsContract.getDocumentId(uri);
        } catch (IllegalArgumentException ignored) {
            return uri.toString();
        }
    }

    private DocumentTimes localDateAccess(Uri uri) {
        String authority = uri.getAuthority();
        if ("com.android.externalstorage.documents".equals(authority)
                || "com.android.providers.media.documents".equals(authority)
                || "com.android.providers.downloads.documents".equals(authority)) {
            return new DocumentTimes(context, uri);
        }
        return null;
    }

    private ParcelFileDescriptor open(Uri uri, String mode) throws IOException {
        ParcelFileDescriptor descriptor = resolver.openFileDescriptor(uri, mode);
        if (descriptor == null) throw new IOException("Хранилище не открыло файл.");
        return descriptor;
    }

    static Bitmap preview(File image, int maxEdge) {
        var bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(image.getPath(), bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
        return BitmapFactory.decodeFile(image.getPath(), sample(bounds, maxEdge));
    }

    private static EmbeddedCover embeddedCover(File image, String digest) {
        var bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(image.getPath(), bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
        Bitmap bitmap = BitmapFactory.decodeFile(image.getPath(), sample(bounds, COVER_PREVIEW_EDGE));
        return new EmbeddedCover(bitmap, bounds.outWidth, bounds.outHeight, digest);
    }

    static CatalogPreview catalogPreview(byte[] image) throws IOException {
        var bounds = catalogBounds(image);
        Bitmap bitmap = BitmapFactory.decodeByteArray(image, 0, image.length, sample(bounds, 250));
        if (bitmap == null) throw new IOException("Не удалось прочитать картинку.");
        return new CatalogPreview(bitmap, bounds.outWidth, bounds.outHeight);
    }

    private static BitmapFactory.Options catalogBounds(byte[] image) throws IOException {
        var bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(image, 0, image.length, bounds);
        if ((!"image/jpeg".equals(bounds.outMimeType) && !"image/png".equals(bounds.outMimeType))
                || bounds.outWidth <= 0 || bounds.outHeight <= 0
                || (long) bounds.outWidth * bounds.outHeight > 25_000_000) {
            throw new IOException("Выберите JPEG или PNG размером до 25 Мп и 16 МиБ.");
        }
        return bounds;
    }

    private static BitmapFactory.Options sample(BitmapFactory.Options bounds, int maxEdge) {
        var result = new BitmapFactory.Options();
        result.inSampleSize = 1;
        while (Math.max(bounds.outWidth, bounds.outHeight) / result.inSampleSize > maxEdge) {
            result.inSampleSize *= 2;
        }
        return result;
    }

    static byte[] readLimited(InputStream input, int limit) throws IOException {
        return readLimited(input, limit, "Превышен допустимый размер файла.");
    }

    private static byte[] readLimited(InputStream input, int limit, String sizeError) throws IOException {
        if (input == null) throw new IOException("Хранилище не открыло файл.");
        var output = new ByteArrayOutputStream();
        byte[] buffer = new byte[32 * 1024];
        int count;
        while ((count = input.read(buffer)) != -1) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
            if (count > limit - output.size()) throw new IOException(sizeError);
            output.write(buffer, 0, count);
        }
        return output.toByteArray();
    }

    private static void makeDirectory(File directory) throws IOException {
        if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("Нет доступа к рабочей папке.");
    }

    private static void removeTemporaryFiles(File directory) {
        File[] files = directory.listFiles();
        if (files == null) return;
        for (File file : files) {
            if (file.isDirectory()) removeTemporaryFiles(file);
            file.delete();
        }
    }
}
