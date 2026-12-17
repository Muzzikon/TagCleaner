package io.github.muzzikon.tagcleaner;

import android.graphics.Bitmap;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

final class ReleaseCatalog {
    private static final String BRAINZ = "https://musicbrainz.org/ws/2/";
    private static final String APPLE = "https://itunes.apple.com/";
    private static final String ARCHIVE = "https://coverartarchive.org/";
    private static final String USER_AGENT = "TagCleanerAndroid/1.2 (https://github.com/Muzzikon/TagCleaner)";
    private static final int JSON_LIMIT = 4 * 1024 * 1024;
    private static final Pattern MBID = Pattern.compile("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}");
    private static final Pattern APPLE_ID = Pattern.compile("[1-9][0-9]{0,17}");
    private static final Pattern REMIXER = Pattern.compile("[\\[(]([^()\\[\\]]+)\\s+remix[\\])]", Pattern.CASE_INSENSITIVE);
    private static final Pattern NON_WORD = Pattern.compile("[^\\p{L}\\p{M}\\p{N}]+");
    private static final Pattern ARTIST_JOIN = Pattern.compile("(?i)\\s*(?:&|,|;|\\s+and\\s+|\\s+with\\s+|\\s+feat\\.?\\s+)\\s*");

    enum Provider {
        BRAINZ("MusicBrainz"), APPLE("Apple Music");

        final String label;
        Provider(String label) { this.label = label; }
    }

    record Query(String artist, String title, String edition, String preferredAlbum, long duration) {}
    record Edition(Provider provider, String id, String trackId, String name, String date, String country, String format,
                   String trackTitle, String artist, long length, String group, boolean official) {}
    record Choice(Edition edition, Map<String, String> tags, String barcode) {}
    record Cover(Edition edition, boolean group, Bitmap preview) {}
    record Result<T>(List<T> items, String warning) {}

    private long lastBrainzRequest = -1000;

    Result<Edition> releases(Query query, BooleanSupplier cancelled) {
        var matches = new ArrayList<Edition>();
        var failures = new ArrayList<String>();
        for (Provider provider : Provider.values()) {
            if (cancelled.getAsBoolean()) break;
            try {
                List<Edition> found = provider == Provider.BRAINZ ? brainz(query, cancelled) : apple(query, cancelled);
                matches.addAll(found.subList(0, Math.min(14, found.size())));
            } catch (Exception error) {
                Log.w("TagCleaner", "Release search failed for " + provider.label, error);
                failures.add(provider.label);
            }
        }
        matches.sort(priority(query));
        String warning = failures.isEmpty() ? "" : "Поиск не завершён в " + String.join(", ", failures) + ".";
        return new Result<>(matches, warning);
    }

    private List<Edition> brainz(Query query, BooleanSupplier cancelled) throws Exception {
        String artist = lookupArtist(query);
        String search = "recording:" + quote(query.title()) + " AND (artist:" + quote(artist)
                + " OR artistname:" + quote(artist) + ")";
        if (!query.edition().isEmpty()) search += " AND release:" + quote(query.edition());
        JSONObject data = brainzJson("recording?fmt=json&limit=50&query=" + encode(search), cancelled);
        var matches = new LinkedHashMap<String, Edition>();
        for (JSONObject recording : objects(data.optJSONArray("recordings"))) {
            String id = value(recording, "id");
            String title = value(recording, "title");
            JSONArray credits = recording.optJSONArray("artist-credit");
            String credit = artistCredit(credits);
            long length = recording.optLong("length");
            if (!MBID.matcher(id).matches() || recording.optBoolean("video") || !matches(query, title, credit)) continue;
            for (JSONObject release : objects(recording.optJSONArray("releases"))) {
                String releaseId = value(release, "id");
                String name = value(release, "title");
                if (!MBID.matcher(releaseId).matches() || !editionMatches(query, name)) continue;
                JSONArray media = release.optJSONArray("media");
                JSONObject first = media == null ? null : media.optJSONObject(0);
                var match = new Edition(Provider.BRAINZ, releaseId, id, name, date(value(release, "date")),
                        value(release, "country"), value(first, "format"), title, credit, length,
                        value(release.optJSONObject("release-group"), "id"), "Official".equals(value(release, "status")));
                Edition existing = matches.get(releaseId);
                if (existing == null || priority(query).compare(match, existing) < 0) matches.put(releaseId, match);
            }
        }
        var result = new ArrayList<>(matches.values());
        result.sort(priority(query));
        return result;
    }

