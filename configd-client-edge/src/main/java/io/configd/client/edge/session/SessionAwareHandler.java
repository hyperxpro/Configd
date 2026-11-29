package io.configd.client.edge.session;

import io.configd.client.ConfigdException;
import io.configd.client.edge.InboundFrameHandler;
import io.configd.distribution.wire.EdgeFrame;

/**
 * An {@link InboundFrameHandler} that also needs to know which connection each callback came from and where the
 * {@link EdgeSession} is in its connect / backoff cycle. {@link EdgeSession} calls these instead of the untagged
 * callbacks when its handler implements this interface.
 */
interface SessionAwareHandler extends InboundFrameHandler {

    /** {@code conn}'s reader is about to start; it is not authenticated yet. */
    void onReaderStarting(EdgeConnection conn);

    void onFrame(EdgeConnection source, EdgeFrame frame);

    void onPerWatch(EdgeConnection source, ConfigdException watchError);

    void onCancelAck(EdgeConnection source);

    void onTerminal(EdgeConnection source, ConfigdException terminal);

    /** A reconnect is scheduled after the backoff delay. */
    void onBackoffStarted();

    /** The backoff elapsed; a reconnect attempt starts now. */
    void onBackoffExpired();

    /** The session closed: no further callback will come; returns once in-flight work has settled (bounded). */
    void onSessionClosed();
}
