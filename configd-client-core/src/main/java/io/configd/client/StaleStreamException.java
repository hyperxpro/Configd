package io.configd.client;

/**
 * A full_chain_verify watch went longer than its maximum staleness without a verified signed progress statement
 * that it had caught up with (RFC 02 W8-4c). The stream may be withheld, frozen, or replayed from a recording: the
 * driver cannot tell which, so the watch fails closed instead of presenting possibly-stale state as current.
 * Terminal: the reconnect policy does not retry it.
 */
public final class StaleStreamException extends ConfigdException {

    public StaleStreamException(String message) {
        super(message);
    }
}