    private List<Edition> apple(Query query, BooleanSupplier cancelled) throws Exception {
        if (cancelled.getAsBoolean()) return new ArrayList<>();
        String term = lookupArtist(query) + " " + query.title();
        JSONObject data = json(APPLE + "search?media=music&entity=song&country=US&limit=60&term=" + encode(term));
        var found = new LinkedHashMap<String, Edition>();
        for (JSONObject track : objects(data.optJSONArray("results"))) {
            String id = value(track, "collectionId"), song = value(track, "trackId");
            String title = value(track, "trackName"), artist = value(track, "artistName");
            String name = value(track, "collectionName");
            if (!"song".equals(value(track, "kind")) || !APPLE_ID.matcher(id).matches()
                    || !APPLE_ID.matcher(song).matches() || !matches(query, title, artist) || !editionMatches(query, name)) continue;
            // Apple song dates can refer to an older single. Resolve the collection when selected.
            found.putIfAbsent(id + "/" + song, new Edition(Provider.APPLE, id, song, name, "", "US", "",
                    title, artist, track.optLong("trackTimeMillis"), "", true));
        }
        var result = new ArrayList<>(found.values());
        result.sort(priority(query));
        return result;
    }

    Choice resolve(Edition edition, BooleanSupplier cancelled) throws Exception {
        return edition.provider() == Provider.BRAINZ ? brainzChoice(edition, cancelled) : appleChoice(edition);
    }

    private Choice brainzChoice(Edition edition, BooleanSupplier cancelled) throws Exception {
        JSONObject release = brainzJson("release/" + edition.id() + "?fmt=json&inc=artist-credits+recordings+release-groups",
                cancelled);
        if (cancelled.getAsBoolean()) return null;
        JSONArray media = release.optJSONArray("media");
        for (JSONObject medium : objects(media)) {
            for (JSONObject track : objects(medium.optJSONArray("tracks"))) {
                JSONObject recording = track.optJSONObject("recording");
                if (!edition.trackId().equals(value(recording, "id"))) continue;
                String title = value(track, "title"), artist = artistCredit(track.optJSONArray("artist-credit"));
                return choice(edition, title.isEmpty() ? edition.trackTitle() : title,
                        artist.isEmpty() ? edition.artist() : artist, value(release, "title"),
                        artistCredit(release.optJSONArray("artist-credit")), date(value(release, "date")),
                        number(track.optInt("position"), medium.optInt("track-count")),
                        number(medium.optInt("position"), media.length()), value(release, "barcode"));
            }
        }
        throw new IOException("Запись больше не найдена в списке треков этого релиза.");
    }

    private Choice appleChoice(Edition edition) throws Exception {
        JSONObject response = json(APPLE + "lookup?id=" + edition.id() + "&entity=song&country=US&limit=200");
        JSONObject album = null, track = null;
        for (JSONObject item : objects(response.optJSONArray("results"))) {
            if (!edition.id().equals(value(item, "collectionId"))) continue;
            if ("collection".equals(value(item, "wrapperType"))) album = item;
            if ("song".equals(value(item, "kind")) && edition.trackId().equals(value(item, "trackId"))) track = item;
        }
        if (album == null || track == null) throw new IOException("Apple Music не вернул альбом и выбранный трек.");
        int discs = track.optInt("discCount");
        return choice(edition, value(track, "trackName"), value(track, "artistName"), value(album, "collectionName"),
                value(album, "artistName"), date(value(album, "releaseDate")),
                number(track.optInt("trackNumber"), discs == 1 ? track.optInt("trackCount") : 0),
                number(track.optInt("discNumber"), discs), "");
    }

    private static Choice choice(Edition edition, String title, String artist, String album, String albumArtist,
                                 String date, String track, String disc, String barcode) {
        var fields = new LinkedHashMap<String, String>();
        fields.put("title", title);
        fields.put("artist", artist);
        fields.put("album", album);
        fields.put("albumartist", albumArtist);
        fields.put("date", date);
        fields.put("tracknumber", track);
        fields.put("discnumber", disc);
        fields.put("remixer", remixer(title));
        return new Choice(edition, fields, barcode.matches("[0-9]{8,14}") ? barcode : "");
    }

