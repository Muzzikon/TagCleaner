package io.github.muzzikon.tagcleaner;

import android.net.Uri;
import android.util.AtomicFile;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class TrackOrder {
    private static final long NANOS_PER_MILLI = 1_000_000;

    record Item(Documents.Track track, long displayedMillis, String signature, long targetMillis, String slotSignature) {}
    record Refresh(String previous, String signature, long millis) {}
    record Result(boolean applied, boolean needsAccess, String message, Map<Uri, Refresh> refreshed) {}
    interface Progress { void report(boolean writing, int done, int total); }
    private record Stamp(String signature, long device, long inode, long size, long nanos) {
        static Stamp parse(String value) throws Exception {
            var data = new JSONArray(value);
            return new Stamp(value, data.getLong(0), data.getLong(1), data.getLong(2), data.getLong(3));
        }

        boolean sameFile(Stamp other) {
            return device == other.device && inode == other.inode && size == other.size;
        }

        long millis() { return Math.floorDiv(nanos, NANOS_PER_MILLI); }
    }

    private record Change(Documents.Track track, Stamp original, long target) {}
    private record FileIdentity(long device, long inode) {}
    private final Documents files;
    private final AtomicFile journal;

    TrackOrder(Documents files, File directory) {
        this.files = files;
        journal = new AtomicFile(new File(directory, "track-order.json"));
    }

    // Keep the existing date slots. For tied dates, create enough distinct millisecond slots
    // for the preview order, extending toward newer tracks only as far as necessary.
    static long[] dates(long[] original, int first, int last) {
        long[] target = original.clone();
        for (int i = last; i >= 0; i--) {
            if (i < first && original[i] > target[i + 1]) break;
            if (i + 1 < target.length) target[i] = Math.max(original[i], target[i + 1] + 1);
        }
        return target;
    }

    Result apply(List<Item> items, List<Item> anchors, Progress progress) {
        var refreshed = new LinkedHashMap<Uri, Refresh>();
        var plan = new ArrayList<Change>();
        var prepared = new ArrayList<Change>();
        int attempted = 0;
        boolean journalWritten = false;
        String current = "";
        try {
            String pending = recover();
            if (!pending.isEmpty()) return new Result(false, false, pending, refreshed);
            var seen = new HashSet<FileIdentity>();
            for (Item item : anchors) checkSnapshot(item, seen);
            for (Item item : items) {
                current = item.track().name();
                Stamp original = checkSnapshot(item, seen);
                if (!item.track().writable()) throw new IOException("Хранилище запрещает запись.");
                long target = item.slotSignature() == null ? Math.multiplyExact(item.targetMillis(), NANOS_PER_MILLI)
                        : Stamp.parse(item.slotSignature()).nanos();
                plan.add(new Change(item.track(), original, target));
            }
            for (Change change : plan) {
                current = change.track().name();
                Stamp original = change.original();
                Documents.Save access = files.orderTimestamp(change.track(), original.signature(), original.nanos());
                Stamp verified = stamp(change.track());
                if (!original.sameFile(verified) || original.nanos() != verified.nanos()) {
                    throw new IOException("Время файла изменилось во время проверки.");
                }
                refreshed.put(change.track().uri(), refresh(original, verified));
                if (access != Documents.Save.UPDATED) {
                    boolean request = access == Documents.Save.ACCESS_REQUIRED;
                    return new Result(false, request, "Не удалось изменить время файла «" + current + "».", refreshed);
                }
                prepared.add(new Change(change.track(), verified, change.target()));
                progress.report(false, prepared.size(), plan.size());
            }
            writeJournal(prepared);
            journalWritten = true;
            progress.report(true, 0, prepared.size());
            for (Change change : prepared) {
                current = change.track().name();
                attempted++;
                if (files.orderTimestamp(change.track(), change.original().signature(),
                        change.target()) != Documents.Save.UPDATED) {
                    throw new IOException("Хранилище отказало в записи.");
                }
                Stamp updated = stamp(change.track());
                if (!change.original().sameFile(updated) || updated.nanos() != change.target()) {
                    throw new IOException("Новое время не прошло проверку.");
                }
                Stamp original = plan.get(attempted - 1).original();
                refreshed.put(change.track().uri(), refresh(original, updated));
                if (attempted < prepared.size()) progress.report(true, attempted, prepared.size());
            }
            seen.clear();
            for (Item item : anchors) checkSnapshot(item, seen);
            for (Change change : prepared) {
                Stamp settled = stamp(change.track());
                // Closing a writable document can trigger a provider refresh, which can change ctime.
                // The saved order is defined by the exact mtime on the original file.
                if (!change.original().sameFile(settled) || settled.nanos() != change.target()) {
                    current = change.track().name();
                    throw new IOException("Файл изменился после записи.");
                }
                Refresh confirmed = refreshed.get(change.track().uri());
                refreshed.put(change.track().uri(),
                        new Refresh(confirmed.previous(), settled.signature(), settled.millis()));
            }
            journal.delete();
            for (Change change : prepared) files.refreshMedia(change.track().uri(), null);
            progress.report(true, prepared.size(), prepared.size());
            return new Result(true, false, "Порядок сохранён · изменено файлов: " + prepared.size(), refreshed);
        } catch (Exception error) {
            Log.w("TagCleaner", "Could not apply track order", error);
            List<String> failed = rollback(prepared.subList(0, attempted), refreshed);
            if (journalWritten && failed.isEmpty()) journal.delete();
            String reason = error.getMessage();
            String message = "Порядок не сохранён" + (current.isEmpty() ? "" : " · " + current)
                    + (reason == null ? "." : "\n" + reason);
            if (!failed.isEmpty()) message += "\n" + failureMessage(failed);
            else if (attempted > 0) message += "\nИсходное время восстановлено.";
            return new Result(false, false, message, refreshed);
        }
    }

    String recover() {
        try {
            JSONArray data = new JSONArray(new String(journal.readFully(), StandardCharsets.UTF_8));
            var pending = new ArrayList<Change>();
            for (int i = 0; i < data.length(); i++) {
                JSONObject item = data.getJSONObject(i);
                var track = new Documents.Track(Uri.parse(item.getString("uri")), item.getString("name"), 0, true);
                pending.add(new Change(track, Stamp.parse(item.getString("original")), item.getLong("target")));
            }
            List<String> failed = rollback(pending, new LinkedHashMap<>());
            if (!failed.isEmpty()) return failureMessage(failed);
            journal.delete();
        } catch (FileNotFoundException absent) {
            return "";
        } catch (Exception error) {
            Log.w("TagCleaner", "Could not recover interrupted track order", error);
            return "Не удалось восстановить время файлов после прерванной перестановки.";
        }
        return "";
    }

    private Stamp checkSnapshot(Item item, Set<FileIdentity> seen) throws Exception {
        Stamp current = stamp(item.track());
        if (current.millis() != item.displayedMillis()
                || (item.signature() != null && !current.signature().equals(item.signature()))) {
            throw new IOException("Файл «" + item.track().name() + "» изменился. Пересканируйте библиотеку.");
        }
        if (!seen.add(new FileIdentity(current.device(), current.inode()))) {
            throw new IOException("Один файл открыт по нескольким путям · " + item.track().name());
        }
        return current;
    }

    private List<String> rollback(List<Change> pending, Map<Uri, Refresh> refreshed) {
        var failed = new ArrayList<String>();
        for (int i = pending.size() - 1; i >= 0; i--) {
            Change change = pending.get(i);
            Stamp original = change.original();
            try {
                Stamp current = stamp(change.track());
                if (!original.sameFile(current)) throw new IOException("Файл был заменён.");
                if (current.nanos() != original.nanos()) {
                    if (current.nanos() != change.target()
                            || files.orderTimestamp(change.track(), current.signature(), original.nanos()) != Documents.Save.UPDATED) {
                        throw new IOException("Исходное время недоступно.");
                    }
                    current = stamp(change.track());
                    if (!original.sameFile(current) || current.nanos() != original.nanos()) {
                        throw new IOException("Исходное время не прошло проверку.");
                    }
                }
                files.refreshMedia(change.track().uri(), null);
                Refresh previous = refreshed.get(change.track().uri());
                refreshed.put(change.track().uri(), new Refresh(
                        previous == null ? original.signature() : previous.previous(),
                        current.signature(), current.millis()));
            } catch (Exception error) {
                refreshed.remove(change.track().uri());
                failed.add(change.track().name());
                Log.w("TagCleaner", "Could not restore a timestamp", error);
            }
        }
        return failed;
    }

    private Stamp stamp(Documents.Track track) throws Exception { return Stamp.parse(files.signature(track)); }

    private static Refresh refresh(Stamp original, Stamp current) {
        return new Refresh(original.signature(), current.signature(), current.millis());
    }

    private static String failureMessage(List<String> failed) {
        return "Не удалось восстановить время · " + String.join(", ", failed.subList(0, Math.min(3, failed.size())))
                + (failed.size() > 3 ? " и ещё " + (failed.size() - 3) : "");
    }

    private void writeJournal(List<Change> plan) throws Exception {
        var data = new JSONArray();
        for (Change change : plan) {
            data.put(new JSONObject().put("uri", change.track().uri().toString()).put("name", change.track().name())
                    .put("original", change.original().signature()).put("target", change.target()));
        }
        FileOutputStream output = journal.startWrite();
        try {
            output.write(data.toString().getBytes(StandardCharsets.UTF_8));
            output.getFD().sync();
            journal.finishWrite(output);
        } catch (IOException error) {
            journal.failWrite(output);
            throw error;
        }
    }
}
