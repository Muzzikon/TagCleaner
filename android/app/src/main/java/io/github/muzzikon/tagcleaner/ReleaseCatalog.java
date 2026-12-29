package io.github.muzzikon.tagcleaner;

import android.graphics.Bitmap;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

final class ReleaseCatalog {
    private static final String BRAINZ = "https://musicbrainz.org/ws/2/";
    private static final String APPLE = "https://itunes.apple.com/";
    private static final String ARCHIVE = "https://coverartarchive.org/";
    private static final String DEEZER = "https://api.deezer.com/";
    private static final String USER_AGENT = "TagCleanerAndroid/1.4.0 (https://github.com/Muzzikon/TagCleaner)";
    private static final int JSON_LIMIT = 4 * 1024 * 1024;
    private static final int COVERS_PER_PROVIDER = 3;
    private static final Pattern MBID = Pattern.compile("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}");
    private static final Pattern STORE_ID = Pattern.compile("[1-9][0-9]{0,17}");
    private static final Pattern APPLE_ART_SIZE = Pattern.compile("/\\d+x\\d+bb\\.");
    private static final Pattern REMIXER = Pattern.compile("[\\[(]([^()\\[\\]]+)\\s+remix[\\])]", Pattern.CASE_INSENSITIVE);
    private static final Pattern NON_WORD = Pattern.compile("[^\\p{L}\\p{M}\\p{N}]+");
    private static final Pattern ARTIST_JOIN = Pattern.compile("(?i)\\s*(?:&|,|;|\\s+(?:and|with|x|×|vs\\.?|feat\\.?|ft\\.?|featuring)\\s+)\\s*");
    private static final Pattern DASH_REMIX = Pattern.compile("\\s+[-–—]\\s+([^()\\[\\]]+?)\\s+remix\\s*$", Pattern.CASE_INSENSITIVE);

    enum Provider {
        BRAINZ("MusicBrainz"), APPLE("Apple Music"), DEEZER("Deezer");

        final String label;
        Provider(String label) { this.label = label; }
    }

    record Query(String artist, String title, String edition, String preferredAlbum, long duration, int position) {
        Query(String artist, String title, String edition, String preferredAlbum, long duration) {
            this(artist, title, edition, preferredAlbum, duration, 0);
        }
    }
    record Edition(Provider provider, String id, String trackId, String name, String date, String country, String format,
                   String trackTitle, String artist, long length, String group, boolean official, int position) {}
    record Choice(Edition edition, Map<String, String> tags, String barcode, boolean later, String types, String review, Map<String, String> storeTags) {}
    record Cover(Edition edition, boolean group, String address, File cachedImage,
                 Bitmap preview, int width, int height, boolean lowDetail) {
        String source() {
            if (edition.provider() != Provider.BRAINZ) return edition.provider().label;
            return group ? "Cover Art Archive · группа релизов" : "Cover Art Archive";
        }
    }
    record Result<T>(List<T> items, String warning) {}
    private record CoverLinks(Edition edition, String[] addresses) {}

    private final File cache;
    private static final java.util.concurrent.ExecutorService LOOKUPS = Executors.newFixedThreadPool(3);
    private final Set<HttpURLConnection> active = ConcurrentHashMap.newKeySet();
    private volatile boolean stopped;

    boolean stopped() { return stopped; }

    void stop() {
        stopped = true;
        new Thread(() -> active.forEach(HttpURLConnection::disconnect), "Catalog disconnect").start();
    }

    ReleaseCatalog newSearch() {
        return new ReleaseCatalog(cache);
    }

    private long lastBrainzRequest = -1000;

    ReleaseCatalog(File cache) { this.cache = cache; }

