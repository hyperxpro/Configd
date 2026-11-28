package io.configd.distribution.fanout;

import io.configd.distribution.wire.EdgeFrame;

/**
 * What a serving node from before W8-4b does with a WATCH_CREATE: the real {@link WatchTargetValidator} with the
 * known-flags mask every such server shipped ({@link WatchTargetValidator#V1_KNOWN_FLAGS_MASK}, bit0..bit2), so a
 * conformance case exercises the actual reject logic rather than a canned reply.
 */
public final class PreW84bServer {

    private PreW84bServer() {
    }

    /** The {@code BAD_SUBSCRIBE} diagnostic an old server answers with, or {@code null} if it would serve it. */
    public static String reject(EdgeFrame.WatchCreate create) {
        return WatchTargetValidator.validate(create.scope(), create.targetKind(), create.path(), create.flags(),
                WatchTargetValidator.V1_KNOWN_FLAGS_MASK);
    }
}
