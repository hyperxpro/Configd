package io.configd.client;

import io.configd.distribution.wire.EdgeFrameCodec;

/**
 * Inbound bounds enforced on server frames: mirror of server's hostile-client hardening. Codec enforces
 * per-frame bounds; this adds policy bounds (deadlines, snapshot caps). All configurable; defaults are safe.
 * connectTimeoutMs bounds the server's name lookup and the TCP connect together.
 * handshakeTimeoutMs bounds the whole TLS handshake, not each read of it: a server that sends its handshake a byte at a
 * time is given up when it has run out, as one that sends nothing is.
 * readIdleDeadlineMs is NOT armed before first business frame (fan-out subscriber idle by design until subscribe).
 * maxSnapshotTotalBytes caps one snapshot transfer, and all of one connection's concurrent transfers together; capped
 * further at 64 MiB, it also bounds the bytes of events a watch or subscription holds for an application that has
 * not taken them, past which the client stops reading so the server's slow-consumer ladder acts (RFC 02 W5-10).
 */
public record HostileServerLimits(
        int maxFrameBytes,
        int connectTimeoutMs,
        int handshakeTimeoutMs,
        int readIdleDeadlineMs,
        long maxSnapshotTotalBytes,
        int maxSnapshotChunks) {

    public HostileServerLimits {
        if (maxFrameBytes < EdgeFrameCodec.HEADER_SIZE + EdgeFrameCodec.TRAILER_SIZE
                || maxFrameBytes > EdgeFrameCodec.MAX_EDGE_FRAME_SIZE) {
            throw new IllegalArgumentException("maxFrameBytes must be in ["
                    + (EdgeFrameCodec.HEADER_SIZE + EdgeFrameCodec.TRAILER_SIZE) + ", "
                    + EdgeFrameCodec.MAX_EDGE_FRAME_SIZE + "]: " + maxFrameBytes);
        }
        requirePositive("connectTimeoutMs", connectTimeoutMs);
        requirePositive("handshakeTimeoutMs", handshakeTimeoutMs);
        requirePositive("readIdleDeadlineMs", readIdleDeadlineMs);
        if (maxSnapshotTotalBytes <= 0) {
            throw new IllegalArgumentException("maxSnapshotTotalBytes must be positive: " + maxSnapshotTotalBytes);
        }
        if (maxSnapshotChunks <= 0) {
            throw new IllegalArgumentException("maxSnapshotChunks must be positive: " + maxSnapshotChunks);
        }
    }

    public static HostileServerLimits defaults() {
        return new HostileServerLimits(
                EdgeFrameCodec.MAX_EDGE_FRAME_SIZE,
                2_000,
                2_000,
                2_000,
                512L * 1024 * 1024,
                65_536);
    }

    private static void requirePositive(String field, int value) {
        if (value <= 0) {
            throw new IllegalArgumentException(field + " must be positive: " + value);
        }
    }
}