    Result<Cover> covers(Query query, Edition selected, BooleanSupplier cancelled) throws Exception {
        List<Edition> editions = selected == null ? brainz(query, cancelled) : java.util.Collections.singletonList(selected);
        var results = new ArrayList<Cover>();
        var groups = new java.util.HashSet<String>();
        String warning = "";
        int inspected = 0;
        for (Edition edition : editions) {
            if (results.size() >= 5 || inspected++ >= 8 || cancelled.getAsBoolean()) break;
            try {
                Bitmap image = preview(edition.id(), false);
                boolean group = image == null && MBID.matcher(edition.group()).matches()
                        && groups.add(edition.group()) && !cancelled.getAsBoolean();
                if (group) {
                    image = preview(edition.group(), true);
                }
                if (image == null) continue;
                Bitmap candidate = image;
                if (results.stream().anyMatch(found -> found.preview().sameAs(candidate))) image.recycle();
                else results.add(new Cover(edition, group, image));
            } catch (IOException error) {
                Log.w("TagCleaner", "Cover Art Archive request failed", error);
                warning = "Cover Art Archive вернул часть результатов или временно недоступен.";
            }
        }
        if (results.isEmpty() && warning.isEmpty() && editions.size() > 8) {
            warning = "Проверены первые восемь изданий. Уточните название релиза для продолжения.";
        }
        return new Result<>(results, warning);
    }

    private Bitmap preview(String id, boolean group) throws IOException {
        byte[] bytes = fetch(artAddress(id, group) + "front-250", 2 * 1024 * 1024);
        return bytes == null ? null : Documents.preview(bytes, 250);
    }

    byte[] artwork(Cover cover) throws IOException {
        String address = artAddress(cover.group() ? cover.edition().group() : cover.edition().id(), cover.group());
        byte[] image = fetch(address + "front-500", Documents.IMAGE_LIMIT);
        if (image == null) throw new IOException("Обложка больше недоступна в каталоге.");
        return image;
    }

    private static String artAddress(String id, boolean group) {
        return ARCHIVE + (group ? "release-group/" : "release/") + id + "/";
    }

    static boolean matches(Query query, String title, String artist) {
        return titleKey(query.title()).equals(titleKey(title)) && (key(query.artist()).equals(key(artist))
                || (!remixer(title).isEmpty() && key(lookupArtist(query)).equals(key(withoutRemixer(artist, remixer(title))))));
    }

    private static String lookupArtist(Query query) { return withoutRemixer(query.artist(), remixer(query.title())); }

    private static String withoutRemixer(String artist, String remixer) {
        if (remixer.isEmpty()) return artist;
        var parts = new ArrayList<String>();
        String author = key(remixer).replace(" ", "");
        for (String part : ARTIST_JOIN.split(artist)) {
            if (!key(part).replace(" ", "").equals(author)) parts.add(part);
        }
        return parts.size() == 1 ? parts.get(0) : artist;
    }

    private static String remixer(String title) {
        var match = REMIXER.matcher(title);
        return match.find() ? match.group(1).trim() : "";
    }

    private static String titleKey(String title) {
        var match = REMIXER.matcher(title);
        if (match.find()) {
            String author = key(match.group(1)).replace(" ", "");
            title = title.substring(0, match.start(1)) + author + title.substring(match.end(1));
        }
        return key(title);
    }

    private static boolean editionMatches(Query query, String name) {
        return !name.isEmpty() && (query.edition().isEmpty() || key(name).contains(key(query.edition())));
    }

    private static Comparator<Edition> priority(Query query) {
        return Comparator.comparing((Edition value) -> durationDiffers(query.duration(), value.length()))
                .thenComparing(value -> !albumKey(value.name()).equals(albumKey(query.preferredAlbum())))
                .thenComparing(value -> !value.official())
                .thenComparingLong(value -> query.duration() <= 0 || value.length() <= 0
                        ? Long.MAX_VALUE : Math.abs(query.duration() - value.length()));
    }

    static boolean durationDiffers(long local, long remote) {
        return local > 0 && remote > 0 && Math.abs(local - remote) > Math.max(2000, Math.min(4000, local / 100));
    }

