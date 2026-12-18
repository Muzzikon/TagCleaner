package io.github.muzzikon.tagcleaner;

import android.net.Uri;
import android.util.AtomicFile;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** A durable index of file metadata. Artwork and audio are never included. */
final class LibraryIndex {
    record Entry(Documents.Track track, Documents.Tags tags, String error, boolean noCandidate) {}

    private final AtomicFile file;

    LibraryIndex(File directory) {
        file = new AtomicFile(new File(directory, "library-index.json"));
    }

    List<Entry> read(String source) {
        try {
            JSONObject data = new JSONObject(new String(file.readFully(), StandardCharsets.UTF_8));
            if (data.optInt("version") != 1 || !source.equals(data.getString("source"))) return null;
            JSONArray entries = data.getJSONArray("tracks");
            var result = new ArrayList<Entry>(entries.length());
            for (int i = 0; i < entries.length(); i++) {
                JSONObject entry = entries.getJSONObject(i);
                var track = new Documents.Track(Uri.parse(entry.getString("uri")), entry.getString("name"),
                        entry.getLong("modified"), entry.getBoolean("writable"));
                JSONObject metadata = entry.optJSONObject("tags");
                Documents.Tags tags = metadata == null ? null : new Documents.Tags(metadata.getJSONObject("fields"),
                        metadata.getDouble("duration"), metadata.getBoolean("cover"), metadata.getString("signature"),
                        track.modified(), null);
                result.add(new Entry(track, tags, entry.isNull("error") ? null : entry.getString("error"),
                        entry.optBoolean("noCandidate")));
            }
            return result;
        } catch (Exception error) {
            return null;
        }
    }

    void write(String source, List<Entry> entries) {
        FileOutputStream stream = null;
        try {
            JSONArray tracks = new JSONArray();
            for (Entry entry : entries) {
                Documents.Track track = entry.track();
                var data = new JSONObject().put("uri", track.uri().toString()).put("name", track.name())
                        .put("modified", track.modified()).put("writable", track.writable())
                        .put("error", entry.error() == null ? JSONObject.NULL : entry.error())
                        .put("noCandidate", entry.noCandidate());
                if (entry.tags() != null) {
                    Documents.Tags tags = entry.tags();
                    data.put("tags", new JSONObject().put("fields", tags.fields()).put("duration", tags.duration())
                            .put("cover", tags.hasCover()).put("signature", tags.signature()));
                }
                tracks.put(data);
            }
            byte[] bytes = new JSONObject().put("version", 1).put("source", source).put("tracks", tracks)
                    .toString().getBytes(StandardCharsets.UTF_8);
            stream = file.startWrite();
            stream.write(bytes);
            file.finishWrite(stream);
        } catch (Exception error) {
            if (stream != null) file.failWrite(stream);
            Log.w("TagCleaner", "Could not save library index", error);
        }
    }
}
