package io.configd.client;

import io.configd.distribution.wire.ErrorCode;

import java.util.OptionalLong;

/**
 * Resume token's topologyEpoch no longer matches server's current epoch: cursor's topology generation is
 * superseded. Reaction: drop cursor entirely and fully re-hydrate from scratch (not just resume from earlier S,
 * which is {@link GapUnrecoverableException}), at the server's current epoch when the refusal names it.
 */
public final class StaleTopologyException extends ConfigdException {

    private final long serverTopologyEpoch;

    public StaleTopologyException(String message, ErrorCode edgeCode, String sanitizedServerMessage) {
        this(message, edgeCode, sanitizedServerMessage, 0L);
    }

    /** {@code serverTopologyEpoch} is the epoch the refusal named, or {@code 0} when it named none. */
    public StaleTopologyException(String message, ErrorCode edgeCode, String sanitizedServerMessage,
                                  long serverTopologyEpoch) {
        super(message, null, edgeCode, sanitizedServerMessage);
        this.serverTopologyEpoch = serverTopologyEpoch;
    }

    /**
     * The serving node's current topology epoch, as its unsigned {@code WATCH_CANCELED} stated it (RFC 02 W5-9), or
     * empty when it stated none. A hint for the epoch to re-hydrate at, not proof of it.
     */
    public OptionalLong serverTopologyEpoch() {
        return serverTopologyEpoch > 0 ? OptionalLong.of(serverTopologyEpoch) : OptionalLong.empty();
    }
}
