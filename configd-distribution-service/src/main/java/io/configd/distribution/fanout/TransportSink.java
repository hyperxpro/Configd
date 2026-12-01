package io.configd.distribution.fanout;

import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.ErrorCode;

public interface TransportSink {

    boolean offer(EdgeFrame frame);

    void close(ErrorCode code, String message);

    /**
     * How many bytes this transport has written to the client so far, counted as the socket takes them rather than
     * a frame at a time. Only changes in the value matter: the driver reads a change as the client reading
     * ({@code FanOutConnectionDriver}'s stall rule), so a bounded queue whose large frames leave it only once fully
     * written does not make a slow but steady reader look stalled. Any thread may call it.
     *
     * <p>The default is a constant, for a sink that cannot see its writes: only a frame it accepts then counts as
     * the client reading.
     */
    default long bytesWritten() {
        return 0L;
    }
}
