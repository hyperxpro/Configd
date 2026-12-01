package io.configd.server.fanout;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.TimeUnit;

/** A client reading steadily: hands out at most 16 KiB per read and sleeps to hold its average to {@code rate} B/s. */
final class PacedInputStream extends FilterInputStream {

    private final long rate;
    private final long start = System.nanoTime();
    private long total;

    PacedInputStream(InputStream in, long rate) {
        super(in);
        this.rate = rate;
    }

    @Override
    public int read() throws IOException {
        byte[] one = new byte[1];
        int n = read(one, 0, 1);
        return n < 0 ? -1 : one[0] & 0xFF;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
        int n = super.read(b, off, Math.min(len, 16 * 1024));
        if (n > 0) {
            total += n;
            long aheadNanos = total * 1_000_000_000L / rate - (System.nanoTime() - start);
            if (aheadNanos > 0) {
                try {
                    TimeUnit.NANOSECONDS.sleep(aheadNanos);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("interrupted", e);
                }
            }
        }
        return n;
    }

    /** Bytes read so far. */
    long total() {
        return total;
    }
}
