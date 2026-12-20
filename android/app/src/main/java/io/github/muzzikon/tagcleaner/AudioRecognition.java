package io.github.muzzikon.tagcleaner;

import android.content.Context;
import android.net.Uri;
import android.os.SystemClock;
import android.util.Base64;

import org.json.JSONObject;
import org.json.JSONException;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Requests matches for locally generated fingerprints; file contents and tags stay on the device. */
final class AudioRecognition {
    private static final int WINDOW_MS = 12000;
    private static final int MIN_PEAKS = 30;
    private static final long REQUEST_GAP_MS = 3000;
    private final Context context;
    private long lastRequest = -REQUEST_GAP_MS;
    private long pausedUntil;

    record Candidate(String id, String artist, String title, String album, String year, int votes, boolean skewed) {}
    record Result(List<Candidate> candidates, int attempts, String warning) {}
    record Comparison(List<SoundFingerprint.Overlap> windows, boolean consistent) {}

    AudioRecognition(Context context) { this.context = context.getApplicationContext(); }

    // A batch always uses the same reference. Limit retention for mixed durations.
    static final class ReferenceWindows {
        private record Window(long start, int length) {}
        private final LinkedHashMap<Window, SoundFingerprint.Signature> cache = new LinkedHashMap<>();

        SoundFingerprint.Signature get(Context context, Uri uri, long start, int length,
                                       BooleanSupplier cancelled) throws IOException {
            Window key = new Window(start, length);
            var signature = cache.get(key);
            if (signature == null) {
                signature = SoundFingerprint.create(AudioSamples.read(context, uri, start, length, cancelled));
                if (cache.size() >= 12) cache.remove(cache.keySet().iterator().next());
                cache.put(key, signature);
            }
            return signature;
        }
    }

    Comparison compare(Uri first, Uri second, ReferenceWindows reference, BooleanSupplier cancelled) throws IOException {
        long duration = Math.min(AudioSamples.durationMillis(context, first), AudioSamples.durationMillis(context, second));
        if (duration < 6000) throw new IOException("Для сравнения нужно хотя бы 6 секунд аудио.");
        int window = (int) Math.min(WINDOW_MS, duration);
        long[] starts = duration < window * 2L ? new long[]{(duration - window) / 2}
                : new long[]{Math.max(0, duration / 4 - window / 2), Math.min(duration - window, duration * 3 / 4 - window / 2)};
        var overlaps = new ArrayList<SoundFingerprint.Overlap>();
        for (long start : starts) {
            if (cancelled.getAsBoolean()) throw new InterruptedIOException("Сравнение остановлено.");
            var a = reference.get(context, first, start, window, cancelled);
            var b = SoundFingerprint.create(AudioSamples.read(context, second, start, window, cancelled));
            overlaps.add(SoundFingerprint.compare(a, b));
        }
        boolean consistent = overlaps.size() == 2;
        for (SoundFingerprint.Overlap overlap : overlaps) {
            consistent &= overlap.similarity() >= 0.45 && overlap.matches() >= 50;
        }
        if (consistent) {
            // MP3 seek positions can drift across windows, particularly with variable bitrates.
            // Strong independent matches tolerate this drift; weaker matches must agree on the offset.
            boolean strong = overlaps.stream().allMatch(overlap -> overlap.similarity() >= 0.65);
            consistent = strong || Math.abs(overlaps.get(0).offset() - overlaps.get(1).offset()) <= 6;
        }
        if (consistent && duration >= 3L * window) {
            if (cancelled.getAsBoolean()) throw new InterruptedIOException("Сравнение остановлено.");
            long middle = (duration - window) / 2;
            var a = reference.get(context, first, middle, window, cancelled);
            var b = SoundFingerprint.create(AudioSamples.read(context, second, middle, window, cancelled));
            var center = SoundFingerprint.compare(a, b);
            overlaps.add(1, center);
            consistent = center.similarity() >= 0.45 && center.matches() >= 50;
        }
        return new Comparison(overlaps, consistent);
    }

    Result recognize(Uri uri, double duration, BooleanSupplier cancelled, Consumer<String> progress) throws Exception {
        long length = AudioSamples.durationMillis(context, uri);
        if (length <= 0) length = Math.round(duration * 1000);
        if (length < 6000) throw new IOException("Для распознавания нужно хотя бы 6 секунд аудио.");
        int window = (int) Math.min(WINDOW_MS, length);
        int count = (int) Math.min(3, Math.max(1, length / window));
        long[] starts = count == 1 ? new long[]{Math.max(0, (length - window) / 2)}
                : count == 2 ? new long[]{0, length - window}
                : new long[]{Math.max(0, length / 4 - window / 2),
                        Math.min(length - window, length * 3 / 4 - window / 2), (length - window) / 2};
        var found = new LinkedHashMap<String, Candidate>();
        int attempts = 0;
        String warning = "";
        for (long start : starts) {
            if (cancelled.getAsBoolean()) break;
            if (SystemClock.elapsedRealtime() < pausedUntil) {
                warning = "Сервис ограничил запросы. Повторите распознавание позже.";
                break;
            }
            progress.accept("Анализируем звучание · " + (attempts + 1) + " из " + starts.length);
            try {
                short[] sample = AudioSamples.read(context, uri, start, window, cancelled);
                SoundFingerprint.Signature fingerprint = SoundFingerprint.create(sample);
                if (fingerprint.peakCount() < MIN_PEAKS) {
                    attempts++;
                    continue;
                }
                JSONObject answer = lookup(fingerprint, cancelled);
                attempts++;
                Candidate match = candidate(answer);
                if (match == null) continue;
                Candidate previous = found.get(match.id());
                Candidate updated = previous == null ? match : new Candidate(previous.id(), previous.artist(),
                        previous.title(), previous.album(), previous.year(), previous.votes() + 1,
                        previous.skewed() || match.skewed());
                found.put(updated.id(), updated);
                if (updated.votes() >= 2 && !updated.skewed()) break;
            } catch (InterruptedIOException stopped) {
                break;
            } catch (IOException error) {
                warning = error.getMessage() == null ? "Не удалось распознать трек." : error.getMessage();
                break;
            }
        }
        var results = new ArrayList<>(found.values());
        results.sort(Comparator.comparingInt(Candidate::votes).reversed().thenComparing(Candidate::skewed));
        return new Result(results, attempts, warning);
    }

