package io.configd.client.edge;

import io.configd.client.ConfigdException;
import io.configd.client.HostileServerLimits;
import io.configd.client.ServerAddress;
import io.configd.client.edge.session.EdgeConnection;
import io.configd.client.edge.session.EdgeFrameReader;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.EdgeFrameCodec;

import java.io.DataInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Real {@link EdgeConnection}s whose server side is the test itself, for driving a {@link Subscription} or a
 * trusted-edge {@code WatchSession} deterministically: what the driver writes (SUBSCRIBE, WATCH_CREATE, acks) goes
 * over a loopback socket and is read back here, while the test hands the driver its inbound frames on the test
 * thread. A connection's terminal ({@code fail}) is routed to {@code onTerminal} on the calling thread, the same
 * route the session's terminal interceptor takes, so a test can play the session's reconnect decision itself.
 */
final class Loopback implements AutoCloseable {

    /** Long enough that neither the read-idle nor the write deadline fires during a test. */
    static final HostileServerLimits LIMITS = new HostileServerLimits(EdgeFrameCodec.MAX_EDGE_FRAME_SIZE,
            2_000, 2_000, 600_000, 512L * 1024 * 1024, 65_536);

    private final ServerSocket listener;
    private final List<Link> links = new ArrayList<>();

    Loopback() throws IOException {
        listener = new ServerSocket(0, 64, InetAddress.getLoopbackAddress());
    }

    /** One connection: the driver's end, and what it has written so far. */
    static final class Link {
        final EdgeConnection conn;
        final Socket serverSide;
        final LinkedBlockingQueue<EdgeFrame> fromClient = new LinkedBlockingQueue<>();
        volatile ConfigdException ended;

        Link(EdgeConnection conn, Socket serverSide) {
            this.conn = conn;
            this.serverSide = serverSide;
        }

        /** The next frame of {@code type} the driver wrote, skipping others (acks); fails after 10 s. */
        <T extends EdgeFrame> T next(Class<T> type) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (true) {
                EdgeFrame f = fromClient.poll(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
                if (f == null) {
                    throw new AssertionError("the driver wrote no " + type.getSimpleName() + " within 10 s");
                }
                if (type.isInstance(f)) {
                    return type.cast(f);
                }
            }
        }
    }

    /**
     * Opens a connection whose terminal goes to {@code onTerminal}. {@code onTerminal} runs on the thread that
     * failed the connection (the test thread for every terminal a test provokes).
     */
    Link open(Consumer<ConfigdException> onTerminal) throws IOException {
        Link[] self = new Link[1];
        InboundFrameHandler handler = new InboundFrameHandler() {
            @Override
            public void onTerminal(ConfigdException terminal) {
                self[0].ended = terminal;
                onTerminal.accept(terminal);
            }
        };
        EdgeConnection conn = new EdgeConnection(new ServerAddress("127.0.0.1", listener.getLocalPort()), null,
                LIMITS, handler, "loopback-reader");
        conn.connect();
        Socket server = listener.accept();
        Link link = new Link(conn, server);
        self[0] = link;
        synchronized (links) {
            links.add(link);
        }
        Thread.ofVirtual().start(() -> {
            try (DataInputStream in = new DataInputStream(server.getInputStream())) {
                EdgeFrame f;
                while ((f = EdgeFrameReader.readFrame(in, null, EdgeFrameCodec.MAX_EDGE_FRAME_SIZE)) != null) {
                    link.fromClient.add(f);
                }
            } catch (IOException | RuntimeException closed) {
                // the test closed this connection
            }
        });
        return link;
    }

    @Override
    public void close() throws IOException {
        synchronized (links) {
            for (Link l : links) {
                l.conn.close();
                l.serverSide.close();
            }
        }
        listener.close();
    }
}
