package io.github.sandy5544.music;

import android.media.MediaDataSource;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.net.ssl.HttpsURLConnection;

/** Read-only HTTPS source for Android's extractor. Never hand a redirect to the media service. */
final class LibraryFile extends MediaDataSource {
    private static final Pattern RANGE = Pattern.compile("bytes (\\d+)-(\\d+)/(\\d+)");
    private final URI uri;
    private final Thread owner = Thread.currentThread();
    private HttpsURLConnection connection;
    private InputStream in;
    private long length = -1;
    private long cursor;
    private boolean closed;

    LibraryFile(URI uri) { this.uri = uri; }

    private void disconnect() {
        if (in != null) {
            try { in.close(); } catch (IOException ignored) {}
            in = null;
        }
        if (connection != null) {
            connection.disconnect();
            connection = null;
        }
    }

    private void seek(long position) throws IOException {
        disconnect();
        connection = LibraryClient.open(uri);
        connection.setRequestProperty("Range", "bytes=" + position + "-");
        if (connection.getResponseCode() != 206) throw new IOException("Byte ranges required");
        String value = connection.getHeaderField("Content-Range");
        Matcher match = RANGE.matcher(value == null ? "" : value);
        if (!match.matches()) throw new IOException("Invalid range");
        try {
            long total = Long.parseLong(match.group(3));
            if (Long.parseLong(match.group(1)) != position || Long.parseLong(match.group(2)) != total - 1
                    || total <= position || (length >= 0 && total != length)) {
                throw new IOException("Range mismatch");
            }
            length = total;
        } catch (NumberFormatException e) {
            throw new IOException("Invalid length");
        }
        in = connection.getInputStream();
        cursor = position;
    }

    @Override public synchronized int readAt(long position, byte[] buffer, int offset, int size)
            throws IOException {
        if (closed || owner.isInterrupted() || position < 0) throw new IOException("Source closed");
        if (size == 0) return 0;
        if (length >= 0 && position >= length) return -1;
        if (in == null || position != cursor) seek(position);
        int n = in.read(buffer, offset, (int) Math.min(size, length - position));
        if (n <= 0) throw new IOException("Short audio read");
        cursor += n;
        return n;
    }

    @Override public synchronized long getSize() throws IOException {
        if (closed || owner.isInterrupted()) throw new IOException("Source closed");
        if (length < 0) seek(0);
        return length;
    }

    @Override public synchronized void close() {
        closed = true;
        disconnect();
    }
}