    private JSONObject lookup(SoundFingerprint.Signature fingerprint, BooleanSupplier cancelled) throws Exception {
        long wait = REQUEST_GAP_MS - (SystemClock.elapsedRealtime() - lastRequest);
        while (wait > 0) {
            if (cancelled.getAsBoolean()) throw new InterruptedIOException();
            Thread.sleep(Math.min(wait, 200));
            wait = REQUEST_GAP_MS - (SystemClock.elapsedRealtime() - lastRequest);
        }
        if (cancelled.getAsBoolean()) throw new InterruptedIOException();
        String first = UUID.randomUUID().toString(), second = UUID.randomUUID().toString();
        var address = new URL("https://amp.shazam.com/discovery/v5/en-US/GB/android/-/tag/" + first + "/" + second
                + "?sync=true&webv3=true&sampling=true&connected=&shazamapiversion=v3&sharehub=true&hubv5minorversion=v5.1&hidelb=true&video=v3");
        var signature = new JSONObject().put("uri", "data:audio/vnd.shazam.sig;base64,"
                + Base64.encodeToString(fingerprint.bytes(), Base64.NO_WRAP)).put("samplems", fingerprint.millis());
        byte[] body = new JSONObject().put("timezone", "Europe/Paris").put("signature", signature)
                .put("timestamp", System.currentTimeMillis()).put("context", new JSONObject())
                .put("geolocation", new JSONObject()).toString().getBytes(StandardCharsets.UTF_8);
        HttpURLConnection connection = (HttpURLConnection) address.openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setRequestMethod("POST");
        connection.setConnectTimeout(10000);
        connection.setReadTimeout(15000);
        connection.setRequestProperty("Content-Type", "application/json");
        connection.setRequestProperty("Accept", "application/json");
        connection.setRequestProperty("Accept-Language", "en-US");
        connection.setRequestProperty("User-Agent", "TagCleanerAndroid/1.5.0 (https://github.com/Muzzikon/TagCleaner)");
        connection.setRequestProperty("X-Shazam-Platform", "ANDROID");
        connection.setDoOutput(true);
        connection.setFixedLengthStreamingMode(body.length);
        try {
            lastRequest = SystemClock.elapsedRealtime();
            try (var output = connection.getOutputStream()) { output.write(body); }
            int status = connection.getResponseCode();
            if (status == 429) {
                long seconds = 60;
                try { seconds = Math.max(seconds, Long.parseLong(connection.getHeaderField("Retry-After"))); }
                catch (NumberFormatException ignored) {}
                pausedUntil = SystemClock.elapsedRealtime() + Math.min(seconds, 86400) * 1000;
                throw new IOException("Shazam ограничил запросы. Повторите позже.");
            }
            if (status != 200) throw new IOException("Сервис распознавания временно недоступен (HTTP " + status + ").");
            try (var input = connection.getInputStream()) {
                try {
                    return new JSONObject(new String(Documents.readLimited(input, 2 * 1024 * 1024), StandardCharsets.UTF_8));
                } catch (JSONException error) {
                    throw new IOException("Сервис распознавания вернул неполный ответ.", error);
                }
            }
        } finally {
            connection.disconnect();
        }
    }

    private static Candidate candidate(JSONObject data) {
        var matches = data.optJSONArray("matches");
        JSONObject track = data.optJSONObject("track");
        if (matches == null || matches.length() == 0 || track == null) return null;
        String artist = LibraryText.credit(track.optString("subtitle").trim()), title = track.optString("title").trim();
        if (artist.isEmpty() || title.isEmpty()) return null;
        String id = track.optString("key").trim();
        if (id.isEmpty()) id = (artist + "\n" + title).toLowerCase(Locale.ROOT);
        JSONObject first = matches.optJSONObject(0);
        boolean skewed = first != null && (Math.abs(first.optDouble("timeskew", 0)) > 0.002
                || Math.abs(first.optDouble("frequencyskew", 0)) > 0.002);
        String album = "", year = "";
        var sections = track.optJSONArray("sections");
        if (sections != null) for (int i = 0; i < sections.length(); i++) {
            JSONObject section = sections.optJSONObject(i);
            if (section == null || !"SONG".equals(section.optString("type"))) continue;
            var metadata = section.optJSONArray("metadata");
            if (metadata != null) for (int j = 0; j < metadata.length(); j++) {
                JSONObject item = metadata.optJSONObject(j);
                if (item == null) continue;
                String label = item.optString("title"), value = item.optString("text").trim();
                if ("Album".equalsIgnoreCase(label)) album = value;
                if ("Released".equalsIgnoreCase(label) && value.matches("\\d{4}")) year = value;
            }
        }
        return new Candidate(id, artist, title, album, year, 1, skewed);
    }
}
