// SPDX-License-Identifier: GPL-2.0-or-later
package io.github.muzzikon.tagcleaner;

import android.content.Context;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.system.Os;
import android.system.OsConstants;

import org.json.JSONObject;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/** One report per operation. A scan failure never turns a committed write into a failed save. */
final class MediaRefresh {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final String[] COLUMNS = {"_size", "date_modified", "_display_name",
            "title", "artist", "album"};
    private final Context context;
    private final Runnable changed;
    // Counters belong to the main thread. The file worker enqueues starts before posting success.
    private int pending, unconfirmed, unavailable;

    MediaRefresh(Context context, Runnable changed) {
        this.context = context.getApplicationContext();
        this.changed = changed;
    }

    boolean pending() { return pending > 0; }

    String status() {
        if (pending > 0) return "Обновляем медиатеку…";
        if (unconfirmed > 0) return "Медиатека не подтверждена · " + unconfirmed
                + ". Для повторной проверки откройте трек и выберите «Перечитать файл» в меню.";
        if (unavailable > 0) return "Проверка медиатеки недоступна для этого хранилища.";
        return "";
    }

    private record Target(String path, long size, long seconds) {
        String name() { return path.substring(path.lastIndexOf('/') + 1); }
    }

    private Target target(Uri document) {
        // Only scan a regular local file reached through the actual selected descriptor.
        try (ParcelFileDescriptor fd = context.getContentResolver().openFileDescriptor(document, "r")) {
            if (fd == null) return null;
            String path = Os.readlink("/proc/self/fd/" + fd.getFd());
            if (path.startsWith("/mnt/user/")) {
                int volume = path.indexOf('/', "/mnt/user/".length());
                if (volume < 0) return null;
                path = "/storage" + path.substring(volume);
            }
            if (!path.startsWith("/storage/")) return null;
            var opened = Os.fstat(fd.getFileDescriptor());
            var local = Os.lstat(path);
            if (!OsConstants.S_ISREG(local.st_mode) || local.st_dev != opened.st_dev
                    || local.st_ino != opened.st_ino) return null;
            return new Target(path, opened.st_size, opened.st_mtime);
        } catch (Exception unavailable) {
            return null;
        }
    }

    void unsupported() {
        MAIN.post(() -> unavailable++);
    }

    void request(Uri document, JSONObject tags) {
        Target target = target(document);
        if (target == null) {
            unsupported();
            return;
        }
        MAIN.post(() -> pending++);
        var done = new AtomicBoolean();
        Consumer<Boolean> finish = ok -> {
            if (!done.compareAndSet(false, true)) return;
            MAIN.post(() -> {
                if (!ok) unconfirmed++;
                if (--pending == 0) changed.run();
            });
        };
        Runnable timeout = () -> finish.accept(false);
        MAIN.postDelayed(timeout, 10000);
        scan(target, tags, done, ok -> {
            MAIN.removeCallbacks(timeout);
            finish.accept(ok);
        }, true);
    }

    private void scan(Target target, JSONObject tags, AtomicBoolean done, Consumer<Boolean> finish,
                      boolean retry) {
        if (done.get()) return;
        try {
            MediaScannerConnection.scanFile(context, new String[]{target.path()}, null, (path, uri) -> {
                if (done.get()) return;
                boolean confirmed = matches(uri, target, tags);
                if (!confirmed && retry) {
                    // Closing a writable SAF descriptor can trigger a competing provider scan.
                    MAIN.postDelayed(() -> scan(target, tags, done, finish, false), 600);
                } else {
                    finish.accept(confirmed);
                }
            });
        } catch (RuntimeException unavailable) {
            finish.accept(false);
        }
    }

    private boolean matches(Uri uri, Target target, JSONObject tags) {
        if (uri == null || !MediaStore.AUTHORITY.equals(uri.getAuthority())) return false;
        try (var row = context.getContentResolver().query(uri, COLUMNS, null, null, null)) {
            if (row == null || !row.moveToFirst() || row.getLong(0) != target.size()
                    || row.getLong(1) != target.seconds()
                    || !target.name().equals(row.getString(2))) return false;
            for (int i = 3; tags != null && i < COLUMNS.length; i++) {
                String expected = tags.optString(COLUMNS[i]);
                if (!expected.isEmpty() && !expected.equals(row.getString(i))) return false;
            }
            return true;
        } catch (RuntimeException inaccessible) {
            return false;
        }
    }
}
