package io.configd.common.kms;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;

/**
 * A loopback endpoint whose TCP connect never completes, for proving a connect-phase timeout is bounded
 * without depending on an unroutable address (whose behaviour varies by network sandbox).
 *
 * <p>The listening socket never calls {@code accept()}, and its accept queue is saturated with filler
 * connections up front. Linux then silently drops further SYNs, so the next client's connect hangs in
 * {@code SYN_SENT} until the client's own deadline fires. Where a kernel instead completes the handshake,
 * the endpoint degrades to "connected but never answered", which is still a call only a deadline can end;
 * {@link #saturated()} reports which of the two a test actually exercised.
 */
public final class ConnectBlackHole implements AutoCloseable {

    private static final int MAX_FILLERS = 16;
    private static final int FILLER_CONNECT_MS = 250;

    private final ServerSocket server;
    private final List<Socket> fillers = new ArrayList<>();
    private final boolean saturated;

    public ConnectBlackHole() throws IOException {
        this.server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        InetSocketAddress addr = new InetSocketAddress(InetAddress.getLoopbackAddress(), server.getLocalPort());
        boolean full = false;
        for (int i = 0; i < MAX_FILLERS && !full; i++) {
            Socket s = new Socket();
            try {
                s.connect(addr, FILLER_CONNECT_MS);
                fillers.add(s);
            } catch (SocketTimeoutException e) {
                s.close();
                full = true;
            }
        }
        this.saturated = full;
    }

    public URI uri() {
        return URI.create("http://127.0.0.1:" + server.getLocalPort());
    }

    /** True when the accept queue is full, i.e. a new connect genuinely cannot complete. */
    public boolean saturated() {
        return saturated;
    }

    @Override
    public void close() throws IOException {
        for (Socket s : fillers) {
            s.close();
        }
        server.close();
    }
}
