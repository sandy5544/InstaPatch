package io.github.sandy5544.music;

import java.nio.ByteBuffer;

/**
 * Single decoder, single audio thread. The decoder never gets more than four seconds ahead.
 * Readers only use the most recent five seconds of a six-second ring. A seek outside this
 * range creates a separate window, so the writer cannot overwrite an in-flight write.
 */
final class PcmWindow {
    static final int FRAME = 4; // 16-bit stereo
    final int rate;
    final long first;
    private final int capacity;
    private final ByteBuffer writer;
    private final ByteBuffer reader;
    private volatile long end;

    PcmWindow(int rate, long first) {
        if (rate < 8000 || rate > 192000 || first < 0) throw new IllegalArgumentException();
        this.rate = rate;
        this.first = end = first;
        capacity = 6 * rate;
        writer = ByteBuffer.allocateDirect(capacity * FRAME);
        reader = writer.duplicate();
    }

    // Media3 can add a large renderer offset. Never guess a gapless or ad offset from wall time.
    static long songTimeUs(long timestampUs, long playheadMs) {
        if (timestampUs < 0 || playheadMs < 0 || playheadMs > SourcePolicy.MAX_DURATION_MS) return -1;
        long time = timestampUs >= 1_000_000_000_000L ? timestampUs - 1_000_000_000_000L : timestampUs;
        return Math.abs(time - playheadMs * 1000) <= 2_000_000 ? time : -1;
    }

    static long frameAt(long timeUs, int rate) {
        return (timeUs * rate + 500_000L) / 1_000_000L;
    }

    long end() { return end; }

    boolean contains(long frame) {
        long last = end;
        return frame >= first && frame >= last - 5L * rate && frame < last;
    }

    void append(ByteBuffer pcm, long position) {
        int frames = pcm.remaining() / FRAME;
        long start = end;
        if (frames > rate / 2 || pcm.remaining() % FRAME != 0 || Math.abs(position - start) > 2) {
            throw new IllegalArgumentException("Discontinuous PCM");
        }
        int offset = (int) (start % capacity) * FRAME;
        writer.position(offset);
        int limit = pcm.limit();
        if (pcm.remaining() > writer.remaining()) {
            pcm.limit(pcm.position() + writer.remaining());
            writer.put(pcm);
            writer.position(0);
            pcm.limit(limit);
        }
        writer.put(pcm);
        end = start + frames; // Volatile publication follows both copies.
    }

    // No allocation, locking, network or waiting on the output path. A wrap is a short write.
    ByteBuffer borrow(long frame, int byteCount) {
        long last = end;
        if (byteCount <= 0 || byteCount % FRAME != 0 || frame < first || frame < last - 5L * rate
                || frame + byteCount / FRAME > last) return null;
        int offset = (int) (frame % capacity) * FRAME;
        reader.clear();
        reader.position(offset);
        reader.limit(offset + Math.min(byteCount, reader.remaining()));
        return reader;
    }
}
