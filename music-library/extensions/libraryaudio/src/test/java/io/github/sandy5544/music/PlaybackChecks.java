package io.github.sandy5544.music;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static io.github.sandy5544.music.SourcePolicy.Song;

public final class PlaybackChecks {
    private static final String A = "https://a.invalid/library";
    private static final String B = "https://b.invalid";
    private static final Song SONG = new Song("video", "ಮಳೆ!", "A & B", "IN-ABC-26-01234", 182000);

    private static void check(boolean test, String message) {
        if (!test) throw new AssertionError(message);
    }

    public static void matching() {
        check(SONG.match("ಮಳೆ", "a & b", "", 180000) == 1, "Unicode and inclusive duration");
        check(SONG.match("ಮಳೆ", "A & B", "", 184001) == 0, "duration mismatch");
        check(SONG.match("ಮಳೆ", "A & B", "", -1) == 0, "missing duration");
        check(SONG.match("ಮಳೆ", "A & B", "INABC2601235", 182000) == 0, "conflicting ISRC");
        check(SONG.match("Alternate", "B", "inabc2601234", 182000) == 2, "ISRC");
        check(SONG.match("ಮಳೆ live", "A & B", "", 182000) == 0, "live version");
        check(SONG.match("ಮಳೆ", "Other", "", 182000) == 0, "cover");
        check(SourcePolicy.pair(SONG, new Song("", "ಮಳೆ", "A & B", "", 182000)).id.equals("video"),
                "video ID from player response");
        check(SourcePolicy.pair(SONG, new Song("next", "ಮಳೆ", "A & B", "", 182000)) == null, "stale ID");
        check(SourcePolicy.pair(SONG, new Song("", "Another", "Other", "", 182000)) == null, "stale title");
        check(SourcePolicy.pair(null, SONG) == null, "unknown response");
    }

    public static void privacy() {
        for (String url : Arrays.asList("http://a.invalid", "file:///test", "https://a.invalid@b.invalid",
                "https://x.invalid#token", "https://x.invalid?secret=1", "https:///test", "https://x:65536")) {
            try {
                SourcePolicy.base(url);
                throw new AssertionError("accepted unsafe URL");
            } catch (IllegalArgumentException expected) {}
        }
        check(SourcePolicy.base(A + "/manifest.json").equals(A), "manifest normalization");
        LibraryClient client = new LibraryClient(uri -> { throw new AssertionError("unexpected request"); });
        check(!client.play(SONG, Collections.emptyList(), s -> true), "empty configuration");
        check(!client.play(new Song("", "", "", "", 0), Collections.singletonList(A), s -> true),
                "empty metadata");
    }

    private static JSONObject track(String id) throws Exception {
        return new JSONObject().put("id", id).put("artist", "A & B").put("title", "ಮಳೆ").put("duration", 182);
    }

    public static void resolver() {
        List<String> requests = new ArrayList<>();
        AtomicInteger lookups = new AtomicInteger();
        LibraryClient client = new LibraryClient(uri -> {
            String path = uri.toString();
            if (path.endsWith("/manifest.json")) return new JSONObject().put("name", "Library");
            if (path.contains("/search?")) {
                check(path.contains("A%20%26%20B") && !path.contains("video"), "private query");
                lookups.incrementAndGet();
                return new JSONObject().put("tracks", new JSONArray().put(track("x/y")));
            }
            check(path.contains("/stream/x%2Fy?quality="), "encoded id");
            requests.add(path);
            boolean lossless = path.endsWith("LOSSLESS");
            if (lossless && path.startsWith(A)) throw new IOException("Unavailable");
            return new JSONObject().put("streamUrl", "https://media.invalid/file")
                    .put("track", new JSONObject().put("id", "x/y").put("bitrate", 320000)
                            .put("mimeType", lossless ? "audio/flac" : "audio/mpeg"));
        });
        List<String> order = Arrays.asList(A, B);
        check(client.play(SONG, order, s -> s.mime.equals("audio/flac")), "second library lossless");
        check(requests.size() == 2 && requests.get(0).startsWith(A)
                && requests.get(1).startsWith(B), "source ordering");
        check(client.play(SONG, order, s -> s.mime.equals("audio/mpeg")), "decoder failure retries high");
        check(requests.size() == 5 && requests.get(4).endsWith("HIGH"), "quality before priority");
        check(client.play(SONG, order, s -> s.mime.equals("audio/flac")), "quality resets");
        check(lookups.get() == 2 && requests.size() == 7, "cache matches, refresh stream URLs");
    }

    public static void fallback() {
        for (String test : Arrays.asList("ambiguous", "drm", "http", "weak", "signed", "mismatch", "unknown")) {
            LibraryClient client = new LibraryClient(uri -> {
                if (uri.getPath().endsWith("manifest.json")) {
                    return new JSONObject().put("name", "Private").put("signedRequests", test.equals("signed"));
                }
                check(!test.equals("signed"), "signed endpoint contacted");
                if (uri.getPath().endsWith("search")) {
                    JSONArray rows = new JSONArray().put(track("one"));
                    if (test.equals("ambiguous")) rows.put(track("two"));
                    return new JSONObject().put("results", rows);
                }
                check(!test.equals("ambiguous"), "ambiguous track resolved");
                return new JSONObject().put("encrypted", test.equals("drm") ? "1" : false)
                        .put("id", test.equals("mismatch") ? "other" : "one")
                        .put("codec", test.equals("weak") ? "mp3" : test.equals("unknown") ? "unknown" : "flac")
                        .put("bitrate", 128).put("url", test.equals("http") ? "http://a.invalid" : A);
            });
            check(!client.play(SONG, Collections.singletonList(A), s -> true), "unsafe match " + test);
        }
    }

    public static void pcm() {
        check(PcmWindow.songTimeUs(1_000_004_000_000L, 4000) == 4000000, "renderer offset");
        check(PcmWindow.songTimeUs(9000000, 4000) == -1, "unrelated timestamp");
        check(PcmWindow.frameAt(1000000, 44100) == 44100, "frames per second");
        PcmWindow buffer = new PcmWindow(8000, 47998);
        check(buffer.borrow(47998, 4) == null, "starved");
        buffer.append(ByteBuffer.wrap(new byte[]{1,2,3,4, 5,6,7,8, 9,10,11,12}), 47998);
        ByteBuffer first = buffer.borrow(47998, 12);
        check(first.remaining() == 8 && first.get() == 1, "wrap makes a short write");
        check(buffer.borrow(47999, 4).get() == 5, "retry starts at actual frame");
        check(buffer.borrow(48000, 4).get() == 9, "ring wrap");
        check(buffer.borrow(48000, 8) == null && buffer.borrow(48000, 3) == null, "underrun and alignment");
        check(buffer.borrow(100, 4) == null, "seek outside the window");
        try {
            buffer.append(ByteBuffer.allocate(4), 49000);
            throw new AssertionError("accepted a gap");
        } catch (IllegalArgumentException expected) {}
    }

    public static void main(String[] args) {
        matching();
        privacy();
        resolver();
        fallback();
        pcm();
        System.out.println("All personal library playback checks passed.");
    }
}
