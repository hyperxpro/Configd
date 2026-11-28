package io.configd.common.kms;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A loopback HTTP/1.1 endpoint that misbehaves on purpose, so a KMS provider's network failure modes can
 * be proven bounded and secret-free without a real backend. It is a raw socket server rather than
 * {@code com.sun.net.httpserver} because the interesting behaviours (a body that never finishes, an
 * invalid status line) are exactly the ones a well-behaved HTTP server library refuses to produce.
 *
 * <p>Every accepted connection is counted, so a test can also prove a code path performed <b>no</b>
 * network I/O at all.
 */
public final class HostileHttpEndpoint implements AutoCloseable {

    public enum Behavior {
        /** Accepts the connection and reads the request, but never writes a byte back. */
        SILENT,
        /**
         * Sends a {@code 200} status line and headers promptly, then drips the body one byte every
         * {@value #DRIP_INTERVAL_MS} ms. The declared length is small enough to pass any sane body cap, so
         * only an overall deadline (not a header timeout, not a size limit) can end the call.
         */
        DRIP_BODY,
        /** Answers {@code 500} with a {@code text/plain} body that echoes the request body, then the raw request. */
        ECHO_TEXT_ERROR,
        /** Answers {@code 400} with a JSON {@code {"errors":[...]}} body whose one message echoes the request. */
        ECHO_JSON_ERROR,
        /** Writes the raw request body back as the status line, so the client's protocol error quotes it. */
        ECHO_AS_STATUS_LINE
    }

    static final long DRIP_INTERVAL_MS = 100;
    private static final int DRIP_DECLARED_LENGTH = 4096;
    private static final int MAX_REQUEST_BYTES = 256 * 1024;

    private final Behavior behavior;
    private final ServerSocket server;
    private final AtomicInteger connections = new AtomicInteger();
    private final List<Socket> sockets = new CopyOnWriteArrayList<>();
    private volatile boolean closed;

    public HostileHttpEndpoint(Behavior behavior) throws IOException {
        this.behavior = behavior;
        this.server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        Thread.ofVirtual().name("hostile-http-accept").start(this::acceptLoop);
    }

    public URI uri() {
        return URI.create("http://127.0.0.1:" + server.getLocalPort());
    }

    /** The number of TCP connections accepted so far. */
    public int connections() {
        return connections.get();
    }

    private void acceptLoop() {
        while (!closed) {
            Socket s;
            try {
                s = server.accept();
            } catch (IOException e) {
                return; // closed
            }
            connections.incrementAndGet();
            sockets.add(s);
            Thread.ofVirtual().name("hostile-http-conn").start(() -> serve(s));
        }
    }

    private void serve(Socket s) {
        try (s) {
            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();
            byte[] request = readRequest(in);
            switch (behavior) {
                case SILENT -> {
                    while (!closed && in.read() != -1) {
                        // swallow anything the client sends; never answer
                    }
                }
                case DRIP_BODY -> {
                    out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: "
                            + DRIP_DECLARED_LENGTH + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    for (int i = 0; i < DRIP_DECLARED_LENGTH - 1 && !closed; i++) {
                        out.write(' ');
                        out.flush();
                        Thread.sleep(DRIP_INTERVAL_MS);
                    }
                }
                case ECHO_TEXT_ERROR -> {
                    // Body first: a client that quotes only a prefix of the error body must still be caught.
                    ByteArrayOutputStream echo = new ByteArrayOutputStream();
                    echo.write(bodyOf(request));
                    echo.write('\n');
                    echo.write(request);
                    respond(out, "500 Internal Server Error", "text/plain", echo.toByteArray());
                }
                case ECHO_JSON_ERROR -> {
                    String echoed = jsonEscape(new String(request, StandardCharsets.UTF_8));
                    respond(out, "400 Bad Request", "application/json",
                            ("{\"errors\":[\"" + echoed + "\"]}").getBytes(StandardCharsets.UTF_8));
                }
                case ECHO_AS_STATUS_LINE -> {
                    byte[] body = bodyOf(request);
                    out.write(body.length > 0 ? body : request);
                    out.write("\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                }
            }
        } catch (IOException | InterruptedException e) {
            // the client went away (deadline hit, or close()): exactly what these behaviours provoke
        }
    }

    private static void respond(OutputStream out, String status, String contentType, byte[] body)
            throws IOException {
        out.write(("HTTP/1.1 " + status + "\r\nContent-Type: " + contentType + "\r\nContent-Length: "
                + body.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }

    /** Reads one request: the header block, then {@code Content-Length} body bytes if declared. */
    private static byte[] readRequest(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int matched = 0;
        while (matched < 4 && buf.size() < MAX_REQUEST_BYTES) {
            int b = in.read();
            if (b == -1) {
                return buf.toByteArray();
            }
            buf.write(b);
            matched = (b == (matched % 2 == 0 ? '\r' : '\n')) ? matched + 1 : (b == '\r' ? 1 : 0);
        }
        int contentLength = 0;
        for (String line : buf.toString(StandardCharsets.ISO_8859_1).split("\r\n")) {
            if (line.toLowerCase(Locale.ROOT).startsWith("content-length:")) {
                contentLength = Integer.parseInt(line.substring("content-length:".length()).trim());
            }
        }
        buf.write(in.readNBytes(Math.min(contentLength, MAX_REQUEST_BYTES)));
        return buf.toByteArray();
    }

    private static byte[] bodyOf(byte[] request) {
        String s = new String(request, StandardCharsets.ISO_8859_1);
        int split = s.indexOf("\r\n\r\n");
        return split < 0 ? new byte[0] : s.substring(split + 4).getBytes(StandardCharsets.ISO_8859_1);
    }

    private static String jsonEscape(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 16);
        for (char c : s.toCharArray()) {
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\r' -> sb.append("\\r");
                case '\n' -> sb.append("\\n");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.toString();
    }

    @Override
    public void close() throws IOException {
        closed = true;
        server.close();
        for (Socket s : sockets) {
            try {
                s.close();
            } catch (IOException ignored) {
                // best-effort teardown
            }
        }
    }
}
