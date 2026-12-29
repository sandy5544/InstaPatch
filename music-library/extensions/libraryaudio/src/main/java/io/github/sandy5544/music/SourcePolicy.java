package io.github.sandy5544.music;

import java.net.URI;
import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Pattern;

/** Pure policy shared by the resolver and its host-side tests. */
final class SourcePolicy {
    static final int MAX_SOURCES = 4;
    static final long MAX_DURATION_MS = 60 * 60 * 1000L;
    private static final Pattern SEPARATORS = Pattern.compile("[^\\p{L}\\p{M}\\p{N}]+");
    private static final Pattern ISRC = Pattern.compile("[A-Z]{2}[A-Z0-9]{3}[0-9]{7}");

    static String normalize(String value) {
        if (value == null) return "";
        String folded = Normalizer.normalize(value, Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
        return SEPARATORS.matcher(folded).replaceAll(" ").trim();
    }

    static String isrc(String value) {
        if (value == null) return "";
        String code = value.trim().replace("-", "").toUpperCase(Locale.ROOT);
        return ISRC.matcher(code).matches() ? code : "";
    }

    static URI https(String url) {
        if (url == null || url.length() > 8192) throw new IllegalArgumentException();
        URI uri = URI.create(url);
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null
                || uri.getUserInfo() != null || uri.getFragment() != null
                || uri.getPort() == 0 || uri.getPort() > 65535) {
            throw new IllegalArgumentException();
        }
        return uri;
    }

    static String base(String input) {
        String value = input.trim();
        URI uri = https(value);
        if (uri.getRawQuery() != null || value.length() > 512) throw new IllegalArgumentException();
        if (value.endsWith("/manifest.json")) value = value.substring(0, value.lastIndexOf('/'));
        while (value.endsWith("/")) value = value.substring(0, value.length() - 1);
        return value;
    }

    static final class Song {
        final String id, title, artist, isrc;
        final long durationMs;

        Song(String id, String title, String artist, String isrc, long durationMs) {
            this.id = id == null ? "" : id.trim();
            this.title = title == null ? "" : title.trim();
            this.artist = artist == null ? "" : artist.trim();
            this.isrc = SourcePolicy.isrc(isrc);
            this.durationMs = durationMs;
        }

        boolean eligible() {
            return !id.isEmpty() && id.length() <= 256 && title.length() + artist.length() < 200
                    && !normalize(title).isEmpty() && !normalize(artist).isEmpty()
                    && durationMs > 0 && durationMs <= MAX_DURATION_MS;
        }

        boolean same(Song other) {
            return other != null && id.equals(other.id) && title.equals(other.title)
                    && artist.equals(other.artist) && isrc.equals(other.isrc)
                    && durationMs == other.durationMs;
        }

        // ISRC beats a textual match. A conflicting ISRC never falls back to text.
        int match(String otherTitle, String otherArtist, String code, long ms) {
            if (ms <= 0 || Math.abs(ms - durationMs) > 2000) return 0;
            if (!isrc.isEmpty() && code != null && !code.trim().isEmpty()) {
                return isrc.equals(SourcePolicy.isrc(code)) ? 2 : 0;
            }
            return normalize(title).equals(normalize(otherTitle))
                    && normalize(artist).equals(normalize(otherArtist)) ? 1 : 0;
        }
    }

    // The response and the media session can change in either order during a skip.
    static Song pair(Song response, Song session) {
        if (response == null || session == null || response.id.isEmpty()
                || (!session.id.isEmpty() && !session.id.equals(response.id))
                || !normalize(response.title).equals(normalize(session.title))
                || response.durationMs <= 0 || session.durationMs <= 0
                || Math.abs(session.durationMs - response.durationMs) > 2000) return null;
        Song song = new Song(response.id, session.title, session.artist, session.isrc, session.durationMs);
        return song.eligible() ? song : null;
    }

    // Only known decoder types are eligible. The actual extractor MIME is checked again.
    static String mime(String format, boolean lossless, int kbps) {
        switch (format.toLowerCase(Locale.ROOT)) {
            case "audio/flac": case "audio/x-flac": case "flac":
                return lossless ? "audio/flac" : null;
            case "audio/alac": case "alac":
                return lossless ? "audio/alac" : null;
            case "audio/mpeg": case "mp3":
                return !lossless && kbps >= 256 ? "audio/mpeg" : null;
            case "audio/aac": case "audio/mp4a-latm": case "aac":
                return !lossless && kbps >= 256 ? "audio/mp4a-latm" : null;
            default: return null;
        }
    }

    private SourcePolicy() {}
}
