package io.github.muzzikon.tagcleaner;

import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;

/** Makes the existing document grant available via MediaStore when FUSE requires it. */
public final class DocumentTimes {
    private final Context context;
    private final Uri document;

    DocumentTimes(Context context, Uri document) {
        this.context = context;
        this.document = document;
    }

    public boolean grantEquivalentAccess() {
        if (Build.VERSION.SDK_INT < 29) return false;
        try {
            return MediaStore.getMediaUri(context, document) != null;
        } catch (IllegalArgumentException | SecurityException | UnsupportedOperationException unavailable) {
            return false;
        }
    }
}