    Result<Edition> releases(Query query, BooleanSupplier cancelled) {
        var matches = new ArrayList<Edition>();
        var failures = new ArrayList<String>();
        var tasks = new LinkedHashMap<Provider, Future<List<Edition>>>();
        for (Provider provider : Provider.values()) {
            tasks.put(provider, LOOKUPS.submit(() -> {
                if (cancelled.getAsBoolean()) return Collections.emptyList();
                return switch (provider) {
                    case BRAINZ -> brainz(query, cancelled);
                    case APPLE -> apple(query, cancelled);
                    case DEEZER -> deezerTracks(query, cancelled).stream().map(CoverLinks::edition)
                            .collect(java.util.stream.Collectors.toList());
                };
            }));
        }
        // Merge in catalogue order so ties never depend on network timing.
        for (var entry : tasks.entrySet()) {
            if (cancelled.getAsBoolean()) break;
            try {
                List<Edition> found = entry.getValue().get();
                matches.addAll(found.subList(0, Math.min(14, found.size())));
            } catch (ExecutionException error) {
                failures.add(entry.getKey().label);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                stop();
                break;
            }
        }
        matches.sort(priority(query));
        String warning = failures.isEmpty() ? "" : "Поиск не завершён в " + String.join(", ", failures) + ".";
        return new Result<>(matches, warning);
    }

