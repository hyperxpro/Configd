package io.configd.edge.node;

import io.configd.common.NodeId;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.edge.EdgeClientCore;
import io.configd.server.ConfigdServer;
import io.configd.server.ServerConfig;
import io.configd.store.SigningKeyStore;
import io.configd.store.VerifyKeyExporter;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * A healthy edge stays connected through a sustained write storm (RFC 06 F6-8). The server sends {@code HEARTBEAT}
 * only on a session that has sent nothing else for {@code heartbeatMs}, so while commits stream as {@code NOTIFY}
 * frames no {@code HEARTBEAT} arrives at all. Every frame proves the server alive; an edge that timed
 * {@code HEARTBEAT} frames alone declared its server dead once the storm outlasted the silence window, reconnected,
 * and resumed {@code TAIL}.
 *
 * <p>Non-vacuity: the edge sees a {@code HEARTBEAT} before the storm (a quiet store heartbeats), and the test runs the
 * storm until the edge has gone longer than the silence window without one.
 */
@Timeout(180)
class EdgeLivenessUnderWriteStormProcessTest {

    private static final Pattern COMMITTED_SEQ = Pattern.compile("seq=(\\d+)");
    private static final Duration WRITE_DEADLINE = Duration.ofSeconds(30);
    private static final Duration DEADLINE = Duration.ofSeconds(90);
    private static final long SILENCE_WINDOW_MS =
            EdgeNodeConfig.DEFAULT_HEARTBEAT_SILENCE_FACTOR * EdgeClientCore.DEFAULT_HEARTBEAT_MS;

    @TempDir
    Path tempDir;

    private ConfigdServer server;
    private EdgeNodeMain edge;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @AfterEach
    void tearDown() {
        if (edge != null) {
            edge.shutdown();
        }
        if (server != null) {
            server.shutdown();
        }
    }

    @Test
    void aWriteStormWithNoHeartbeatFramesDoesNotReconnectAHealthyEdge() throws Exception {
        server = startServer();
        String serverBase = "http://127.0.0.1:" + server.apiPort();
        for (int i = 0; i < 10; i++) {
            putCommitted(serverBase, "svc/seed" + i, "s" + i);
        }
        edge = startEdge();
        await("the edge hydrated and saw a HEARTBEAT on the quiet stream",
                () -> edge.core().snapshotsApplied() == 1 && edge.core().heartbeatsObserved() > 0);

        AtomicLong lastSeq = new AtomicLong();
        AtomicReference<Throwable> stormFailure = new AtomicReference<>();
        Storm storm = new Storm(serverBase, lastSeq, stormFailure);
        long longestHeartbeatFreeMs = 0;
        int heartbeats = edge.core().heartbeatsObserved();
        long lastHeartbeatAt = System.nanoTime();
        long deadline = lastHeartbeatAt + DEADLINE.toNanos();
        while (longestHeartbeatFreeMs <= 2 * SILENCE_WINDOW_MS) {
            assertTrue(System.nanoTime() < deadline, "the storm never kept the stream free of HEARTBEAT for "
                    + 2 * SILENCE_WINDOW_MS + " ms (longest " + longestHeartbeatFreeMs + " ms)");
            assertTrue(stormFailure.get() == null, () -> "storm failed: " + stormFailure.get());
            Thread.sleep(5);
            int now = edge.core().heartbeatsObserved();
            if (now != heartbeats) {
                heartbeats = now;
                lastHeartbeatAt = System.nanoTime();
            } else {
                longestHeartbeatFreeMs = Math.max(longestHeartbeatFreeMs,
                        (System.nanoTime() - lastHeartbeatAt) / 1_000_000L);
            }
        }
        storm.stopAndJoin();
        long fence = putCommitted(serverBase, "svc/fence", "fence");
        await("the edge converged on the fence", () -> edge.core().currentVersion() == fence);

        assertEquals(0L, edge.metricsRegistry().counter("edge.reconnects").get(),
                "a stream of NOTIFY frames is a live server: no reconnect (longest HEARTBEAT-free stretch "
                        + longestHeartbeatFreeMs + " ms against a " + SILENCE_WINDOW_MS + " ms window)");
        assertEquals(EdgeFrame.Mode.SNAPSHOT_FIRST, edge.core().mode(), "still the hydration session");
        assertEquals(1, edge.core().snapshotsApplied());
        assertEquals(0, edge.core().gapsDetected());
        assertTrue(lastSeq.get() > 10, "the storm committed");
    }

    private final class Storm {
        private volatile boolean stop;
        private final Thread thread;

        Storm(String serverBase, AtomicLong lastSeq, AtomicReference<Throwable> failure) {
            thread = Thread.ofVirtual().name("liveness-write-storm").start(() -> {
                try {
                    for (int i = 0; !stop; i++) {
                        lastSeq.set(putCommitted(serverBase, "svc/k" + (i % 8), "w-" + i));
                    }
                } catch (Throwable t) {
                    failure.compareAndSet(null, t);
                }
            });
        }

        void stopAndJoin() throws InterruptedException {
            stop = true;
            thread.join(30_000);
            assertTrue(!thread.isAlive(), "the storm stops");
        }
    }

    private ConfigdServer startServer() throws Exception {
        Path signingKey = tempDir.resolve("signing-key.bin");
        SigningKeyStore.loadOrCreate(signingKey);
        return ConfigdServer.start(new ServerConfig(
                NodeId.of(0), tempDir.resolve("server-data"), Set.of(), "127.0.0.1",
                0, 0, null, null, null, null,
                Map.of(), signingKey, Set.of("secure/"), 0));
    }

    private EdgeNodeMain startEdge() throws Exception {
        Path verifyKey = tempDir.resolve("verify-key.der");
        VerifyKeyExporter.export(tempDir.resolve("signing-key.bin"), verifyKey);
        return EdgeNodeMain.start(new EdgeNodeConfig("edge-liveness",
                List.of(InetSocketAddress.createUnresolved("127.0.0.1", server.fanOutServer().localPort())), 0,
                tempDir.resolve("edge-data"), verifyKey, List.of(), null, null, null, 50L,
                EdgeNodeConfig.DEFAULT_HEARTBEAT_SILENCE_FACTOR, EdgeNodeConfig.DEFAULT_POISON_MAX_RETRIES));
    }

    private void await(String what, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + DEADLINE.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(5);
        }
        fail("not reached within " + DEADLINE + ": " + what);
    }

    private long putCommitted(String base, String key, String body) {
        long deadline = System.nanoTime() + WRITE_DEADLINE.toNanos();
        Exception last = null;
        while (System.nanoTime() < deadline) {
            try {
                HttpResponse<String> resp = http.send(HttpRequest.newBuilder()
                                .uri(URI.create(base + "/v1/config/" + key)).timeout(WRITE_DEADLINE)
                                .PUT(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build(),
                        HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() == 200) {
                    Matcher m = COMMITTED_SEQ.matcher(resp.body());
                    if (m.find()) {
                        return Long.parseLong(m.group(1));
                    }
                }
            } catch (IOException e) {
                last = e;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted writing '" + key + "'", e);
            }
        }
        throw new IllegalStateException("write '" + key + "' not committed in time", last);
    }
}
