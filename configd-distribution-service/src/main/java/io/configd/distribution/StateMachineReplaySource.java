package io.configd.distribution;

import io.configd.store.ConfigStateMachine;

import java.util.Objects;
import java.util.function.Supplier;

/**
 * A {@link ReplaySource} over the state machine's {@link ConfigStateMachine.SignedSnapshot}: the same
 * snapshot-equivalent state as {@link SnapshotReplaySource}, plus the exact signing epoch of the delta that
 * produced it, read as one consistent pair. The edge fan-out uses it so a full_chain_verify base attestation
 * (RFC 02 W8-4b) reports the true epoch rather than 0 when the fan-out buffer no longer holds that delta.
 */
public final class StateMachineReplaySource implements ReplaySource {

    private final Supplier<ConfigStateMachine.SignedSnapshot> source;

    public StateMachineReplaySource(Supplier<ConfigStateMachine.SignedSnapshot> source) {
        this.source = Objects.requireNonNull(source, "source must not be null");
    }

    @Override
    public Replay replayFromSnapshot() {
        ConfigStateMachine.SignedSnapshot s = Objects.requireNonNull(source.get(), "source returned null");
        return new Replay(s.snapshot(), s.snapshot().version(), s.signingEpoch());
    }
}
