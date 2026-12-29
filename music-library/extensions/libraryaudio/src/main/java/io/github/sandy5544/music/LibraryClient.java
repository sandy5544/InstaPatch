package io.github.sandy5544.music;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.HttpsURLConnection;

/** A single worker owns this resolver. It never stores media URLs or YouTube credentials. */
final class LibraryClient {
    interface JsonRequest { JSONObject get(URI uri) throws Exception; }
    interface Consumer { boolean play(Stream stream) throws Exception; }

    static final class Stream {
        final URI url;
        final String mime, label;

        Stream(URI url, String mime, String label) {
            this.url = url;
            this.mime = mime;
            this.label = label;
        }
    }

    private static final class Match {
        final SourcePolicy.Song song;
        final String id, name;
        final long time = System.nanoTime();

        Match(SourcePolicy.Song song, String id, String name) {
            this.song = song;
            this.id = id;
            this.name = name;
        }
    }

    private final JsonRequest request;
    private final Map<String, Match> matches = new LinkedHashMap<String, Match>(64, .75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Match> entry) {
            return size() > 64;
        }
    };

    LibraryClient(JsonRequest request) {
        this.request = request;
    }

    static HttpsURLConnection open(URI uri) throws IOException {
        HttpsURLConnection connection = (HttpsURLConnection) SourcePolicy.https(uri.toString())
                .toURL().openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setUseCaches(false);
        connection.setConnectTimeout(3000);
        connection.setReadTimeout(5000);
        connection.setRequestProperty("Accept-Encoding", "identity");
        return connection;
    }

    static JSONObject json(URI uri) throws Exception {
        HttpsURLConnection connection = open(uri);
        try {
            connection.setRequestProperty("Accept", "application/json");
            if (connection.getResponseCode() != 200) throw new IOException("Metadata unavailable");
            try (InputStream in = connection.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] block = new byte[8192];
                for (int n; (n = in.read(block)) != -1;) {
                    if (out.size() + n > 256 * 1024) throw new IOException("Metadata too large");
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                    out.write(block, 0, n);
                }
                return new JSONObject(out.toString("UTF-8"));
            }
        } finally {
            connection.disconnect();
        }
    }

    private static String encode(String text) throws Exception {
        return URLEncoder.encode(text, StandardCharsets.UTF_8.name()).replace("+", "%20");
    }

    private static boolean flagged(JSONObject json, String key) {
        if (!json.has(key)) return false;
        Object flag = json.opt(key);
        return !(Boolean.FALSE.equals(flag) || "false".equalsIgnoreCase(String.valueOf(flag))
                || "0".equals(String.valueOf(flag)));
    }

    private static boolean restricted(JSONObject json) {
        return flagged(json, "encrypted") || flagged(json, "drm") || flagged(json, "isEncrypted")
                || json.has("licenseUrl") || json.has("headers");
    }

    private Match search(String base, SourcePolicy.Song song) throws Exception {
        final String key = base + "\n" + song.id;
        Match cached = matches.get(key);
        if (cached != null && cached.song.same(song)
                && System.nanoTime() - cached.time < TimeUnit.MINUTES.toNanos(10)) return cached;
        JSONObject manifest = request.get(URI.create(base + "/manifest.json"));
        String name = manifest.getString("name").trim();
        if (name.isEmpty() || name.length() > 64 || flagged(manifest, "signedRequests")) return null;
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        String q = encode(song.artist + " " + song.title);
        JSONObject result = request.get(URI.create(base + "/search?q=" + q));
        JSONArray rows = result.optJSONArray("tracks");
        if (rows == null) rows = result.getJSONArray("results");

        String best = null;
        int score = 0;
        boolean ambiguous = false;
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null || restricted(row)) continue;
            String id = row.optString("id", row.optString("trackId", "")).trim();
            if (id.isEmpty() || id.equals(".") || id.equals("..") || id.equals("null")
                    || id.length() > 180) continue;
            long duration = row.optLong("durationMs", -1);
            if (duration < 0) {
                duration = row.optLong("duration", -1);
                if (duration > 0 && duration < 10000) duration *= 1000;
            }
            int rank = song.match(row.optString("title"), row.optString("artist"),
                    row.optString("isrc"), duration);
            if (rank > score) {
                best = id;
                score = rank;
                ambiguous = false;
            } else if (rank == score && !id.equals(best)) {
                ambiguous = true;
            }
        }
        Match match = new Match(song, ambiguous ? null : best, name);
        matches.put(key, match);
        return match;
    }

    private Stream resolve(String base, Match match, boolean lossless) throws Exception {
        String quality = lossless ? "LOSSLESS" : "HIGH";
        JSONObject response = request.get(URI.create(base + "/stream/" + encode(match.id)
                + "?quality=" + quality));
        JSONObject info = response.optJSONObject("track");
        if (info == null) info = response;
        if (restricted(response) || restricted(info)
                || !match.id.equals(info.optString("id", match.id))) return null;
        URI url = SourcePolicy.https(response.optString("streamUrl", response.optString("url")));
        int bitrate = info.optInt("bitrate", 0);
        int kbps = bitrate >= 10000 ? bitrate / 1000 : bitrate;
        String format = info.optString("mimeType", info.optString("codec", info.optString("format")));
        String mime = SourcePolicy.mime(format, lossless, kbps);
        if (mime == null) return null;
        String codec = mime.equals("audio/flac") ? "FLAC" : mime.equals("audio/alac") ? "ALAC"
                : mime.equals("audio/mpeg") ? "MP3" : "AAC";
        return new Stream(url, mime, codec + (kbps > 0 ? " · " + kbps + " kbps" : "")
                + " · " + match.name);
    }

    // Try every enabled library at one quality before lowering it for this song only.
    boolean play(SourcePolicy.Song song, List<String> sources, Consumer consumer) {
        if (!song.eligible() || sources.size() > SourcePolicy.MAX_SOURCES) return false;
        for (boolean lossless : new boolean[] { true, false }) {
            for (String source : sources) {
                if (Thread.currentThread().isInterrupted()) return false;
                try {
                    String base = SourcePolicy.base(source);
                    Match match = search(base, song);
                    if (match == null || match.id == null) continue;
                    if (Thread.currentThread().isInterrupted()) return false;
                    Stream stream = resolve(base, match, lossless);
                    if (stream != null && !Thread.currentThread().isInterrupted()
                            && consumer.play(stream)) return true;
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                    return false;
                } catch (Exception ignored) {
                    // Server errors can contain signed URLs. Never put them in app logs.
                }
            }
        }
        return false;
    }
}
