// SPDX-License-Identifier: GPL-2.0-or-later
package io.github.muzzikon.tagcleaner;

import android.content.Context;
import android.net.Uri;
import android.os.Environment;
import android.provider.DocumentsContract;
import java.io.File;
import java.io.IOException;
import java.util.Collections;

/** Explicit startActivityForResult only. Never open a path supplied by another app. */
public final class PlayerEditor extends MainActivity {
    static final String PLAYER = "io.github.muzzikon.retropersonal";

    static Documents.Track resolve(Context context, Documents files, Uri media, String expected) throws IOException {
        if (media == null || !media.toString().matches("content://media/external/audio/media/[0-9]+"))
            throw new IOException("Недопустимый адрес записи.");
        File file;
        try (var row = context.getContentResolver().query(media,
                new String[]{"_data"}, null, null, null)) {
            if (row == null || !row.moveToFirst() || row.isNull(0))
                throw new IOException("Трек не найден в медиатеке.");
            file = new File(row.getString(0)).getCanonicalFile();
        }
        if (!file.getPath().equals(expected) || !Documents.supported(file.getName()))
            throw new IOException("Файл перемещён. Обновите библиотеку.");
        var root = Environment.getExternalStorageDirectory().getCanonicalPath() + "/";
        if (file.getPath().startsWith(root)) {
            String id = "primary:" + file.getPath().substring(root.length());
            for (var grant : context.getContentResolver().getPersistedUriPermissions()) {
                Uri tree = grant.getUri();
                if (!grant.isWritePermission() || !grant.isReadPermission()
                        || !"com.android.externalstorage.documents".equals(tree.getAuthority())
                        || !DocumentsContract.isTreeUri(tree)) continue;
                String prefix = DocumentsContract.getTreeDocumentId(tree);
                if (!id.startsWith(prefix.endsWith(":") ? prefix : prefix + "/")) continue;
                Uri document = DocumentsContract.buildDocumentUriUsingTree(tree, id);
                var tracks = files.fromFiles(Collections.singletonList(document), () -> false);
                if (!tracks.isEmpty() && tracks.get(0).writable()) return tracks.get(0);
            }
        }
        if (DocumentTimes.hasFullAccess() && file.getPath().startsWith("/storage/")
                && file.isFile() && file.canWrite()) {
            return new Documents.Track(Uri.fromFile(file), file.getName(), file.lastModified(), true, file.length());
        }
        throw new IOException("Откройте папку трека в TagCleaner и предоставьте доступ.");
    }
}
