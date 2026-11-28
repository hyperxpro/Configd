package io.configd.kms.azure;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;

/**
 * Terminates TLS on loopback and relays the plaintext to an http:// upstream, so the shared plain-HTTP hostile
 * fixtures ({@code HostileHttpEndpoint}, {@code ConnectBlackHole}) can stand in for a Key Vault the SDK will only
 * speak https to.
 *
 * <p>The upstream connect happens before the TLS handshake is answered, so an upstream whose TCP connect never
 * completes leaves the client stuck in its connect phase (TCP connect plus handshake), and an upstream that refuses
 * makes the relay drop the client. The relay opens no upstream connection until a client connects to it, so a
 * fixture's connection counter still proves "no network I/O".
 */
final class TlsRelay implements AutoCloseable {

    private final ServerSocket server;
    private final InetSocketAddress upstream;
    private final SSLContext tls;
    private final List<Socket> sockets = new CopyOnWriteArrayList<>();
    private volatile boolean closed;

    TlsRelay(URI upstream) throws IOException {
        this(upstream, TestTls.get().server);
    }

    TlsRelay(URI upstream, SSLContext tls) throws IOException {
        this.upstream = new InetSocketAddress(upstream.getHost(), upstream.getPort());
        this.tls = tls;
        this.server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        Thread.ofVirtual().name("tls-relay-accept").start(this::acceptLoop);
    }

    /** {@code https://127.0.0.1:<port>}. */
    URI uri() {
        return URI.create("https://127.0.0.1:" + server.getLocalPort());
    }

    private void acceptLoop() {
        while (!closed) {
            Socket client;
            try {
                client = server.accept();
            } catch (IOException e) {
                return;
            }
            sockets.add(client);
            Thread.ofVirtual().name("tls-relay-conn").start(() -> relay(client));
        }
    }

    private void relay(Socket client) {
        Socket up = new Socket();
        sockets.add(up);
        try (client; up) {
            up.connect(upstream);
            SSLSocket secure = (SSLSocket) tls.getSocketFactory().createSocket(client, null, client.getPort(), true);
            sockets.add(secure);
            secure.setUseClientMode(false);
            secure.startHandshake();
            Thread pump = Thread.ofVirtual().start(() -> copy(secure, up));
            copy(up, secure);
            pump.join();
        } catch (IOException | InterruptedException e) {
            // either side went away: exactly what the hostile behaviours provoke
        }
    }

    private static void copy(Socket from, Socket to) {
        try {
            InputStream in = from.getInputStream();
            OutputStream out = to.getOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
                out.flush();
            }
            to.shutdownOutput();
        } catch (IOException | UnsupportedOperationException e) {
            try {
                to.close();
            } catch (IOException ignored) {
                // best effort
            }
        }
    }

    @Override
    public void close() throws IOException {
        closed = true;
        server.close();
        for (Socket s : sockets) {
            try {
                s.close();
            } catch (IOException ignored) {
                // best effort
            }
        }
    }
}
