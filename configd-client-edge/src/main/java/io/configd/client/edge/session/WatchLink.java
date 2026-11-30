package io.configd.client.edge.session;

import io.configd.client.ConfigdException;
import io.configd.distribution.wire.EdgeFrame;

import java.io.IOException;
import java.util.concurrent.CompletableFuture;

/** The part of one connection a full_chain_verify watch drives ({@link EdgeConnection} in production). */
interface WatchLink {

    void send(EdgeFrame frame, byte version) throws IOException;

    /** Tears the connection down; its terminal reaches the handler exactly once (a no-op after the first). */
    void fail(ConfigdException error);

    /** As {@link #fail}, for a serving node behind what the client already holds (see {@link EdgeConnection}). */
    default void failLagging(ConfigdException error) {
        fail(error);
    }

    void armIdleDeadline();

    void pinVersion(byte version);

    void wakeReader();

    CompletableFuture<Void> closedFuture();
}