    private static String albumKey(String value) { return key(value).replaceFirst(" (single|ep)$", ""); }

    private static String key(String value) {
        return NON_WORD.matcher(Normalizer.normalize(value, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT))
                .replaceAll(" ").trim();
    }

    private static String artistCredit(JSONArray credit) {
        var text = new StringBuilder();
        for (JSONObject part : objects(credit)) text.append(value(part, "name")).append(value(part, "joinphrase"));
        return text.toString().trim();
    }

    private static List<JSONObject> objects(JSONArray array) {
        var items = new ArrayList<JSONObject>();
        if (array != null) {
            for (int i = 0; i < array.length(); i++) {
                JSONObject item = array.optJSONObject(i);
                if (item != null) items.add(item);
            }
        }
        return items;
    }

    private static String value(JSONObject object, String key) {
        return object == null || object.isNull(key) ? "" : object.optString(key).trim();
    }

    private static String date(String value) {
        String day = value.split("T", 2)[0];
        return day.matches("[0-9]{4}(-[0-9]{2}(-[0-9]{2})?)?") ? day : "";
    }

    private static String number(int position, int total) {
        return position <= 0 ? "" : total >= position ? position + "/" + total : Integer.toString(position);
    }

    private static String encode(String query) throws IOException {
        return URLEncoder.encode(query, "UTF-8").replace("+", "%20");
    }

    private static String quote(String value) {
        return '"' + value.replace("\\", "\\\\").replace("\"", "\\\"") + '"';
    }

    private JSONObject brainzJson(String path, BooleanSupplier cancelled) throws Exception {
        for (int attempt = 0; ; attempt++) {
            long gap = attempt == 0 ? 1050 : 1500L * attempt;
            long wait = gap - (SystemClock.elapsedRealtime() - lastBrainzRequest);
            if (wait > 0) Thread.sleep(wait);
            if (cancelled.getAsBoolean()) return new JSONObject();
            lastBrainzRequest = SystemClock.elapsedRealtime();
            try {
                return json(BRAINZ + path);
            } catch (HttpStatus error) {
                if (attempt >= 2 || (error.status != 429 && error.status != 503)) throw error;
            }
        }
    }

    private static JSONObject json(String address) throws Exception {
        byte[] bytes = fetch(address, JSON_LIMIT);
        if (bytes == null) throw new IOException("Каталог не вернул данные.");
        return new JSONObject(new String(bytes, StandardCharsets.UTF_8));
    }

    private static byte[] fetch(String address, int limit) throws IOException {
        URL url = new URL(address);
        for (int redirect = 0; redirect <= 4; redirect++) {
            String host = url.getHost().toLowerCase(Locale.ROOT);
            if (!"https".equals(url.getProtocol()) || url.getUserInfo() != null || url.getPort() != -1
                    || !(host.equals("musicbrainz.org") || host.equals("itunes.apple.com")
                    || host.equals("coverartarchive.org") || host.equals("archive.org") || host.endsWith(".archive.org"))) {
                throw new IOException("Каталог перенаправил запрос на неизвестный сервер.");
            }
            var connection = (HttpURLConnection) url.openConnection();
            connection.setRequestProperty("User-Agent", USER_AGENT);
            connection.setConnectTimeout(6000);
            connection.setReadTimeout(6000);
            connection.setInstanceFollowRedirects(false);
            try {
                int status = connection.getResponseCode();
                if (status == 404) return null;
                if (status >= 300 && status < 400) {
                    String target = connection.getHeaderField("Location");
                    if (target == null) throw new IOException("Сервер не вернул адрес перенаправления.");
                    url = new URL(url, target.replaceFirst("^http://", "https://"));
                } else if (status == 200) {
                    try (var stream = connection.getInputStream()) {
                        return Documents.readLimited(stream, limit);
                    }
                } else {
                    throw new HttpStatus(status);
                }
            } finally {
                connection.disconnect();
            }
        }
        throw new IOException("Каталог вернул слишком много перенаправлений.");
    }

    private static final class HttpStatus extends IOException {
        final int status;
        HttpStatus(int status) {
            super("Каталог временно недоступен (HTTP " + status + ").");
            this.status = status;
        }
    }
}