    private List<Edition> brainz(Query query, BooleanSupplier cancelled) throws Exception {
        String artist = lookupArtist(query);
        String artists = "artist:" + quote(artist) + " OR artistname:" + quote(artist);
        String[] parts = ARTIST_JOIN.split(artist);
        if (parts.length > 1) {
            String primary = quote(parts[0].trim());
            artists += " OR artist:" + primary + " OR artistname:" + primary;
        }
        String search = "recording:" + quote(query.title()) + " AND (" + artists + ")";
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
                        value(release.optJSONObject("release-group"), "id"), "Official".equals(value(release, "status")), 0);
                String key = releaseId + "/" + id;
                Edition existing = matches.get(key);
                if (existing == null || priority(query).compare(match, existing) < 0) matches.put(key, match);
            }
        }
        var result = new ArrayList<>(matches.values());
        result.sort(priority(query));
        return result;
    }

    private List<Edition> apple(Query query, BooleanSupplier cancelled) throws Exception {
        var result = new ArrayList<Edition>();
        for (CoverLinks match : appleTracks(query, cancelled)) result.add(match.edition());
        return result;
    }

    private List<CoverLinks> appleTracks(Query query, BooleanSupplier cancelled) throws Exception {
        if (cancelled.getAsBoolean()) return new ArrayList<>();
        String term = lookupArtist(query) + " " + query.title();
        JSONObject data = json(APPLE + "search?media=music&entity=song&country=US&limit=60&term=" + encode(term));
        var found = new LinkedHashMap<String, CoverLinks>();
        collectAppleTracks(query, data, found);
        String alias = alternateQuery(query.artist());
        if (found.isEmpty() && !cancelled.getAsBoolean() && !alias.isEmpty()) {
            collectAppleTracks(query, json(APPLE + "search?media=music&entity=song&country=US&limit=60&term="
                    + encode(alias + " " + query.title())), found);
        }
        if (found.isEmpty() && !cancelled.getAsBoolean()) {
            String primary = ARTIST_JOIN.split(lookupArtist(query))[0].trim();
            JSONObject artists = json(APPLE + "search?media=music&entity=musicArtist&attribute=artistTerm&country=US&limit=20&term="
                    + encode(primary));
            int inspected = 0;
            for (JSONObject artist : objects(artists.optJSONArray("results"))) {
                String id = value(artist, "artistId");
                if (STORE_ID.matcher(id).matches() && key(primary).equals(key(value(artist, "artistName")))) {
                    if (cancelled.getAsBoolean() || inspected++ >= 3) break;
                    collectAppleTracks(query, json(APPLE + "lookup?id=" + id
                            + "&entity=song&sort=recent&limit=100&country=US"), found);
                    if (!found.isEmpty()) break;
                }
            }
        }
        var result = new ArrayList<>(found.values());
        result.sort(Comparator.comparing(CoverLinks::edition, priority(query)));
        return result;
    }

    private static String alternateQuery(String artist) {
        String alternate = artist.replaceFirst("(?i)(?<![\\p{L}\\p{N}])tw0 k1nd(?![\\p{L}\\p{N}])", "TWO KIND");
        if (alternate.equals(artist))
            alternate = artist.replaceFirst("(?i)(?<![\\p{L}\\p{N}])two kind(?![\\p{L}\\p{N}])", "Tw0 K1nd");
        return alternate.equals(artist) ? "" : alternate;
    }

    // Search candidates only. Recognition and editing still compare strict credits.
    static boolean appleCandidate(Query query, String title, String artist) {
        if (matches(query, title, artist)) return true;
        if (!titleKey(query.title()).equals(titleKey(title))) return false;
        String variant = alternateQuery(query.artist());
        if (!variant.isEmpty() && sameArtists(variant, artist)) return true;
        Set<String> names = artistKeys(artist);
        if (!names.contains("slugz") || !names.contains("snails")) return false;
        names.remove("snails");
        return names.equals(artistKeys(query.artist()));
    }

    private void collectAppleTracks(Query query, JSONObject data, Map<String, CoverLinks> found) {
        for (JSONObject track : objects(data.optJSONArray("results"))) {
            String id = value(track, "collectionId"), song = value(track, "trackId");
            String title = value(track, "trackName"), artist = value(track, "artistName");
            String name = value(track, "collectionName");
            if (!"song".equals(value(track, "kind")) || !STORE_ID.matcher(id).matches()
                    || !STORE_ID.matcher(song).matches() || !appleCandidate(query, title, artist) || !editionMatches(query, name)) continue;
            // Apple song dates can refer to an older single. Resolve the collection when selected.
            var edition = new Edition(Provider.APPLE, id, song, name, "", "US", "",
                    title, LibraryText.credit(artist), track.optLong("trackTimeMillis"), "", true, track.optInt("trackNumber"));
            found.putIfAbsent(id + "/" + song, new CoverLinks(edition, appleArtwork(track)));
        }
    }

    Choice resolve(Edition edition, BooleanSupplier cancelled, Documents files) throws Exception {
        return switch (edition.provider()) {
            case BRAINZ -> brainzChoice(edition, cancelled, files);
            case APPLE -> appleChoice(edition, files);
            case DEEZER -> deezerChoice(edition, files);
        };
    }

    private Choice brainzChoice(Edition edition, BooleanSupplier cancelled, Documents files) throws Exception {
        JSONObject release = brainzJson("release/" + edition.id() + "?fmt=json&inc=artist-credits+recordings+release-groups+labels",
                cancelled);
        if (cancelled.getAsBoolean()) return null;
        if (!edition.id().equals(value(release, "id"))) throw new IOException("MusicBrainz вернул другое издание.");
        JSONArray media = release.optJSONArray("media");
        for (JSONObject medium : objects(media)) {
            for (JSONObject track : objects(medium.optJSONArray("tracks"))) {
                JSONObject recording = track.optJSONObject("recording");
                if (!edition.trackId().equals(value(recording, "id"))) continue;
                String title = value(track, "title"), artist = artistCredit(track.optJSONArray("artist-credit"));
                JSONObject group = release.optJSONObject("release-group");
                String first = value(group, "first-release-date"), issued = value(release, "date");
                int precision = Math.min(first.length(), issued.length());
                boolean later = precision >= 4 && first.substring(0, precision).compareTo(issued.substring(0, precision)) < 0;
                JSONArray types = group == null ? null : group.optJSONArray("secondary-types");
                Choice facts = choice(edition, title.isEmpty() ? edition.trackTitle() : title,
                        artist.isEmpty() ? edition.artist() : artist, value(release, "title"),
                        artistCredit(release.optJSONArray("artist-credit")), date(value(release, "date")),
                        files.positions("brainz", release, edition.trackId(), null), value(release, "barcode"));
                JSONArray info = release.optJSONArray("label-info");
                var imprints = new java.util.LinkedHashSet<String>();
                for (int i = 0; info != null && i < info.length(); i++) {
                    JSONObject item = info.optJSONObject(i);
                    if (item == null || item.optJSONObject("label") == null) continue;
                    String name = value(item.optJSONObject("label"), "name").trim();
                    if (!name.isEmpty() && !name.startsWith("[")) imprints.add(name);
                }
                if (imprints.size() == 1) facts.tags().put("label", imprints.iterator().next());
                if (info != null && info.length() == 1 && info.optJSONObject(0) != null)
                    facts.tags().put("_catalog", value(info.optJSONObject(0), "catalog-number"));
                facts.tags().put("_trackItems", track.optString("artist-credit", "[]"));
                facts.tags().put("_albumItems", release.optString("artist-credit", "[]"));
                return new Choice(edition, facts.tags(), facts.barcode(), later, types == null ? "[]" : types.toString(), "", null);
            }
        }
        throw new IOException("Запись больше не найдена в списке треков этого релиза.");
    }

    private Choice appleChoice(Edition edition, Documents files) throws Exception {
        JSONObject response = json(APPLE + "lookup?id=" + edition.id() + "&entity=song&country=US&limit=200");
        JSONObject album = null, track = null;
        for (JSONObject item : objects(response.optJSONArray("results"))) {
            if (!edition.id().equals(value(item, "collectionId"))) continue;
            if ("collection".equals(value(item, "wrapperType"))) album = item;
            if ("song".equals(value(item, "kind")) && edition.trackId().equals(value(item, "trackId"))) track = item;
        }
        if (album == null || track == null) throw new IOException("Apple Music не вернул альбом и выбранный трек.");
        return choice(edition, value(track, "trackName"), value(track, "artistName"), value(album, "collectionName"),
                value(album, "artistName"), date(value(album, "releaseDate")),
                files.positions("apple", album, track.toString(), response.optJSONArray("results")), "");
    }

    private Choice deezerChoice(Edition edition, Documents files) throws Exception {
        JSONObject track = json(DEEZER + "track/" + edition.trackId());
        JSONObject album = json(DEEZER + "album/" + edition.id());
        if (!edition.trackId().equals(value(track, "id")) || !edition.id().equals(value(album, "id"))
                || !edition.id().equals(value(track.optJSONObject("album"), "id"))) {
            throw new IOException("Deezer не вернул выбранный трек и релиз.");
        }
        JSONArray tracks = album.optJSONObject("tracks") == null ? null : album.optJSONObject("tracks").optJSONArray("data");
        int count = album.optInt("nb_tracks");
        if (count > 1 && count <= 200 && (tracks == null || tracks.length() != count
                || tracks.optJSONObject(0) == null || tracks.optJSONObject(0).optInt("disk_number") == 0)) {
            try {
                tracks = json(DEEZER + "album/" + edition.id() + "/tracks?limit=200").optJSONArray("data");
            } catch (IOException unavailable) {
                if (stopped) throw unavailable;
            }
        }
        String albumArtist = deezerCredit(album);
        return choice(edition, deezerTitle(track), deezerCredit(track), value(album, "title"),
                albumArtist, date(value(album, "release_date")),
                files.positions("deezer", album, track.toString(), tracks),
                value(album, "upc"));
    }

    private static Choice choice(Edition edition, String title, String artist, String album, String albumArtist,
                                 String date, JSONObject numbers, String barcode) {
        var fields = new LinkedHashMap<String, String>();
        fields.put("title", title);
        fields.put("artist", LibraryText.credit(artist));
        fields.put("album", album);
        fields.put("albumartist", LibraryText.credit(albumArtist));
        fields.put("date", date);
        fields.put("tracknumber", numbers.optString("tracknumber"));
        fields.put("discnumber", numbers.optString("discnumber"));
        fields.put("remixer", remixer(title));
        return new Choice(edition, fields, barcode.matches("[0-9]{8,14}") ? barcode : "", false, "[]", "", null);
    }

    Result<Cover> covers(Query query, Edition selected, BooleanSupplier cancelled) {
        var results = new ArrayList<Cover>();
        var warnings = new LinkedHashSet<String>();
        for (Provider provider : Provider.values()) {
            if (cancelled.getAsBoolean()) break;
            if (selected != null && selected.provider() != provider) continue;
            try {
                if (provider == Provider.BRAINZ) {
                    List<Edition> editions = selected == null ? brainz(query, cancelled)
                            : Collections.singletonList(selected);
                    archiveCovers(editions, results, warnings, cancelled);
                } else {
                    List<CoverLinks> matches = provider == Provider.DEEZER
                            ? selected == null ? deezerTracks(query, cancelled) : deezerAlbum(selected)
                            : selected == null ? appleTracks(query, cancelled) : appleAlbum(selected);
                    storeCovers(matches, results, warnings, cancelled);
                }
            } catch (Exception error) {
                coverWarning(provider, warnings, error);
            }
        }
        results.sort(Comparator.comparing(Cover::edition, priority(query)));
        return new Result<>(results, String.join("\n", warnings));
    }

    private void archiveCovers(List<Edition> editions, List<Cover> results, Set<String> warnings,
                               BooleanSupplier cancelled) {
        var groups = new HashSet<String>();
        int first = results.size();
        int inspected = 0;
        for (Edition edition : editions) {
            if (results.size() - first >= COVERS_PER_PROVIDER || inspected++ >= 6 || cancelled.getAsBoolean()) break;
            try {
                Cover cover = loadCover(edition, false, archiveLinks("release", edition.id()), cancelled);
                if (cover == null && MBID.matcher(edition.group()).matches() && groups.add(edition.group())) {
                    cover = loadCover(edition, true, archiveLinks("release-group", edition.group()), cancelled);
                }
                if (cover != null) addCover(results, cover);
            } catch (IOException error) {
                coverWarning(Provider.BRAINZ, warnings, error);
            }
        }
        if (results.size() == first && editions.size() > 6 && !cancelled.getAsBoolean()) {
            warnings.add("В Cover Art Archive проверены первые издания. Можно уточнить название релиза.");
        }
    }

    private void storeCovers(List<CoverLinks> matches, List<Cover> results, Set<String> warnings,
                             BooleanSupplier cancelled) {
        int first = results.size(), inspected = 0;
        var seen = new HashSet<String>();
        for (CoverLinks match : matches) {
            if (results.size() - first >= COVERS_PER_PROVIDER || inspected >= 5 || cancelled.getAsBoolean()) break;
            if (match.addresses().length == 0 || !seen.add(match.edition().id())) continue;
            inspected++;
            try {
                Cover cover = loadCover(match.edition(), false, match.addresses(), cancelled);
                if (cover != null) addCover(results, cover);
            } catch (IOException error) {
                coverWarning(match.edition().provider(), warnings, error);
            }
        }
    }

    private static void coverWarning(Provider provider, Set<String> warnings, Exception error) {
        String source = provider == Provider.BRAINZ ? "Cover Art Archive" : provider.label;
        Log.w("TagCleaner", source + " artwork lookup failed", error);
        warnings.add(source + " вернул часть результатов или временно недоступен.");
    }

    private static void addCover(List<Cover> results, Cover cover) {
        boolean duplicate = results.stream().anyMatch(found -> found.edition().provider() == cover.edition().provider()
                && found.width() == cover.width() && found.height() == cover.height()
                && found.preview().sameAs(cover.preview()));
        if (duplicate) {
            cover.cachedImage().delete();
            cover.preview().recycle();
        } else results.add(cover);
    }

    private static boolean lowDetail(Bitmap image) {
        int width = image.getWidth(), height = image.getHeight();
        int[] pixels = new int[width * height];
        image.getPixels(pixels, 0, width, 0, 0, width, height);
        return lowDetail(pixels, width, height);
    }

    // One-split classifier for Android thumbnails, calibrated separately from desktop JPEGs.
    static boolean lowDetail(int[] pixels, int width, int height) {
        if (Math.min(width, height) < 112) return false;
        int contrast = 0, curvature = 0;
        for (int y = 0; y < 112; y++) {
            int row = y * height / 112 * width;
            int previous = 0, slope = 0;
            for (int x = 0; x < 112; x++) {
                int rgb = pixels[row + x * width / 112];
                int gray = (299 * ((rgb >> 16) & 255) + 587 * ((rgb >> 8) & 255)
                        + 114 * (rgb & 255) + 500) / 1000;
                int delta = gray - previous;
                if (x > 0) contrast += Math.abs(delta);
                if (x > 1) curvature += Math.abs(delta - slope);
                previous = gray;
                slope = delta;
            }
        }
        return contrast >= 112 * 111 && curvature * 111 <= 1.33951 * contrast * 110;
    }

    private Cover loadCover(Edition edition, boolean group, String[] addresses, BooleanSupplier cancelled)
            throws IOException {
        IOException failure = null;
        for (String address : addresses) {
            if (cancelled.getAsBoolean()) return null;
            try {
                byte[] bytes = fetch(address, Documents.IMAGE_LIMIT);
                if (bytes == null) continue;
                var preview = Documents.catalogPreview(bytes);
                File image = null;
                try {
                    image = File.createTempFile("catalog-art-", ".image", cache);
                    try (var output = new FileOutputStream(image)) {
                        output.write(bytes);
                    }
                    boolean soft = Math.min(preview.width(), preview.height()) >= 250 && lowDetail(preview.bitmap());
                    return new Cover(edition, group, address, image, preview.bitmap(), preview.width(), preview.height(), soft);
                } catch (IOException error) {
                    if (image != null) image.delete();
                    preview.bitmap().recycle();
                    throw error;
                }
            } catch (IOException error) {
                failure = error;
            }
        }
        if (failure != null) throw failure;
        return null;
    }

    byte[] artwork(Cover cover) throws IOException {
        try (var input = new FileInputStream(cover.cachedImage())) {
            return Documents.readLimited(input, Documents.IMAGE_LIMIT);
        } catch (FileNotFoundException evicted) {
            // Android can reclaim cache space while the result is still open.
        }
        byte[] bytes = fetch(cover.address(), Documents.IMAGE_LIMIT);
        if (bytes == null) throw new IOException("Обложка больше недоступна в каталоге.");
        return bytes;
    }

    private static String[] archiveLinks(String scope, String id) {
        String base = ARCHIVE + scope + "/" + id + "/front";
        return new String[]{base + "-1200", base + "-500"};
    }

    private List<CoverLinks> appleAlbum(Edition edition) throws Exception {
        JSONObject data = json(APPLE + "lookup?id=" + edition.id() + "&country=US");
        for (JSONObject album : objects(data.optJSONArray("results"))) {
            if (edition.id().equals(value(album, "collectionId"))) {
                return Collections.singletonList(new CoverLinks(edition, appleArtwork(album)));
            }
        }
        return Collections.emptyList();
    }

    private static String[] appleArtwork(JSONObject item) {
        String image = value(item, "artworkUrl100");
        if (!imageHost(image, "mzstatic.com")) return new String[0];
        if (!APPLE_ART_SIZE.matcher(image).find()) return new String[]{image};
        return new String[]{APPLE_ART_SIZE.matcher(image).replaceFirst("/1200x1200bb."),
                APPLE_ART_SIZE.matcher(image).replaceFirst("/600x600bb."), image};
    }

    private List<CoverLinks> deezerTracks(Query query, BooleanSupplier cancelled) throws Exception {
        if (cancelled.getAsBoolean()) return Collections.emptyList();
        String term = lookupArtist(query) + " " + query.title();
        JSONObject data = json(DEEZER + "search?limit=30&q=" + encode(term));
        if (data.optJSONArray("data") == null) throw new IOException("Нет ответа Deezer.");
        var raw = new ArrayList<>(objects(data.optJSONArray("data")));
        Exception partialFailure = null;
        String[] parts = ARTIST_JOIN.split(lookupArtist(query));
        if (parts.length > 1 && !cancelled.getAsBoolean()) {
            try {
                JSONObject fallback = json(DEEZER + "search?limit=30&q=" + encode(parts[0].trim() + " " + query.title()));
                if (fallback.optJSONArray("data") == null) throw new IOException("Нет ответа Deezer.");
                raw.addAll(objects(fallback.optJSONArray("data")));
            } catch (Exception error) {
                partialFailure = error;
            }
        }
        var result = new LinkedHashMap<String, CoverLinks>();
        int detailRequests = 0;
        for (JSONObject track : raw) {
            if (cancelled.getAsBoolean()) break;
            JSONObject album = track.optJSONObject("album");
            String albumId = value(album, "id"), trackId = value(track, "id"), name = value(album, "title");
            String title = deezerTitle(track);
            String artist = value(track.optJSONObject("artist"), "name"), releaseDate = date(value(track, "release_date"));
            if (!STORE_ID.matcher(trackId).matches() || !STORE_ID.matcher(albumId).matches()
                    || !titleKey(query.title()).equals(titleKey(title)) || !editionMatches(query, name)
                    || result.containsKey(trackId)) continue;
            if (!matches(query, title, artist) && artistKeys(query.artist()).contains(key(artist))
                    && detailRequests++ < 6) {
                try {
                    JSONObject detail = json(DEEZER + "track/" + trackId);
                    if (trackId.equals(value(detail, "id"))) {
                        title = deezerTitle(detail);
                        artist = deezerCredit(detail);
                        releaseDate = date(value(detail, "release_date"));
                    }
                } catch (Exception error) {
                    partialFailure = error;
                }
            }
            if (!matches(query, title, artist)) continue;
            var edition = new Edition(Provider.DEEZER, albumId, trackId, name, releaseDate, "", "", title, artist,
                    track.optLong("duration") * 1000, "", true, track.optInt("track_position"));
            result.put(trackId, new CoverLinks(edition, deezerArtwork(album)));
        }
        if (result.isEmpty() && partialFailure != null) throw partialFailure;
        var matches = new ArrayList<>(result.values());
        matches.sort(Comparator.comparing(CoverLinks::edition, priority(query)));
        return matches;
    }

    private List<CoverLinks> deezerAlbum(Edition edition) throws Exception {
        JSONObject album = json(DEEZER + "album/" + edition.id());
        return edition.id().equals(value(album, "id"))
                ? Collections.singletonList(new CoverLinks(edition, deezerArtwork(album))) : Collections.emptyList();
    }

    private static String[] deezerArtwork(JSONObject album) {
        var addresses = new LinkedHashSet<String>();
        for (String size : new String[]{"cover_xl", "cover_big", "cover_medium"}) {
            String address = value(album, size);
            if (imageHost(address, "dzcdn.net")) addresses.add(address);
        }
        return addresses.toArray(new String[0]);
    }

    private static String deezerTitle(JSONObject track) {
        String title = value(track, "title"), version = value(track, "title_version");
        return version.isEmpty() || key(version).equals("original mix") || key(title).contains(key(version))
                ? title : title + " (" + version + ")";
    }

    private static String deezerCredit(JSONObject item) {
        var names = new LinkedHashSet<String>();
        for (JSONObject contributor : objects(item.optJSONArray("contributors"))) {
            String role = value(contributor, "role"), name = value(contributor, "name");
            if (!name.isEmpty() && ("Main".equalsIgnoreCase(role) || "Featured".equalsIgnoreCase(role))) names.add(name);
        }
        return names.isEmpty() ? value(item.optJSONObject("artist"), "name") : String.join(" & ", names);
    }

    private static boolean imageHost(String address, String domain) {
        try {
            String host = new URL(address).getHost().toLowerCase(Locale.ROOT);
            return host.equals(domain) || host.endsWith("." + domain);
        } catch (IOException invalid) {
            return false;
        }
    }

    static boolean matches(Query query, String title, String artist) {
        return titleKey(query.title()).equals(titleKey(title)) && (sameArtists(query.artist(), artist)
                || (!remixer(title).isEmpty() && sameArtists(lookupArtist(query), withoutRemixer(artist, remixer(title)))));
    }

    private static Set<String> artistKeys(String artists) {
        var keys = new LinkedHashSet<String>();
        for (String name : ARTIST_JOIN.split(LibraryText.credit(artists)
                .replaceAll("(?i)\\bDodge\\s*&\\s*Fuski\\b", "DodgeFuski"))) {
            String normalized = key(name);
            if (!normalized.isEmpty()) keys.add(normalized);
        }
        return keys;
    }

    private static boolean sameArtists(String expected, String actual) {
        if (key(expected).equals(key(actual))) return true;
        Set<String> names = artistKeys(expected);
        return !names.isEmpty() && names.equals(artistKeys(actual));
    }

    private static String lookupArtist(Query query) { return withoutRemixer(query.artist(), remixer(query.title())); }

    private static String withoutRemixer(String artist, String remixer) {
        if (remixer.isEmpty()) return artist;
        var parts = new ArrayList<String>();
        Set<String> authors = artistKeys(remixer);
        if (authors.isEmpty() || !artistKeys(artist).containsAll(authors)) return artist;
        // Never strip just one component of an atomic group.
        if (artistKeys(artist).contains("dodgefuski")) return artist;
        for (String part : ARTIST_JOIN.split(artist)) {
            if (!authors.contains(key(part))) parts.add(part);
        }
        return parts.isEmpty() ? artist : String.join(" & ", parts);
    }

    static String remixer(String title) {
        var match = REMIXER.matcher(title);
        if (match.find()) return match.group(1).trim();
        var dash = DASH_REMIX.matcher(title);
        return dash.find() ? dash.group(1).trim() : "";
    }

    private static String titleKey(String title) {
        title = title.replaceFirst("(?i)\\s*(?:\\(original\\s+mix\\)|\\[original\\s+mix\\]|[-–—]\\s*original\\s+mix)\\s*$", "");
        title = DASH_REMIX.matcher(title).replaceFirst(" ($1 Remix)");
        var match = REMIXER.matcher(title);
        if (match.find()) {
            String author = key(match.group(1)).replace(" ", "");
            title = title.substring(0, match.start()) + " " + author + " remix " + title.substring(match.end());
        }
        return key(title);
    }

    private static boolean editionMatches(Query query, String name) {
        return !name.isEmpty() && (query.edition().isEmpty() || LibraryText.contains(LibraryText.key(name), LibraryText.key(query.edition()).split(" ")));
    }

    // Pairwise logistic model shared with ui.editor.edition_score.
    static double score(Query query, Edition edition) {
        boolean album = !query.preferredAlbum().isEmpty()
                && albumKey(edition.name()).equals(albumKey(query.preferredAlbum()));
        boolean position = query.position() > 0 && query.position() == edition.position();
        double proximity = query.duration() > 0 && edition.length() > 0
                ? Math.max(0, 1 - Math.abs(query.duration() - edition.length()) / 2000.0) : 0;
        return (album ? 4.309 : 0) + (position ? 3.926 : 0) + 2.100 * proximity;
    }

    private static Comparator<Edition> priority(Query query) {
        return Comparator.comparing((Edition value) -> durationDiffers(query.duration(), value.length()))
                .thenComparingDouble(value -> -score(query, value))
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

    private JSONObject json(String address) throws Exception {
        byte[] bytes = fetch(address, JSON_LIMIT);
        if (bytes == null) throw new IOException("Каталог не вернул данные.");
        return new JSONObject(new String(bytes, StandardCharsets.UTF_8));
    }

    JSONArray publicationLinks(android.content.Context context, String artist, String title) throws Exception {
        String url = "https://soundcloud.com/search/sounds?q=" +
                java.net.URLEncoder.encode(artist + " " + title, "UTF-8");
        String page = publication(url);
        return new JSONArray(Documents.sharedModule(context).callAttr("publication_links", page, artist, title).toString());
    }

    String publication(String address) throws IOException {
        byte[] data = fetch(address, 2 * 1024 * 1024, true);
        if (data == null) throw new IOException("Публикация не найдена.");
        return new String(data, java.nio.charset.StandardCharsets.UTF_8);
    }

    private byte[] fetch(String address, int limit) throws IOException {
        return fetch(address, limit, false);
    }

    private byte[] fetch(String address, int limit, boolean publication) throws IOException {
        URL url = new URL(address);
        for (int redirect = 0; redirect <= 4; redirect++) {
            String host = url.getHost().toLowerCase(Locale.ROOT);
            if (!"https".equals(url.getProtocol()) || url.getUserInfo() != null || url.getPort() != -1
                    || !(publication ? (host.equals("soundcloud.com") || host.equals("www.soundcloud.com")
                    || host.equals("m.soundcloud.com")) : host.equals("musicbrainz.org") || host.equals("itunes.apple.com") || host.equals("api.deezer.com")
                    || host.equals("coverartarchive.org") || host.equals("archive.org") || host.endsWith(".archive.org")
                    || host.equals("mzstatic.com") || host.endsWith(".mzstatic.com")
                    || host.equals("dzcdn.net") || host.endsWith(".dzcdn.net"))) {
                throw new IOException("Каталог перенаправил запрос на неизвестный сервер.");
            }
            var connection = (HttpURLConnection) url.openConnection();
            connection.setRequestProperty("User-Agent", publication ? "TagCleaner/1.15 (public release metadata)" : USER_AGENT);
            connection.setConnectTimeout(6000);
            connection.setReadTimeout(6000);
            connection.setInstanceFollowRedirects(false);
            try {
                active.add(connection);
                if (stopped) throw new IOException("Поиск остановлен.");
                int status = connection.getResponseCode();
                if (status == 404) return null;
                if (status >= 300 && status < 400) {
                    String target = connection.getHeaderField("Location");
                    if (target == null) throw new IOException("Сервер не вернул адрес перенаправления.");
                    url = new URL(url, target.replaceFirst("^http://", "https://"));
                } else if (status == 200) {
                    if (publication && !String.valueOf(connection.getContentType()).toLowerCase(Locale.ROOT).startsWith("text/html"))
                        throw new IOException("Ожидается страница SoundCloud.");
                    try (var stream = connection.getInputStream()) {
                        return Documents.readLimited(stream, limit);
                    }
                } else {
                    throw new HttpStatus(status);
                }
            } finally {
                active.remove(connection);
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
