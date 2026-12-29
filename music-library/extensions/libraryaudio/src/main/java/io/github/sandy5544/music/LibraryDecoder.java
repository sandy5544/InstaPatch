package io.github.sandy5544.music;

import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static io.github.sandy5544.music.SourcePolicy.Song;

/** One short-lived decoder per song. The original player remains the sole clock and audio output. */
final class LibraryDecoder implements Runnable {
    private final LibraryClient client;
    private final List<String> sources;
    final Song song;
    private final AtomicReference<Thread> renderer = new AtomicReference<>();
    volatile int rate;
    volatile long wanted = -1;
    volatile long lastOutputMs;
    volatile PcmWindow window;
    volatile String label;
    volatile String status = "Waiting for compatible stereo audio";

    LibraryDecoder(LibraryClient client, List<String> sources, Song song) {
        this.client = client;
        this.sources = sources;
        this.song = song;
    }

    boolean claim(int sampleRate) {
        Thread thread = Thread.currentThread();
        if (renderer.compareAndSet(null, thread)) rate = sampleRate;
        return renderer.get() == thread && rate == sampleRate;
    }

    @Override public void run() {
        try {
            // Wait for local PCM. Cast, offload and unsupported layouts do not even send a lookup.
            while (wanted < 0) Thread.sleep(30);
            status = "Checking your libraries";
            if (!client.play(song, sources, this::decode)) {
                status = "No compatible stream. Playing YouTube Music";
            }
        } catch (InterruptedException stop) {
            Thread.currentThread().interrupt();
        } finally {
            window = null;
        }
    }

    private boolean decode(LibraryClient.Stream stream) throws Exception {
        MediaExtractor extractor = new MediaExtractor();
        MediaCodec decoder = null;
        try (LibraryFile file = new LibraryFile(stream.url)) {
            extractor.setDataSource(file);
            if (extractor.getTrackCount() != 1 || extractor.getDrmInitData() != null) return false;
            MediaFormat format = extractor.getTrackFormat(0);
            if (!stream.mime.equals(format.getString(MediaFormat.KEY_MIME))
                    || !format.containsKey(MediaFormat.KEY_DURATION)
                    || Math.abs(format.getLong(MediaFormat.KEY_DURATION) / 1000 - song.durationMs) > 2000
                    || !compatible(format)) return false;
            extractor.selectTrack(0);
            decoder = MediaCodec.createDecoderByType(stream.mime);
            decoder.configure(format, null, null, 0);
            decoder.start();
            status = "Buffering " + stream.label;
            label = stream.label;
            pump(extractor, decoder);
            return true;
        } finally {
            window = null;
            try {
                if (decoder != null) decoder.release();
            } finally {
                extractor.release();
            }
        }
    }

    private boolean compatible(MediaFormat format) {
        return format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) == 2
                && format.getInteger(MediaFormat.KEY_SAMPLE_RATE) == rate
                && (!format.containsKey(MediaFormat.KEY_PCM_ENCODING)
                    || format.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_16BIT);
    }

    private void pump(MediaExtractor extractor, MediaCodec codec) throws Exception {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        boolean inputDone = false, outputDone = false, ready = false;
        long start = wanted;
        extractor.seekTo(start * 1_000_000L / rate, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
        int idle = 0;
        while (!Thread.currentThread().isInterrupted()) {
            long frame = wanted;
            PcmWindow pcm = window;
            if (pcm != null && (frame < Math.max(pcm.first - rate, pcm.end() - 5L * rate)
                    || frame > pcm.end() + 2L * rate)) {
                // A seek invalidates queued samples, including codec output awaiting release.
                window = null;
                codec.flush();
                extractor.seekTo(frame * 1_000_000L / rate, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
                inputDone = outputDone = ready = false;
                idle = 0;
                continue;
            }
            if (outputDone || (pcm != null && pcm.end() > frame + 3L * rate)) {
                // Keep the tail readable until a skip, seek, stop or a new track arrives.
                Thread.sleep(20);
                continue;
            }

            if (!inputDone) {
                int input = codec.dequeueInputBuffer(5000);
                if (input >= 0) {
                    if ((extractor.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_ENCRYPTED) != 0
                            && extractor.getSampleTime() >= 0) throw new IOException("Encrypted media");
                    ByteBuffer data = codec.getInputBuffer(input);
                    int bytes = extractor.readSampleData(data, 0);
                    if (bytes < 0) {
                        codec.queueInputBuffer(input, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        inputDone = true;
                    } else {
                        codec.queueInputBuffer(input, 0, bytes, extractor.getSampleTime(), 0);
                        extractor.advance();
                    }
                }
            }
            int index = codec.dequeueOutputBuffer(info, 5000);
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (!compatible(codec.getOutputFormat())) throw new IOException("Incompatible PCM");
            } else if (index >= 0) {
                idle = 0;
                try {
                    if (info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        if (!ready && !compatible(codec.getOutputFormat(index))) {
                            throw new IOException("Incompatible PCM");
                        }
                        ready = true;
                        ByteBuffer data = codec.getOutputBuffer(index);
                        data.limit(info.offset + info.size);
                        data.position(info.offset);
                        long position = PcmWindow.frameAt(Math.max(0, info.presentationTimeUs), rate);
                        if (pcm == null) pcm = new PcmWindow(rate, position);
                        pcm.append(data, position);
                        window = pcm;
                        if (pcm.first == position) status = "Ready · " + label;
                    }
                    outputDone = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    if (outputDone && pcm == null) throw new IOException("Empty audio");
                } finally {
                    codec.releaseOutputBuffer(index, false);
                }
            } else if (++idle > 500) {
                throw new IOException("Decoder stalled");
            }
        }
        throw new InterruptedException();
    }
}
