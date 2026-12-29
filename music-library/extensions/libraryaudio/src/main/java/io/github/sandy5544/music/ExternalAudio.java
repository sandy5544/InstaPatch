package io.github.sandy5544.music;

import android.app.Activity;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static io.github.sandy5544.music.SourcePolicy.Song;

/** Entry points injected into YouTube Music. No app objects are passed to a library. */
public final class ExternalAudio {
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();
    private static final LibraryClient CLIENT = new LibraryClient(LibraryClient::json);
    private static List<String> sources = Collections.emptyList();
    private static WeakReference<MediaSession> session = new WeakReference<>(null);
    private static Song response, metadata;
    private static Future<?> future;
    private static volatile LibraryDecoder current;
    private static volatile PlaybackState state;

    public static void attach(Activity activity) {
        new Handler(Looper.getMainLooper()).post(() -> {
            if (activity.isFinishing() || activity.isDestroyed()) return;
            try {
                AudioSettings.load(activity);
            } catch (RuntimeException ignored) {
                configure(Collections.emptyList());
            }
        });
    }

    public static void bind(android.view.View timeBar) {
        new AudioSettings(timeBar);
    }

    static synchronized void configure(List<String> enabled) {
        if (sources.equals(enabled)) return;
        sources = enabled;
        stop();
        reconcile();
    }

    // VideoDetails.musicVideoType in the inspected build. Unknown, OMV, UGC, live and podcasts
    // always clear the active reader, including when the video has identical title and artist.
    public static synchronized void onSong(String id, String title, long ms, int type) {
        response = (type == 1 || type == 6 || type == 9)
                ? new Song(id, title, "", null, ms) : null;
        reconcile();
    }

    private static void selectSession(MediaSession next) {
        if (session.get() != next) {
            stop();
            session = new WeakReference<>(next);
            metadata = null;
            state = null;
        }
    }

    public static synchronized void onMetadata(MediaSession owner, MediaMetadata data) {
        selectSession(owner);
        metadata = null;
        try {
            if (data != null && data.getLong("android.media.metadata.ADVERTISEMENT") == 0) {
                metadata = new Song(data.getString(MediaMetadata.METADATA_KEY_MEDIA_ID),
                        data.getString(MediaMetadata.METADATA_KEY_TITLE),
                        data.getString(MediaMetadata.METADATA_KEY_ARTIST),
                        data.getString("android.media.metadata.ISRC"),
                        data.getLong(MediaMetadata.METADATA_KEY_DURATION));
            }
        } catch (RuntimeException ignored) {
            // Incomplete or incorrectly typed metadata must invalidate the last song.
        }
        reconcile();
    }

    public static synchronized void onState(MediaSession owner, PlaybackState playback) {
        selectSession(owner);
        state = playback;
        reconcile();
    }

    private static boolean playing(PlaybackState s) {
        return s != null && s.getState() == PlaybackState.STATE_PLAYING
                && s.getPlaybackSpeed() == 1f && s.getPosition() >= 0;
    }

    private static void reconcile() {
        if (sources.isEmpty() || !playing(state)) {
            stop();
            return;
        }
        Song song = SourcePolicy.pair(response, metadata);
        if (song == null) {
            stop();
            return;
        }
        if (current != null && song.same(current.song)) return;
        stop();
        LibraryDecoder next = new LibraryDecoder(CLIENT, sources, song);
        current = next;
        future = WORKER.submit(next);
    }

    private static void stop() {
        current = null;
        if (future != null) {
            future.cancel(true);
            future = null;
        }
    }

    // Record the original buffer and timestamp without reading, rewriting or retaining its bytes.
    private static final class Input {
        ByteBuffer data;
        long timestampUs;
        int initialPosition;
        LibraryDecoder owner;
    }
    private static final ThreadLocal<Input> INPUT = ThreadLocal.withInitial(Input::new);

    public static void onBuffer(ByteBuffer buffer, long ptsUs, long offsetUs) {
        LibraryDecoder job = current;
        if (job == null || buffer == null) return;
        Input input = INPUT.get();
        long timestamp = offsetUs >= 0 && offsetUs <= ptsUs ? ptsUs - offsetUs : ptsUs;
        if (input.data != buffer || input.timestampUs != timestamp || input.owner != job) {
            input.data = buffer;
            input.timestampUs = timestamp;
            input.initialPosition = buffer.position();
            input.owner = job;
        }
    }

    private static ByteBuffer alternate(LibraryDecoder job, AudioTrack track, ByteBuffer data, int count) {
        Input input = INPUT.get();
        PlaybackState s = state;
        if (input.owner != job || input.data != data || !playing(s)
                || count > data.remaining() || count <= 0 || count % PcmWindow.FRAME != 0
                || track.getAudioFormat() != AudioFormat.ENCODING_PCM_16BIT || track.getChannelCount() != 2
                || (Build.VERSION.SDK_INT >= 29 && track.isOffloadedPlayback())) return null;
        int rate = track.getSampleRate();
        int bytes = data.position() - input.initialPosition;
        if (rate < 8000 || rate > 192000 || bytes < 0 || bytes % PcmWindow.FRAME != 0) return null;
        long age = SystemClock.elapsedRealtime() - s.getLastPositionUpdateTime();
        if (age < 0 || s.getLastPositionUpdateTime() == 0) return null;
        long time = PcmWindow.songTimeUs(input.timestampUs, s.getPosition() + age);
        if (time < 0 || time >= job.song.durationMs * 1000) return null;
        if (!job.claim(rate)) return null;
        long frame = PcmWindow.frameAt(time, rate) + bytes / PcmWindow.FRAME;
        job.wanted = frame;
        PcmWindow window = job.window;
        return window == null || window.rate != rate ? null : window.borrow(frame, count);
    }

    public static int write(AudioTrack track, ByteBuffer original, int size, int mode) {
        LibraryDecoder job = current;
        if (job == null) return track.write(original, size, mode);
        ByteBuffer replacement = null;
        try {
            replacement = alternate(job, track, original, size);
        } catch (RuntimeException ignored) {
            // A device query can fail while a track is being released.
        }
        if (replacement == null || job != current) {
            job.lastOutputMs = 0;
            return track.write(original, size, mode);
        }
        // Preserve short writes, zero, and error codes. Never replay data on a write failure.
        int written = track.write(replacement, replacement.remaining(), mode);
        if (written > 0) {
            original.position(original.position() + written);
            job.lastOutputMs = SystemClock.elapsedRealtime();
        }
        return written;
    }

    static String badge() {
        LibraryDecoder job = current;
        if (job != null && job.lastOutputMs > 0 && SystemClock.elapsedRealtime() - job.lastOutputMs < 1000) {
            return job.label;
        }
        return "YouTube Music";
    }

    static synchronized String status() {
        if (sources.isEmpty()) return "External playback is off";
        if (current == null) return "Waiting for a song at normal speed";
        return current.status;
    }

    private ExternalAudio() {}
}
