package io.configd.client.edge.session;

import io.configd.client.HostileServerLimits;
import io.configd.client.ServerAddress;
import io.configd.client.UnavailableException;
import io.configd.client.edge.InboundFrameHandler;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.EdgeFrameCodec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/** A peer that stops reading must not hold a write, or the writes queued behind it, forever. */
@Timeout(60)
class EdgeConnectionWriteDeadlineTest {

    @Test
    void aWriteBlockedPastTheReadIdleDeadlineFailsTheConnection() throws Exception {
        HostileServerLimits d = HostileServerLimits.defaults();
        int deadlineMs = 400;
        HostileServerLimits limits = new HostileServerLimits(d.maxFrameBytes(), d.connectTimeoutMs(),
                d.handshakeTimeoutMs(), deadlineMs, d.maxSnapshotTotalBytes(), d.maxSnapshotChunks());
        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            CompletableFuture<Socket> accepted = new CompletableFuture<>();
            Thread.ofVirtual().start(() -> {
                try {
                    accepted.complete(listener.accept()); // ... and never read from it
                } catch (IOException e) {
                    accepted.completeExceptionally(e);
                }
            });
            EdgeConnection conn = new EdgeConnection(new ServerAddress("127.0.0.1", listener.getLocalPort()), null,
                    limits, new InboundFrameHandler() {
                    }, "write-deadline-test");
            conn.connect();
            try (Socket peer = accepted.get(5, TimeUnit.SECONDS)) {
                CompletableFuture<Long> writerStopped = new CompletableFuture<>();
                Thread.ofVirtual().start(() -> {
                    EdgeFrame.CursorAck ack = new EdgeFrame.CursorAck(1L);
                    try {
                        while (true) {
                            conn.send(ack, EdgeFrameCodec.EDGE_WIRE_VERSION_V2); // fills both socket buffers
                        }
                    } catch (IOException stopped) {
                        writerStopped.complete(System.nanoTime());
                    }
                });
                Throwable why;
                try {
                    conn.closedFuture().get(20, TimeUnit.SECONDS);
                    fail("the connection closed normally");
                    return;
                } catch (ExecutionException e) {
                    why = e.getCause();
                } catch (java.util.concurrent.TimeoutException e) {
                    fail("a write blocked on a peer that stopped reading never failed the connection");
                    return;
                }
                assertInstanceOf(UnavailableException.class, why);
                assertTrue(why.getMessage().contains("not reading"), why.getMessage());
                writerStopped.get(10, TimeUnit.SECONDS); // the blocked writer is released too
                assertTrue(peer.isConnected());
            } finally {
                conn.close();
            }
        }
    }
}
