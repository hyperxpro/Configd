package io.configd.distribution.fanout;

import io.configd.common.Clock;
import io.configd.distribution.CommitNotification;
import io.configd.distribution.CommitNotificationSource;
import io.configd.distribution.ReplaySource;
import io.configd.distribution.wire.ChainAttestation;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.EdgeFrameCodec;
import io.configd.distribution.wire.EdgeSnapshotCodec;
import io.configd.distribution.wire.ErrorCode;
import io.configd.distribution.wire.WatchCursor;
import io.configd.store.ConfigSigner;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.logging.Logger;

/**
 * The transport-agnostic brain of one edge subscriber connection - the multi-shard fan-out/fan-in
 * coordinator. It owns one {@link FanOutSessionCore} <b>per shard</b> ({@code Map<gid, core>}) plus
 * the security-relevant logic that is shared by all transports and must NOT be re-implemented per
 * transport:
 * <ul>
 *   <li><b>Inbound routing</b> ({@link #onInboundFrame}): the first frame decides the connection
 *       type. A {@code SUBSCRIBE}-first connection is the legacy fan-out path (SUBSCRIBE-must-come-
 *       first, CURSOR_ACK -> session command, anything else -> protocol-violation teardown) - it
 *       drives the single primary-shard core, entirely unchanged. A {@code WATCH_CREATE}-first
 *       connection is the RFC section 2 watch path (the multiplex/filter/authz veneer): many
 *       {@code WATCH_CREATE}/{@code WATCH_CANCEL} multiplexed by {@code watch_id}, each authorized
 *       before any data frame, each fanned across the N per-shard cores. Frames are decoded by the
 *       transport and handed here already typed.</li>
 *   <li><b>Cert-identity binding</b> ({@link #bindIdentity}): over mTLS the verified client-cert
 *       principal is authoritative and the wire {@code edgeId} is advisory; plaintext uses the wire
 *       {@code edgeId}. The transport supplies only the verified principal. The same
 *       {@code edgeIdentity} is the watch-authorization principal.</li>
 *   <li><b>Admission</b> at SUBSCRIBE: authorize the whole-store feed (whole-store READ via the
 *       optional {@link WatchAuthorizer}; deny -> {@link ErrorCode#NOT_AUTHORIZED} teardown with zero
 *       data frames; a {@code null} authorizer admits it as an auth-off deployment), then the governor
 *       gate (quarantine/unhealthy REFUSE -> teardown with the on-wire {@link ErrorCode#QUARANTINED};
 *       post-cooldown ALLOW_FORCE_SNAPSHOT rebinds the cursor to 0 so {@code decideMode} forces the
 *       re-bootstrap) and the demotion -> QUARANTINED/UNHEALTHY teardown arm
 *       ({@link #onDemotionEvent}).</li>
 *   <li><b>The multi-shard watch veneer</b> (RFC section 2): the connection turns to a watch
 *       connection on the first {@code WATCH_CREATE}, which materializes one {@link FanOutSessionCore}
 *       for <b>every</b> shard in {@code allGids} (each with its own gid-stamped
 *       {@link WatchMultiplexSink} and {@link FilteringReplaySource}). {@code WATCH_CREATE} is
 *       validated against the path grammar, <b>authorized</b> via the optional {@link WatchAuthorizer}
 *       SPI <b>once over the whole logical target before any shard leg streams a byte</b> - a single
 *       indivisible whole-target decision, all N legs served or none, fail-closed when the authorizer
 *       is absent/unauthenticated/throwing - then registered. The
 *       first authorized watch seeds all N cores; each shard's decorator translates that core's
 *       structured output into per-watch {@code WATCH_*} frames tagged with the real gid, and the
 *       coordinator coalesces the two cross-shard frames ({@code WATCH_CREATED} vector,
 *       {@code WATCH_PROGRESS} vector).</li>
 *   <li><b>The session loop</b> ({@link #runSessionLoop}): drain commands -> sweep the cores in
 *       ascending-gid order (one virtual thread; single-writer, no per-shard locks - {@code readSince}
 *       is lock-free) -> the governor feed (ack-progress / queue-pressure edges / {@code <= 1 Hz}
 *       time-driven evaluation while warned) -> the bounded revocation poll -> adaptive idle backoff.
 *       Single-writer: every call into the (non-thread-safe) cores <b>and</b> the (non-thread-safe)
 *       {@link WatchRegistry} happens only on the session-loop thread; the reader posts commands
 *       through a concurrent queue.</li>
 * </ul>
 *
 * <p><b>The shared-fate boundary.</b> The N shard cores share one connection-level
 * {@code CURSOR_ACK} scalar (broadcast to every core) and one {@link SlowConsumerGovernor} fate: a
 * single slow/greedy shard substream can demote its siblings (cross-shard head-of-line blocking). The
 * min-frontier makes the lag visible (the lagging component freezes while {@code server_now}
 * advances); per-shard flow control does not exist yet. The per-shard cores make that
 * later isolation a localized change.
 *
 * <p>The transport provides a {@link TransportSink} (its bounded outbound), the verified edge
 * identity, the {@link SlowConsumerGovernor}, an optional {@link WatchAuthorizer}, and a
 * {@code teardownHook} that performs the transport-specific close. The hook MUST be idempotent - the
 * loop's {@code finally} always requests a teardown, and a QUARANTINED arm may have requested one
 * already.
 */
public final class FanOutConnectionDriver implements WatchMultiplexSink.Coordinator {

    private static final Logger LOG = Logger.getLogger(FanOutConnectionDriver.class.getName());

    private enum ConnType {
        UNDECIDED,
        LEGACY,
        WATCH
    }

    private static final ShardResolver SINGLE_SHARD = target -> new int[]{0};

    /** The snapshot filter of a shard whose drain owner is not served there: its catch-up goes to no watch. */
    private static final java.util.function.Predicate<String> NO_KEY = key -> false;

    private final Map<Integer, CommitNotificationSource> sources;

    private final Map<Integer, ReplaySource> replaySources;

    /** The connection's shard set, ascending (StaticShardMap: {@code [0, N)}). */
    private final int[] allGids;

    private final Set<Integer> knownGids;

    private final int primaryGid;

    private final ShardResolver shardResolver;

    /**
     * The server's current topology epoch ({@code ShardMap.epoch()}, from the authenticated
     * {@code topology-descriptor.dat}; defaults to {@link WatchCursor#INITIAL_TOPOLOGY_EPOCH}). Every
     * inbound resume token (WATCH_CREATE cursor / legacy SUBSCRIBE) is checked against it: a
     * mismatch is {@link ErrorCode#STALE_TOPOLOGY} (the client must re-hydrate), and every outbound
     * cursor (WATCH_PROGRESS / a WATCH_CANCELED oldest) is stamped with it. Static-N never changes it,
     * so the check is currently always satisfied - byte-identical behavior.
     */
    private final long topologyEpoch;

    private final TransportSink transportSink;

    /**
     * The transport as every data frame sees it: the router's control frames refused by the bounded transport
     * ({@link #pendingControl}) go out first, and while one is still refused a data frame is refused too, exactly as if
     * the transport's queue were full. Every core and multiplex sink, and the coalesced and signed progress, offer
     * through it; only {@link #offerControl} offers to {@link #transportSink} directly.
     */
    private final TransportSink dataSink = new TransportSink() {
        @Override
        public boolean offer(EdgeFrame frame) {
            return flushControl() && offerToTransport(frame);
        }

        @Override
        public void close(ErrorCode code, String message) {
            flushControl();
            transportSink.close(code, message);
        }
    };

    /**
     * Session-thread-only: the router's control frames ({@code WATCH_CREATED}, the W8-4d coverage statement, every
     * {@code WATCH_CANCELED}) the transport refused, oldest first. They are never dropped: a {@code WATCH_CREATED} must
     * be the first frame of its watch (W5-5) and a revocation must reach the client (W7-7), and the driver's state has
     * already moved on (the watch is registered, or removed). They are re-offered ahead of any data frame.
     */
    private final java.util.ArrayDeque<EdgeFrame> pendingControl = new java.util.ArrayDeque<>();

    /** Session-thread-only: the control backlog passed {@link #MAX_PENDING_CONTROL_FRAMES} and the teardown was asked. */
    private boolean controlOverflowed;

    private final SlowConsumerGovernor governor;
    private final FanOutConfig config;
    private final FanOutSessionMetrics metrics;
    private final Clock clock;
    private final String edgeIdentity;
    /**
     * The authenticated principal's roles, threaded into every {@link WatchAuthorizer} call so the edge
     * honors role/claim-based grants exactly as the HTTP plane does ({@code AclService.isAllowed(id,
     * roles, ...)}). {@code Set.of()} on the legacy cert-DN / plaintext path (byte-identical: the ACL
     * resolves the DN's config-bound roles internally); the token-auth path populates it from the
     * verified {@code Principal}, so a bearer/basic/OIDC caller's asserted roles gate the edge feed.
     */
    private final Set<String> edgeRoles;
    private final BiConsumer<ErrorCode, String> teardownHook;

    /**
     * The authorization gate (W7), or {@code null} when no principal model is wired. It gates both
     * {@code WATCH_CREATE} (per-target) and the legacy full-store {@code SUBSCRIBE} (whole-store
     * READ). A {@code null} authorizer fails CLOSED for watches (every {@code WATCH_CREATE} rejected
     * {@code NOT_AUTHORIZED}) but admits {@code SUBSCRIBE} (auth-off deployment): the existing
     * constructors pass {@code null}, so the JDK/Netty/sim callers behave as an unauthenticated
     * deployment until the server wiring threads a real authorizer.
     */
    private final WatchAuthorizer authorizer;

    /** The per-connection watch table (session-thread-confined). */
    private final WatchRegistry watchRegistry;

    /**
     * This serving node's signing role for a {@code full_chain_verify} watch's shard-bound deltas, base attestations
     * and signed progress (W8-4a / W8-4b / W8-4c), or {@code null}: such a watch is then refused
     * {@code BAD_SUBSCRIBE}. Set once by the transport before the session thread starts.
     */
    private ServingNodeSigner chainSigner;

    /** The default cadence of W8-4c signed progress, per covered shard, idle or not. */
    public static final long DEFAULT_SIGNED_PROGRESS_INTERVAL_MS = 1_000L;

    private long signedProgressIntervalMs = DEFAULT_SIGNED_PROGRESS_INTERVAL_MS;

    /** Session-thread-only: when the next signed progress round is due. */
    private long nextSignedProgressMillis = Long.MIN_VALUE;

    /**
     * Session-thread-only: the connection's first watch was {@code full_chain_verify}, so the connection is
     * dedicated to it - its signed chain, drain position and snapshot attestation belong to that one watch.
     */
    private boolean fullChainConnection;

    private final Map<Integer, FanOutSessionCore> cores = new LinkedHashMap<>();

    private final Map<Integer, WatchMultiplexSink> sinks = new LinkedHashMap<>();

    private final Map<Integer, FilteringReplaySource> filteringReplaySources = new LinkedHashMap<>();

    /**
     * Max simultaneously-live watches per connection - bounds the live registry against a
     * {@code WATCH_CREATE} flood from one authenticated connection.
     * Package-private so the boundary test drives the enforcement at the real value.
     */
    static final int MAX_LIVE_WATCHES_PER_CONNECTION = 1024;

    /**
     * Max distinct {@code watch_id}s per connection lifetime - bounds the never-shrinking no-reuse
     * budget ({@code everUsed}). A connection that exhausts it must reconnect to reset.
     * Package-private so the boundary test drives the enforcement at the real value.
     */
    static final int MAX_WATCH_IDS_PER_CONNECTION = 16_384;

    /**
     * Max control frames held for a transport that keeps refusing them. A revocation sweep of every live watch plus
     * a create for each fits; past it the client is sending requests and not reading their answers, and the
     * connection is closed {@code SERVER_SHUTDOWN} (a transport-level close: the driver reconnects) rather than
     * holding an unbounded backlog. Package-private so the boundary test drives it at the real value.
     */
    static final int MAX_PENDING_CONTROL_FRAMES = 2 * MAX_LIVE_WATCHES_PER_CONNECTION;

    /**
     * Cadence (ms) for the governor's time-driven HEALTHY->SLOW evaluation while a session's queue
     * is at/above warn - coarse on purpose (the policy windows are tens of seconds; the busy loop
     * pays at most one {@code long} comparison per iteration). Capped below the warn window so a
     * short test window stays promotable.
     */
    private final long governorEvalCadenceMs;
    private final int warnThreshold;

    private final Queue<Runnable> sessionCommands = new ConcurrentLinkedQueue<>();

    /** Reader-thread-only: the connection type decided by the first inbound frame. */
    private ConnType connType = ConnType.UNDECIDED;

    /**
     * Session-thread-only: whether the shared per-shard drains have been started (by the first
     * authorized watch's seed loop). A subsequent authorized watch rides them and is acknowledged
     * immediately instead of re-seeding the cores.
     */
    private boolean coreSubscribed;

    /**
     * Session-thread-only: the {@link WatchAuthorizer#policyVersion() policy version} the connection's
     * live watches were last (re-)authorized at - the bounded-revocation cursor.
     * Initialized at the first watch create; the session loop re-authorizes all live watches whenever
     * the authorizer's version advances past this, then updates it. {@code Long.MIN_VALUE} until the
     * first watch (no watch connection => no re-auth).
     */
    private long lastReauthVersion = Long.MIN_VALUE;

    /**
     * Session-thread-only: the per-shard {@link EdgeFrame.ShardMode}s collected during the first
     * watch's seed loop (each core's {@code SUBSCRIBE_OK} lands here via {@link #onShardCreated}), then
     * drained into the ONE coalesced {@code WATCH_CREATED}. Keyed by gid; cleared before each seed.
     */
    private final Map<Integer, EdgeFrame.ShardMode> pendingShardModes = new LinkedHashMap<>();

    /**
     * The most coalesced {@code WATCH_PROGRESS} frames one sweep offers. Up to {@link #MAX_LIVE_WATCHES_PER_CONNECTION}
     * watches can be due at once, far more than a bounded transport queue holds (the reference transports hold 64
     * frames), so the due watches are served over as many sweeps as it takes, after each sweep's data.
     */
    static final int MAX_PROGRESS_FRAMES_PER_SWEEP = 16;

    /**
     * Session-thread-only: per live watch, aligned with its covered gids, when the driver last told it its position on
     * that shard: its {@code WATCH_CREATED}, a {@code WATCH_EVENT}, a base's {@code WATCH_SNAPSHOT_END} or a bookmark.
     * A watch is owed a bookmark once any of them is {@code heartbeatMs} old ({@link #emitDueBookmarks}).
     */
    private final Map<Long, long[]> toldMillis = new java.util.HashMap<>();

    /** Session-thread-only: the time of the sweep in progress, stamped on what the sinks report sending. */
    private long sweepNowMillis;

    /** Session-thread-only: the watch the last bookmark went to; the rotation resumes at the next id above it. */
    private long progressResumeAfter = Long.MIN_VALUE;

    /**
     * Session-thread-only: an owed base, a held control frame or a bookmark put a frame on the wire since the loop
     * last looked (loop progress).
     */
    private boolean basesProgressed;

    /**
     * Session-thread-only: this sweep already reported a distress demotion to the governor. Every shard core shares
     * the one transport, so one moment of a full queue refuses each of them in the same sweep; the ladder counts
     * distress per connection (W8-6), so that is one event, not one per shard. Reset by {@link #sweep}.
     */
    private boolean distressReportedThisSweep;

    /** As {@link #distressReportedThisSweep}, for GAP demotions (the governor counts them in a window of their own). */
    private boolean gapReportedThisSweep;

    /**
     * Session-thread-only, for {@link #checkStalledReader}: the transport made progress (accepted a frame, or wrote
     * bytes to the client) since the last sweep looked; the sweep time it last did; it refused a frame since then; when
     * a stall was last reported; the transport's {@link TransportSink#bytesWritten} as the last sweep saw it; the sweep
     * time it was first seen refusing since its last progress ({@code Long.MIN_VALUE}: it is not); and how long it
     * last kept refused frames waiting before it progressed.
     */
    private boolean transportProgressed;

    private long lastTransportProgressMillis;

    private boolean transportRefusedSinceProgress;

    private long lastStallReportMillis = Long.MIN_VALUE;

    private long transportBytesWrittenSeen;

    private long transportWaitingSinceMillis = Long.MIN_VALUE;

    private long lastTransportWaitMillis;

    /**
     * The governor identity (cert principal over mTLS; wire edgeId over plaintext). Set by the
     * reader at SUBSCRIBE, read by the session thread - {@code null} until subscribed, and a
     * demotion is impossible before the subscribe command has run.
     */
    private volatile String governorIdentity;

    // Session-thread-only governor-feed state.
    private long lastAckSeen;
    private boolean aboveWarn;
    // MIN_VALUE sentinel compared with `>=` directly, never by subtraction (subtracting from it
    // near Long.MIN_VALUE overflows).
    private long nextGovernorEvalMillis = Long.MIN_VALUE;

    public FanOutConnectionDriver(CommitNotificationSource source, ReplaySource replaySource,
                                  TransportSink sink, FanOutConfig config, FanOutSessionMetrics metrics,
                                  Clock clock, SlowConsumerGovernor governor, String edgeIdentity,
                                  BiConsumer<ErrorCode, String> teardownHook) {
        this(source, replaySource, sink, config, metrics, clock, governor, edgeIdentity, teardownHook, null);
    }

    /**
     * Single-shard constructor: the N=1 form and the shape every existing caller (JDK
     * {@code FanOutServer}, Netty, sim, tests) uses. Delegates to the multi-shard constructor with a
     * one-entry {@code {0 -> source}} map and the {@link #SINGLE_SHARD} resolver, so one core == the
     * single-shard drain and the output is byte-identical.
     *
     * @param authorizer the authorization gate (W7), or {@code null} when no principal model is wired.
     */
    public FanOutConnectionDriver(CommitNotificationSource source, ReplaySource replaySource,
                                  TransportSink sink, FanOutConfig config, FanOutSessionMetrics metrics,
                                  Clock clock, SlowConsumerGovernor governor, String edgeIdentity,
                                  BiConsumer<ErrorCode, String> teardownHook, WatchAuthorizer authorizer) {
        this(Map.of(0, Objects.requireNonNull(source, "source")),
                Map.of(0, Objects.requireNonNull(replaySource, "replaySource")),
                new int[]{0}, SINGLE_SHARD, WatchCursor.INITIAL_TOPOLOGY_EPOCH, sink, config, metrics,
                clock, governor, edgeIdentity, teardownHook, authorizer);
    }

    /**
     * The multi-shard constructor. Builds core {@code allGids[0]} eagerly (legacy byte-identity + the
     * {@link #session()} accessor); the remaining shard cores are built lazily when the connection
     * turns to a watch connection (the first {@code WATCH_CREATE}).
     *
     * @param sources       gid -> that shard's {@link CommitNotificationSource}; MUST contain every gid
     *                      in {@code allGids} (fail-loud otherwise - a boot/wiring invariant)
     * @param replaySources gid -> that shard's {@link ReplaySource}; MUST contain every gid in
     *                      {@code allGids}
     * @param allGids       the connection's shard set, ascending (StaticShardMap: {@code [0, N)})
     * @param shardResolver resolves a watch target to its covered shard set (target-driven coverage)
     * @param topologyEpoch the server's current topology epoch ({@code ShardMap.epoch()}); every resume
     *                      token is checked/stamped against it. Must be non-zero (0 reserved-illegal)
     * @param authorizer    the authorization gate (W7), or {@code null} when no principal model is wired
     */
    public FanOutConnectionDriver(Map<Integer, CommitNotificationSource> sources,
                                  Map<Integer, ReplaySource> replaySources,
                                  int[] allGids, ShardResolver shardResolver, long topologyEpoch,
                                  TransportSink sink, FanOutConfig config, FanOutSessionMetrics metrics,
                                  Clock clock, SlowConsumerGovernor governor, String edgeIdentity,
                                  BiConsumer<ErrorCode, String> teardownHook, WatchAuthorizer authorizer) {
        this(sources, replaySources, allGids, shardResolver, topologyEpoch, sink, config, metrics, clock,
                governor, edgeIdentity, Set.of(), teardownHook, authorizer);
    }

    /**
     * The multi-shard constructor with the authenticated principal's {@code edgeRoles} - threaded into
     * every {@link WatchAuthorizer} call so the edge honors role/claim-based grants exactly as the HTTP
     * plane does. Every other constructor delegates here with {@code Set.of()} (the byte-identical legacy
     * cert-DN / plaintext edge, where the ACL resolves the DN's config-bound roles internally); the live
     * server's token-auth path passes the verified principal's asserted roles.
     */
    public FanOutConnectionDriver(Map<Integer, CommitNotificationSource> sources,
                                  Map<Integer, ReplaySource> replaySources,
                                  int[] allGids, ShardResolver shardResolver, long topologyEpoch,
                                  TransportSink sink, FanOutConfig config, FanOutSessionMetrics metrics,
                                  Clock clock, SlowConsumerGovernor governor, String edgeIdentity,
                                  Set<String> edgeRoles,
                                  BiConsumer<ErrorCode, String> teardownHook, WatchAuthorizer authorizer) {
        this.sources = Map.copyOf(Objects.requireNonNull(sources, "sources"));
        this.replaySources = Map.copyOf(Objects.requireNonNull(replaySources, "replaySources"));
        this.allGids = Objects.requireNonNull(allGids, "allGids").clone();
        if (this.allGids.length == 0) {
            throw new IllegalArgumentException("allGids must not be empty");
        }
        this.shardResolver = Objects.requireNonNull(shardResolver, "shardResolver");
        if (topologyEpoch <= WatchCursor.EPOCH_UNSET) {
            throw new IllegalArgumentException(
                    "topologyEpoch must be in [1, 2^63) (0 is reserved-illegal): " + topologyEpoch);
        }
        this.topologyEpoch = topologyEpoch;
        this.transportSink = Objects.requireNonNull(sink, "sink");
        this.config = Objects.requireNonNull(config, "config");
        this.metrics = Objects.requireNonNull(metrics, "metrics");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.governor = Objects.requireNonNull(governor, "governor");
        this.edgeIdentity = Objects.requireNonNull(edgeIdentity, "edgeIdentity");
        this.edgeRoles = Set.copyOf(Objects.requireNonNull(edgeRoles, "edgeRoles"));
        this.teardownHook = Objects.requireNonNull(teardownHook, "teardownHook");
        this.authorizer = authorizer;
        this.knownGids = new java.util.HashSet<>(this.allGids.length);
        for (int g : this.allGids) {
            // cores.keySet() == allGids by construction (below) requires a source for every gid;
            // fail loud at build (a boot invariant, never a runtime degrade) if one is absent.
            if (!this.sources.containsKey(g) || !this.replaySources.containsKey(g)) {
                throw new IllegalArgumentException("missing source/replaySource for shard gid " + g);
            }
            knownGids.add(g);
        }
        this.primaryGid = this.allGids[0];
        this.watchRegistry = new WatchRegistry();
        buildCore(primaryGid);
        this.governorEvalCadenceMs = Math.max(1L,
                Math.min(1_000L, governor.config().queueWarnWindowMs() / 2));
        this.warnThreshold = config.queueWarnThresholdFrames();
        this.lastAckSeen = cores.get(primaryGid).lastAckedSeq();
        this.lastTransportProgressMillis = clock.currentTimeMillis();
        this.transportBytesWrittenSeen = sink.bytesWritten();
    }

    /**
     * Installs the signing key for {@code full_chain_verify} sub-modes (W8-4a / W8-4b). Must be called before the
     * session loop starts (the transport calls it right after construction); {@code null} leaves them refused.
     */
    public FanOutConnectionDriver withChainSigner(ConfigSigner signer) {
        return withChainSigner(signer == null ? null : new ServingNodeSigner(signer));
    }

    /** As {@link #withChainSigner(ConfigSigner)}, sharing one signer (and its signature cache) across connections. */
    public FanOutConnectionDriver withChainSigner(ServingNodeSigner signer) {
        this.chainSigner = signer;
        return this;
    }

    /** Sets the W8-4c signed progress cadence (before the session loop starts). */
    public FanOutConnectionDriver withSignedProgressIntervalMs(long intervalMs) {
        if (intervalMs <= 0) {
            throw new IllegalArgumentException("signed progress interval must be positive: " + intervalMs);
        }
        this.signedProgressIntervalMs = intervalMs;
        return this;
    }

    private void buildCore(int g) {
        if (cores.containsKey(g)) {
            return;
        }
        FilteringReplaySource frs = new FilteringReplaySource(replaySources.get(g));
        WatchMultiplexSink sink = new WatchMultiplexSink(dataSink, watchRegistry, g, this);
        FanOutSessionCore core = new FanOutSessionCore(sources.get(g), frs, sink, config, metrics,
                clock, event -> onDemotionEvent(g, event));
        core.setCatchUpServed(sink::lastCatchUpServed);
        core.holdDrainWhile(sink::basesOwed);
        core.setNotifyDelivered(sink::lastNotifyDelivered);
        cores.put(g, core);
        sinks.put(g, sink);
        filteringReplaySources.put(g, frs);
    }

    public FanOutSessionCore session() {
        return cores.get(primaryGid);
    }

    // Inbound routing (reader thread) - never touches the cores/registry directly.

    /**
     * Routes one decoded inbound frame from the transport. The first frame decides the connection
     * type: {@code SUBSCRIBE} => the legacy fan-out path (unchanged); {@code WATCH_CREATE} => the
     * RFC section 2 multi-shard watch path. Watch-table mutation, seeding, and authorization are posted
     * as session commands so they run on the single session thread (the {@link WatchRegistry} and the
     * cores are not thread-safe). Called only on the transport's reader thread (single-threaded
     * inbound).
     */
    public void onInboundFrame(EdgeFrame frame) {
        switch (connType) {
            case UNDECIDED -> routeFirstFrame(frame);
            case LEGACY -> routeLegacy(frame);
            case WATCH -> routeWatch(frame);
        }
    }

    private void routeFirstFrame(EdgeFrame frame) {
        if (frame instanceof EdgeFrame.Subscribe sub) {
            // Topology-epoch gate (etcd ErrCompacted model): a SUBSCRIBE resume token bound to a
            // superseded topology generation is refused STALE_TOPOLOGY (ERROR_CLOSE) - the client's
            // only correct recovery is to drop the cursor and fully re-hydrate. Checked FIRST so a
            // stale token yields STALE_TOPOLOGY (re-hydrate) rather than the N>1 partial-view
            // BAD_SUBSCRIBE below. Epoch 0 is already FRAME_CORRUPT at decode.
            //
            // A SUBSCRIBE at cursor 0 carries no position of any topology, so it is that re-hydration
            // and is served at this node's epoch, which its snapshot names (RFC 06 F5-3): ERROR_CLOSE and
            // SUBSCRIBE_OK are fixed-layout and cannot carry it, and without it a client could never
            // learn an epoch other than the initial one.
            boolean otherEpoch = sub.topologyEpoch() != topologyEpoch;
            if (otherEpoch && sub.effectiveResumeCursor() != 0L) {
                teardownHook.accept(ErrorCode.STALE_TOPOLOGY,
                        "SUBSCRIBE resume token is from a superseded topology epoch "
                                + sub.topologyEpoch() + " (current " + topologyEpoch
                                + "); drop the cursor and re-hydrate from a fresh SUBSCRIBE");
                return;
            }
            // The legacy whole-store SUBSCRIBE (edge hydration) is served from the PRIMARY shard core
            // only (handleSubscribe drives cores.get(primaryGid)); at N>1 that is a SILENT PARTIAL
            // keyspace view. Refuse fail-closed, per connection, unless the operator explicitly accepts
            // the primary-only edge view. Zero data frames flow. The multi-shard WATCH path is complete
            // and is NOT gated here (a WatchCreate-first connection routes below). At N=1 (one shard)
            // this never trips - byte-identical to a non-sharded build.
            //
            // allGids.length equals the cluster shard count N only because every node hosts a replica of
            // ALL N groups (the aggregating-endpoint topology). A future disjoint sharded-edge topology
            // (a node holding only a SUBSET of the groups) would make allGids a subset of N, so this
            // predicate would need revisiting - a legacy SUBSCRIBE could then be whole-keyspace over the
            // node's own shards yet still not the cluster whole store.
            if (allGids.length > 1 && !config.allowPartialShardView()) {
                LOG.info(() -> "edge_fanout_bad_subscribe_refused reason=N>1 legacy SUBSCRIBE without"
                        + " allowPartialShardView identity=" + edgeIdentity + " shards=" + allGids.length);
                teardownHook.accept(ErrorCode.BAD_SUBSCRIBE,
                        "legacy whole-store SUBSCRIBE serves the primary shard only at N>1 (partial "
                              + "keyspace); use a WATCH (multi-shard-complete) or set "
                              + "-Dconfigd.edge.allowPartialShardView=true to accept the primary-only view");
                return;
            }
            connType = ConnType.LEGACY;
            admitLegacySubscribe(sub, otherEpoch);
        } else if (frame instanceof EdgeFrame.WatchCreate create) {
            // A WATCH_CREATE-first connection is a watch connection regardless of whether an
            // authorizer is wired: a null authorizer fails CLOSED (every create rejected
            // NOT_AUTHORIZED) rather than tearing the connection down. Flip the primary decorator so
            // the outbound version is 0x02 and the core's frames are translated; the other shard
            // decorators are flipped as they are materialized on the session thread.
            connType = ConnType.WATCH;
            // Admit BEFORE any watch: refuse a QUARANTINED/UNHEALTHY identity and set the
            // governor identity so the slow-consumer ladder covers this connection. A reconnect storm
            // cannot dodge its cooldown by dialing WATCH_CREATE-first.
            if (!admitWatchConnection()) {
                return;
            }
            sinks.get(primaryGid).setWatchConnection(true);
            sessionCommands.add(() -> handleWatchCreate(create));
        } else {
            teardownHook.accept(ErrorCode.PROTOCOL_VIOLATION,
                    "expected SUBSCRIBE or WATCH_CREATE first, got " + frame.type());
        }
    }

    /**
     * The legacy SUBSCRIBE admission path. The order is load-bearing: bind the cert identity,
     * <b>authorize the whole-store feed</b>, then run governor admission. A full-store SUBSCRIBE is a
     * streaming read of everything, so it must never expose what a whole-store READ could not; the
     * authorization gate runs BEFORE any session command is posted, so a denied feed emits zero data
     * frames.
     */
    /**
     * @param namesEpoch the SUBSCRIBE named another topology epoch at cursor 0: every snapshot of the session names
     *                   this node's epoch (F7-2 TLV 0x0003), and the first is sent even when the store is empty, so
     *                   the driver learns the epoch before it holds a position
     */
    private void admitLegacySubscribe(EdgeFrame.Subscribe sub, boolean namesEpoch) {
        EdgeFrame.Subscribe bound = bindIdentity(sub);
        if (!authorizeSubscribe()) {
            teardownHook.accept(ErrorCode.NOT_AUTHORIZED,
                    "subscribe refused: " + edgeIdentity + " lacks whole-store READ");
            return;
        }
        // Admission rules on the BOUND identity (the cert principal - a reconnect storm cannot
        // dodge it by re-dialing). REFUSE -> QUARANTINED + teardown; post-cooldown readmission
        // rebinds resume cursor to 0 so decideMode forces the snapshot.
        governorIdentity = bound.edgeId();
        SlowConsumerGovernor.Admission admission =
                governor.admit(bound.edgeId(), clock.currentTimeMillis());
        switch (admission.decision()) {
            case REFUSE -> {
                teardownHook.accept(ErrorCode.QUARANTINED, "subscribe refused: identity is "
                        + admission.state() + "; cooldown remaining "
                        + admission.cooldownRemainingMs() + " ms");
                return;
            }
            case ALLOW_FORCE_SNAPSHOT -> bound = new EdgeFrame.Subscribe(
                    bound.fullStore(), bound.prefixes(), bound.topologyEpoch(), 0L, -1L, bound.edgeId(),
                    bound.acceptsFiltered());
            case ALLOW -> { }
        }
        EdgeFrame.Subscribe admitted = bound;
        // On a filtered legacy session, narrow the catch-up snapshot to the same prefix-plus-
        // strong-read predicate the drain filters the live tail with (ADR-0045), so a re-snapshot
        // does not stream the whole store to a narrow edge. Set on the session thread, before the
        // core's onSubscribe, mirroring the watch path's setTarget discipline. Off / full-store
        // leaves the predicate null => whole-store passthrough => byte-identical. The legacy plane is
        // the primary-shard core alone (it never materializes the other shard cores).
        sessionCommands.add(() -> {
            if (ServerPrefixFilter.isActive(config, admitted)) {
                filteringReplaySources.get(primaryGid).setPredicate(new ServerPrefixFilter(
                        admitted.prefixes(), config.strongReadPrefixes()).keyPredicate());
            }
            FanOutSessionCore core = cores.get(primaryGid);
            if (namesEpoch) {
                core.setSnapshotBodyDecorator(
                        (replay, body) -> EdgeSnapshotCodec.appendTopologyEpoch(body, topologyEpoch));
                core.requireSnapshotFirst();
            }
            core.onSubscribe(admitted);
        });
    }

    /**
     * Admission for a WATCH-first connection. Sets the governor identity (the cert-DN
     * principal) so the slow-consumer demotion-to-quarantine ladder covers watch connections, and
     * refuses a QUARANTINED/UNHEALTHY identity before any watch is created. ALLOW and
     * ALLOW_FORCE_SNAPSHOT both proceed - a watch's catch-up is governed per-watch by the cursor
     * logic (a forced connection-level re-bootstrap is not a multiplex concept).
     *
     * @return true to proceed; false if the connection was refused and torn down
     */
    private boolean admitWatchConnection() {
        governorIdentity = edgeIdentity;
        SlowConsumerGovernor.Admission admission =
                governor.admit(edgeIdentity, clock.currentTimeMillis());
        switch (admission.decision()) {
            case REFUSE -> {
                teardownHook.accept(ErrorCode.QUARANTINED, "watch subscribe refused: identity is "
                        + admission.state() + "; cooldown remaining "
                        + admission.cooldownRemainingMs() + " ms");
                return false;
            }
            default -> {
                return true;
            }
        }
    }

    private void routeLegacy(EdgeFrame frame) {
        switch (frame) {
            case EdgeFrame.CursorAck ack -> sessionCommands.add(() -> broadcastCursorAck(ack.seq()));
            default -> teardownHook.accept(ErrorCode.PROTOCOL_VIOLATION,
                    "unexpected frame for state: " + frame.type());
        }
    }

    private void routeWatch(EdgeFrame frame) {
        switch (frame) {
            case EdgeFrame.WatchCreate create -> sessionCommands.add(() -> handleWatchCreate(create));
            case EdgeFrame.WatchCancel cancel -> sessionCommands.add(() -> handleWatchCancel(cancel));
            // CURSOR_ACK is the connection-level flow-control scalar shared by all watches AND all
            // shards: broadcast it to every shard core (per-(watch,shard) acks do not exist yet).
            case EdgeFrame.CursorAck ack -> sessionCommands.add(() -> broadcastCursorAck(ack.seq()));
            case EdgeFrame.Subscribe ignored -> teardownHook.accept(ErrorCode.PROTOCOL_VIOLATION,
                    "cannot mix SUBSCRIBE on a watch connection");
            default -> teardownHook.accept(ErrorCode.PROTOCOL_VIOLATION,
                    "unexpected frame for watch connection: " + frame.type());
        }
    }

    /**
     * Binds the wire SUBSCRIBE's edgeId to the authoritative cert identity (mTLS) - the wire field
     * stays advisory. Over plaintext the wire edgeId is used as-is.
     */
    private EdgeFrame.Subscribe bindIdentity(EdgeFrame.Subscribe wire) {
        if ("plaintext".equals(edgeIdentity)) {
            return wire;
        }
        // Carry acceptsFiltered AND the topologyEpoch through the identity rebind - dropping either
        // would silently disable server-side filtering / lose the resume token's topology binding.
        return new EdgeFrame.Subscribe(wire.fullStore(), wire.prefixes(), wire.topologyEpoch(),
                wire.resumeCursor(), wire.failoverResumeCursor(), edgeIdentity, wire.acceptsFiltered());
    }

    // Watch handling (session thread - via posted commands; registry-confining).

    /**
     * Handles one {@code WATCH_CREATE} on the session thread. The order is load-bearing for the
     * security contract - one whole-target authorization decision, all N shard legs served or none:
     * <ol>
     *   <li><b>validate</b> the target (path grammar, scope+kind range) -> {@code BAD_SUBSCRIBE}
     *       on a malformed target;</li>
     *   <li><b>authorize</b> the WHOLE target ONCE -> {@code NOT_AUTHORIZED} on deny, fail-closed
     *       (null/unauthenticated/throwing authorizer all deny). <b>No data frame precedes a reject</b>:
     *       NO shard core is seeded/tailed until every check passes;</li>
     *   <li><b>reject id-reuse</b> -> {@code BAD_SUBSCRIBE}; a {@code watch_id} is never
     *       reused;</li>
     *   <li><b>reject a gid-spoofed cursor</b>: a cursor component naming a gid not in the shard
     *       set -> {@code BAD_SUBSCRIBE} (fail-closed); an in-range but irrelevant component is ignored
     *       (the target, never the cursor, sets coverage);</li>
     *   <li><b>register</b> with the target-driven covered set, then either seed all N cores (first
     *       authorized watch) or synthesize the {@code WATCH_CREATED} ack from the current per-shard
     *       frontier (subsequent watch).</li>
     * </ol>
     */
    private void handleWatchCreate(EdgeFrame.WatchCreate create) {
        long watchId = create.watchId();
        byte[] pathBytes = create.path(); // defensive clone (pathUnsafe is wire-package-private)

        String error = WatchTargetValidator.validate(
                create.scope(), create.targetKind(), pathBytes, create.flags());
        if (error != null) {
            rejectWatch(watchId, ErrorCode.BAD_SUBSCRIBE, error);
            return;
        }
        String path = new String(pathBytes, StandardCharsets.UTF_8);
        WatchTarget target = new WatchTarget(create.scope(), create.targetKind(), path,
                create.fullChainVerify());

        // Snapshot the policy version BEFORE the authorize gate: the gate below authorizes against a
        // snapshot at version >= this, so seeding lastReauthVersion from this read guarantees any
        // LATER revoking reload (version > the gate's snapshot) is caught by re-auth. Reading it AFTER
        // authorize would let a reload that lands in the authorize->seed window seed past its own
        // revocation, so the first watch would never be re-checked until the next reload (a narrow but
        // unbounded miss). 0 when no authorizer (the create is then rejected below, so the value is
        // unused).
        long versionAtCreate = (authorizer != null) ? authorizer.policyVersion() : 0L;

        if (!authorize(target)) {
            rejectWatch(watchId, ErrorCode.NOT_AUTHORIZED,
                    "watch not authorized: principal lacks READ ∧ WATCH over the whole target");
            return;
        }

        if (watchRegistry.isUsed(watchId)) {
            rejectWatch(watchId, ErrorCode.BAD_SUBSCRIBE,
                    "watch_id already used on this connection (no reuse, W2-8): " + watchId);
            return;
        }

        // (3b) per-connection watch caps (abuse control) - bound the live registry and the
        // never-shrinking no-reuse budget so one authenticated connection cannot exhaust edge memory
        // with a WATCH_CREATE flood.
        if (watchRegistry.liveCount() >= MAX_LIVE_WATCHES_PER_CONNECTION) {
            rejectWatch(watchId, ErrorCode.BAD_SUBSCRIBE,
                    "too many live watches on this connection (max " + MAX_LIVE_WATCHES_PER_CONNECTION + ")");
            return;
        }
        if (watchRegistry.totalUsed() >= MAX_WATCH_IDS_PER_CONNECTION) {
            rejectWatch(watchId, ErrorCode.BAD_SUBSCRIBE,
                    "watch_id budget exhausted on this connection (max " + MAX_WATCH_IDS_PER_CONNECTION
                            + "); reconnect to reset");
            return;
        }

        // (3b-topology) Topology-epoch gate (etcd ErrCompacted model): a cursor bound to a
        // superseded topology generation is refused STALE_TOPOLOGY (WATCH_CANCELED) - the client must
        // drop the cursor and re-hydrate. Checked BEFORE the gid-spoof guard so a resharding cursor (a
        // cursor from the OLD topology, whose gids may also be out of the new shard set) yields
        // STALE_TOPOLOGY, not the BAD_SUBSCRIBE gid-spoof reject. Epoch 0 is already FRAME_CORRUPT at
        // decode. The refusal names this node's epoch in its `oldest` vector (RFC 02 W5-9), so a driver
        // that has no cursor of it (a fresh one starts at INITIAL_TOPOLOGY_EPOCH) learns where to re-hydrate.
        if (create.cursor().topologyEpoch() != topologyEpoch) {
            offerControl(new EdgeFrame.WatchCanceled(watchId, ErrorCode.STALE_TOPOLOGY,
                    WatchCursor.fromNow(topologyEpoch),
                    "watch cursor is from topology epoch " + create.cursor().topologyEpoch() + " (current "
                            + topologyEpoch + "); drop the cursor and re-hydrate"));
            return;
        }

        // (3c) gid-spoof guard: a cursor component naming a gid outside the shard set is
        // unroutable - under static-N it can only be a cursor from a different deployment, and a
        // silent drop would let the client believe it is covered. Fail closed. An in-range-but-
        // irrelevant component is IGNORED (the target sets coverage).
        for (WatchCursor.Component c : create.cursor().components()) {
            if (!knownGids.contains(c.gid())) {
                rejectWatch(watchId, ErrorCode.BAD_SUBSCRIBE,
                        "cursor names a shard gid outside this deployment's shard set: "
                                + c.gidUnsigned());
                return;
            }
        }

        // (3d) full_chain_verify (W8-4a): the connection's shard drains stream their whole signed chain to that
        // one watch, so it must be the only watch on its connection; its signed sub-modes need this node's key;
        // and at N>1 the verbatim leader-signed NOTIFY names no shard, so the gid binding (bit4) is mandatory.
        String fullChainError = fullChainAdmissionError(create, target);
        if (fullChainError != null) {
            rejectWatch(watchId, ErrorCode.BAD_SUBSCRIBE, fullChainError);
            return;
        }

        // (4) register with the target-driven covered set, then seed all cores or ack a subsequent
        // watch. Coverage is shardIds()-driven (never cursor-inferred): a KEY covers one shard, a
        // PREFIX/FULL scatters to all. A full_chain_verify watch is match-all, so it covers every shard.
        int[] coveredGids = target.fullChainVerify() ? canonicalGids(allGids) : coveredGidsFor(target);
        // W8-4d: the covered set reaches a full_chain_verify driver only as this node's signed statement; it is
        // signed before the watch is registered, so a signing failure refuses the watch instead of leaving it
        // created without the statement the driver requires.
        EdgeFrame.WatchSnapshotChunk coverage = null;
        if (target.fullChainVerify()) {
            try {
                coverage = signedCoverage(watchId, coveredGids);
            } catch (java.security.GeneralSecurityException | RuntimeException e) {
                rejectWatch(watchId, ErrorCode.BAD_SUBSCRIBE,
                        "this serving node cannot sign the watch's coverage (W8-4d): " + e.getMessage());
                return;
            }
        }
        watchRegistry.register(new WatchRegistry.WatchEntry(
                watchId, edgeIdentity, edgeRoles, target, coveredGids,
                startCursorS(create.cursor(), primaryGid), create.flags()));
        long[] told = new long[coveredGids.length];
        java.util.Arrays.fill(told, clock.currentTimeMillis()); // its WATCH_CREATED names every covered shard
        toldMillis.put(watchId, told);
        if (!coreSubscribed) {
            coreSubscribed = true;
            lastReauthVersion = versionAtCreate;
            materializeAllCores();
            if (target.fullChainVerify()) {
                fullChainConnection = true;
                armFullChain(create);
            }
            seedAllCores(create, target, coveredGids);
            emitCoalescedWatchCreated(watchId, coveredGids);
            if (coverage != null) {
                offerControl(coverage); // directly after WATCH_CREATED, ahead of every frame of the watch
            }
        } else {
            // A subsequent watch rides the shared per-shard drains: acknowledge immediately,
            // TAIL from the current per-shard frontier over its covered shards. Independent resume
            // positions need a separate connection (the single-shared-drain boundary).
            emitSubsequentWatchCreated(create, coveredGids);
        }
    }

    private String fullChainAdmissionError(EdgeFrame.WatchCreate create, WatchTarget target) {
        if (fullChainConnection) {
            return "this connection is dedicated to a full_chain_verify watch (W8-4a); open another connection";
        }
        if (!target.fullChainVerify()) {
            return null;
        }
        if (coreSubscribed) {
            return "a full_chain_verify watch must be the only watch on its connection (W8-4a); open a new"
                    + " connection for it";
        }
        // bit0 alone is the pre-W8-4a legacy mode with none of its guarantees; no in-repo caller uses it, so it is
        // refused rather than served without the protection a full_chain_verify watch exists for (W5-4a).
        if (!create.signedBase() || !create.shardBound() || !create.signedProgress()) {
            return "full_chain_verify requires signed_base (bit3), shard_bound (bit4) and signed_progress (bit5);"
                    + " the legacy bit0-only mode is refused (W5-4a)";
        }
        if (chainSigner == null) {
            return "this serving node has no signing key: full_chain_verify is unavailable (W8-4a)";
        }
        return null;
    }

    /**
     * The W8-4d coverage statement for {@code watchId}: this node's signature over {@code (topologyEpoch, the
     * covered gids, watchId)}, carried in a {@code WATCH_SNAPSHOT_CHUNK} at the reserved coverage index.
     */
    private EdgeFrame.WatchSnapshotChunk signedCoverage(long watchId, int[] coveredGids)
            throws java.security.GeneralSecurityException {
        byte[] sig = chainSigner.sign(ChainAttestation.SignedCoverage.signingPayload(topologyEpoch, coveredGids,
                watchId));
        byte[] body = new ChainAttestation.SignedCoverage(coveredGids, sig).encodeValue();
        return new EdgeFrame.WatchSnapshotChunk(watchId, ChainAttestation.COVERAGE_CHUNK_GID,
                ChainAttestation.COVERAGE_CHUNK_INDEX, body);
    }

    /** {@code gids} deduplicated and ascending as unsigned values: the one encoding a coverage statement allows. */
    private static int[] canonicalGids(int[] gids) {
        return java.util.Arrays.stream(gids).distinct().boxed()
                .sorted(Integer::compareUnsigned).mapToInt(Integer::intValue).toArray();
    }

    /** Wires every shard leg of a full_chain_verify watch to this node's key (W8-4a) and base attestor (W8-4b). */
    private void armFullChain(EdgeFrame.WatchCreate create) {
        for (int g : allGids) {
            sinks.get(g).setChainSigning(chainSigner, topologyEpoch);
            if (create.signedBase()) {
                cores.get(g).setSnapshotBodyDecorator(baseAttestor(g));
            }
        }
    }

    /**
     * The W8-4b attestor for shard {@code g}: signs {@code (gid, topologyEpoch, snapshotSeq, signingEpoch,
     * commitTs, SHA-256(body))} and appends it as snapshot-trailer TLV 0x0002. The body is the whole shard
     * (a full_chain_verify target is match-all, so {@link FilteringReplaySource} passes it through unfiltered).
     */
    private FanOutSessionCore.SnapshotBodyDecorator baseAttestor(int g) {
        ServingNodeSigner signer = chainSigner;
        return (replay, body) -> {
            long seq = replay.seq();
            // The state machine's epoch is exact and never 0 for a non-empty signed shard; the buffer may have
            // evicted (or, right after a restart, never held) the delta at seq, and a 0 makes a client retry.
            long signingEpoch = replay.signingEpoch() != ReplaySource.Replay.EPOCH_UNKNOWN
                    ? replay.signingEpoch() : signingEpochAt(g, seq);
            long commitTs = replay.snapshot().timestamp();
            byte[] payload = ChainAttestation.BaseAttestation.signingPayload(g, topologyEpoch, seq, signingEpoch,
                    commitTs, ChainAttestation.sha256Prefix(body, body.length));
            return EdgeSnapshotCodec.appendBaseAttestation(body, new ChainAttestation.BaseAttestation(
                    g, topologyEpoch, seq, signingEpoch, commitTs, signer.sign(payload)));
        };
    }

    /**
     * The signing epoch of shard {@code g}'s delta that produced {@code seq}, read from the shard's own buffer, or
     * 0 when it is no longer retained. The attested value is a floor for the driver's high-water, so an unknown
     * epoch is reported as 0 rather than approximated: a value above the true one would make the driver reject the
     * next genuine delta. Reading the state machine's live counter instead would race its sign-then-apply order.
     */
    private long signingEpochAt(int g, long seq) {
        if (seq <= 0) {
            return 0L;
        }
        if (sources.get(g).readSince(seq - 1) instanceof CommitNotificationSource.Result.Ok ok
                && !ok.notifications().isEmpty()) {
            CommitNotification first = ok.notifications().get(0);
            if (first.seq() == seq) {
                return first.delta().epoch();
            }
        }
        return 0L;
    }

    /**
     * Materializes a core for EVERY shard in {@code allGids} (the primary is already built) and flips
     * every decorator to watch translation. All N cores exist from the first watch, so
     * {@code cores.keySet() == allGids}: every covered shard has a drain (completeness by
     * construction) and there is no late-opened leg that could ride a since-revoked authorization -
     * every leg exists from the one authorized create.
     */
    private void materializeAllCores() {
        for (int g : allGids) {
            buildCore(g);
            sinks.get(g).setWatchConnection(true);
        }
    }

    /**
     * Seeds every shard core for the first authorized watch (the drain owner for all shards). Each
     * covered shard is positioned at its demuxed resume component; a shard not covered by this watch
     * still drains (for a later scatter watch) but from its current tip (from-now, TAIL). Each core's
     * {@code onSubscribe} synchronously emits {@code SUBSCRIBE_OK}, collected via
     * {@link #onShardCreated} into {@link #pendingShardModes}.
     */
    private void seedAllCores(EdgeFrame.WatchCreate create, WatchTarget firstTarget, int[] coveredGids) {
        pendingShardModes.clear();
        for (int g : allGids) {
            FanOutSessionCore core = cores.get(g);
            boolean covered = contains(coveredGids, g);
            // The drain-owner's target is BOTH this shard's snapshot content filter
            // (FilteringReplaySource - a narrow watch never receives the whole store) AND its
            // WATCH_SNAPSHOT_* tag. A non-covered shard seeds from its tip (TAIL) and so does not
            // snapshot at subscribe; its rare later re-snapshot is not the owner's to receive (W2-8), so
            // it is built empty and not sent, and every sibling on the shard gets its own base instead.
            if (covered) {
                filteringReplaySources.get(g).setTarget(firstTarget);
            } else {
                filteringReplaySources.get(g).setPredicate(NO_KEY);
            }
            sinks.get(g).setSnapshotOwner(create.watchId());
            long coreCursor = coreCursorFor(create, g, covered);
            core.onSubscribe(new EdgeFrame.Subscribe(true, List.of(), coreCursor, -1L, edgeIdentity));
        }
    }

    /**
     * Maps the first watch's request to one shard's core-subscribe cursor:
     * <ul>
     *   <li>a shard NOT covered by this watch => TAIL from its current tip (ready for a later scatter
     *       watch; no snapshot);</li>
     *   <li>{@code with_initial_snapshot} => 0 => the covered shard SNAPSHOT_FIRSTs (per-shard, NOT a
     *       consistent cut);</li>
     *   <li>from-now (demuxed component 0, no flag) => TAIL from that shard's frontier - 0 means "from
     *       now per shard", NOT "replay all";</li>
     *   <li>resume (demuxed component > 0) => TAIL if in-window, else a per-shard SNAPSHOT_FIRST.</li>
     * </ul>
     */
    private long coreCursorFor(EdgeFrame.WatchCreate create, int g, boolean covered) {
        if (!covered) {
            return shardPosition(g);
        }
        if (create.withInitialSnapshot()) {
            return 0L;
        }
        long requested = startCursorS(create.cursor(), g);
        if (requested == 0L) {
            return shardPosition(g);
        }
        return requested;
    }

    /**
     * Shard {@code g}'s current position: its buffer's, or the store's while the buffer has recorded nothing and has
     * no history floor yet. A snapshot install moves the store before the state machine's listener raises the floor
     * (RFC 02 W6-1), and in that window the buffer alone would place a from-now drain at 0, below the state it holds.
     */
    private long shardPosition(int g) {
        long latest = sources.get(g).latestSeq();
        return latest >= 0L ? latest : Math.max(0L, replaySources.get(g).replayFromSnapshot().seq());
    }

    /**
     * Emits the ONE coalesced {@code WATCH_CREATED} for the first watch, narrowed to its covered
     * shards (KEY -> one ShardMode, PREFIX/FULL -> N). The ShardModes were collected from each seeded
     * core's {@code SUBSCRIBE_OK}. Ascending-gid order satisfies the {@code WatchCursor}-style
     * strict-ascending expectation naturally.
     */
    private void emitCoalescedWatchCreated(long watchId, int[] coveredGids) {
        List<EdgeFrame.ShardMode> shards = new ArrayList<>(coveredGids.length);
        for (int g : coveredGids) {
            EdgeFrame.ShardMode sm = pendingShardModes.get(g);
            if (sm == null) {
                // Unreachable: every covered gid is in allGids and was seeded above. Fail loud rather
                // than silently drop a shard from the client's initial mode vector.
                throw new IllegalStateException("no ShardMode collected for covered shard gid " + g);
            }
            shards.add(sm);
        }
        offerControl(new EdgeFrame.WatchCreated(watchId, shards));
    }

    /**
     * Emits the {@code WATCH_CREATED} ack for a subsequent watch. The shared drains are already positioned, so a
     * watch that does not ask for the existing state is TAIL from each covered shard's current frontier (at
     * {@code N = 1} one {@code ShardMode(0, latest, TAIL)}, byte-identical to the single-shard path). One that sets
     * {@code with_initial_snapshot} (an application's initial-state request, or a driver re-bootstrapping a watch on
     * its shared connection after a gap) is owed a base of every covered shard that holds data: SNAPSHOT_FIRST, and
     * the shard's decorator sends it its own filtered base before it gets any of that shard's commits (W5-10, W5-10a).
     * A shard that has never been written is TAIL at 0, which is its empty base. A from-now watch that joins a shard
     * whose drain is mid catch-up is owed a base if the catch-up lands past its {@code latest_seq}: the drain resumes
     * from there, and the commits in between went only into the drain owner's snapshot.
     */
    private void emitSubsequentWatchCreated(EdgeFrame.WatchCreate create, int[] coveredGids) {
        WatchRegistry.WatchEntry entry = watchRegistry.get(create.watchId());
        List<EdgeFrame.ShardMode> shards = new ArrayList<>(coveredGids.length);
        for (int g : coveredGids) {
            if (create.withInitialSnapshot()) {
                long held = Math.max(replaySources.get(g).replayFromSnapshot().seq(), cores.get(g).cursor());
                if (held > 0L) {
                    shards.add(new EdgeFrame.ShardMode(g, held, EdgeFrame.Mode.SNAPSHOT_FIRST));
                    sinks.get(g).oweBase(entry);
                } else {
                    shards.add(new EdgeFrame.ShardMode(g, 0L, EdgeFrame.Mode.TAIL));
                }
                continue;
            }
            // The drain resumes from its own cursor, which a catch-up taken from the store can have moved past the
            // ring (an install before its listener raised the ring's floor): the watch is sent nothing at or below it.
            long position = Math.max(shardPosition(g), cores.get(g).cursor());
            shards.add(new EdgeFrame.ShardMode(g, position, EdgeFrame.Mode.TAIL));
            if (cores.get(g).state() == FanOutSessionCore.SessionState.CATCHUP) {
                sinks.get(g).joinedMidCatchUp(entry, position);
            }
        }
        offerControl(new EdgeFrame.WatchCreated(create.watchId(), shards));
    }

    /**
     * Handles one {@code WATCH_CANCEL} on the session thread. Deregisters the watch (its id
     * stays burned in {@code everUsed} - no reuse) and acknowledges it with a per-watch
     * terminal. Because the registry is shared by every shard decorator, one removal instantly stops
     * all N shard legs fanning out to it (multiplex isolation - the connection and sibling watches are
     * unaffected). Canceling an unknown / already-canceled id is a no-op.
     */
    private void handleWatchCancel(EdgeFrame.WatchCancel cancel) {
        WatchRegistry.WatchEntry removed = watchRegistry.cancel(cancel.watchId());
        if (removed != null) {
            // Orderly per-watch close. The ErrorCode taxonomy has no dedicated "canceled" code, so
            // SERVER_SHUTDOWN (9) doubles as the orderly-close code here. The connection and other
            // watches survive.
            offerControl(new EdgeFrame.WatchCanceled(
                    cancel.watchId(), ErrorCode.SERVER_SHUTDOWN, null, "canceled"));
            onWatchRemoved(removed);
        }
    }

    /**
     * A removed drain owner's later catch-ups go to no watch (W5-8): its shards stop building them from its target,
     * and their frames are not sent ({@link WatchMultiplexSink}).
     */
    private void onWatchRemoved(WatchRegistry.WatchEntry removed) {
        toldMillis.remove(removed.watchId());
        WatchMultiplexSink primary = sinks.get(primaryGid);
        if (primary != null && primary.snapshotOwner() == removed.watchId()) {
            for (FilteringReplaySource frs : filteringReplaySources.values()) {
                frs.setPredicate(NO_KEY);
            }
        }
    }

    /**
     * The bounded-revocation tick step: re-authorizes the connection's live watches iff
     * the authorizer's {@link WatchAuthorizer#policyVersion() policy version} has advanced since the
     * last check, then records the new version. A single volatile-acquire comparison on the common
     * (unchanged-policy) path. Runs only for a watch connection ({@code coreSubscribed} => a non-null
     * authorizer). Extracted as the deterministic test seam (mirrors {@link #drainInboundCommands}):
     * the session loop calls it each iteration, and a test acting as the session thread calls it
     * directly after publishing a new policy version.
     */
    void maybeReauthorizeWatches() {
        if (coreSubscribed && authorizer != null) {
            long policyV = authorizer.policyVersion();
            if (policyV != lastReauthVersion) {
                reauthorizeLiveWatches();
                lastReauthVersion = policyV;
            }
        }
    }

    /**
     * Re-authorizes every live watch against the CURRENT ACL state and force-closes -
     * {@code WATCH_CANCELED(NOT_AUTHORIZED)}, which a driver treats as terminal and does not retry -
     * any whose principal no longer holds {@code READ ∧ WATCH} over its whole target. One
     * logical re-check per watch cuts all N of its shard legs atomically (the registry removal stops
     * every shard decorator fanning out to it). The connection and surviving watches are unaffected
     * (multiplex isolation). Called by {@link #maybeReauthorizeWatches} ONLY when the policy version
     * has advanced. Bounded by the live-watch count x the authorizer's per-call cost; non-blocking on
     * the session thread.
     */
    private void reauthorizeLiveWatches() {
        // Snapshot the live entries - we cancel during iteration. Each entry's principal is
        // edgeIdentity and roles edgeRoles, so authorize(target) re-runs the SAME whole-target gate the
        // create used, now against the reloaded ACL snapshot (fail-closed on any throwable).
        for (WatchRegistry.WatchEntry e : List.copyOf(watchRegistry.liveEntries())) {
            if (!authorize(e.target())) {
                offerControl(new EdgeFrame.WatchCanceled(e.watchId(),
                        ErrorCode.NOT_AUTHORIZED, null,
                        "watch revoked: ACL policy no longer grants READ ∧ WATCH over the target"));
                watchRegistry.cancel(e.watchId());
                onWatchRemoved(e);
            }
        }
    }

    /** Emits a per-watch terminal reject directly (bypassing translation) - no data frame precedes it. */
    private void rejectWatch(long watchId, ErrorCode code, String message) {
        offerControl(new EdgeFrame.WatchCanceled(watchId, code, null, message));
    }

    /**
     * Offers one router control frame, behind any still held. A refused one is held and re-offered ahead of every
     * data frame ({@link #dataSink}), so a watch is never served before its {@code WATCH_CREATED} and a cancel or
     * revocation is never lost; the control frames keep their own order.
     */
    private void offerControl(EdgeFrame frame) {
        if (flushControl() && offerToTransport(frame)) {
            return;
        }
        pendingControl.addLast(frame);
        if (pendingControl.size() > MAX_PENDING_CONTROL_FRAMES && !controlOverflowed) {
            controlOverflowed = true;
            teardownHook.accept(ErrorCode.SERVER_SHUTDOWN, "the client is not reading: "
                    + pendingControl.size() + " watch control frames refused by the outbound queue");
        }
    }

    /** Offers one frame to the transport, noting for {@link #checkStalledReader} whether it took it. */
    private boolean offerToTransport(EdgeFrame frame) {
        boolean accepted = transportSink.offer(frame);
        if (accepted) {
            transportProgressed = true;
            transportRefusedSinceProgress = false;
        } else {
            transportRefusedSinceProgress = true;
        }
        return accepted;
    }

    /**
     * A client that stops reading leaves its outbound queue full: a busy shard's core demotes once (with the other
     * cores of the same sweep, one distress event, V8-4) and then sits in catch-up re-offering a notice the transport
     * refuses, and an idle shard's sends only bookmarks it refuses, so the ladder alone would never reach QUARANTINED
     * and the connection would hold its session, queue and drains for good. A transport that has made no progress
     * while it was refusing frames, for the governor's {@code queueWarnWindowMs} plus as long as it last kept refused
     * frames waiting (at most one more window), is therefore one more distress event, and one more each window it stays
     * so; three within {@code demoteWindowMs} (the default {@code demoteLimit}) quarantine the identity.
     *
     * <p>Progress is a frame the transport accepts or a change in its {@link TransportSink#bytesWritten}. Frames alone
     * would not do: the reference transports bound their queues in frames and free a slot only once a frame is fully
     * written, so with 1 MiB base chunks a client on a link under about 100 KB/s frees no slot for whole windows while
     * it reads without pause. Bytes are seen only as the kernel takes them, and a blocked socket write resumes only
     * once a good share of the send buffer is free again (a third, on Linux), so a slow reader's progress arrives in
     * bursts some seconds apart (about 10 s at 80 KB/s over loopback, whose send buffers grow past 1 MiB). The extra
     * allowance of the last wait is what keeps such a reader from being counted on every burst: once it has waited
     * once, a reader that keeps its pace is not counted again, and one that stops is counted from one window past
     * its last wait. The allowance is capped at one window, so no silence longer than two windows goes uncounted: a
     * client whose pauses keep growing cannot earn an ever larger allowance and pin a full queue for good.
     */
    private void checkStalledReader(long nowMillis) {
        long written = transportSink.bytesWritten();
        if (written != transportBytesWrittenSeen) {
            transportBytesWrittenSeen = written;
            transportProgressed = true;
            transportRefusedSinceProgress = false;
        }
        if (transportProgressed) {
            transportProgressed = false;
            lastTransportProgressMillis = nowMillis;
            if (transportWaitingSinceMillis != Long.MIN_VALUE) {
                lastTransportWaitMillis = nowMillis - transportWaitingSinceMillis;
                transportWaitingSinceMillis = Long.MIN_VALUE;
            }
        }
        if (!transportRefusedSinceProgress) {
            return;
        }
        if (transportWaitingSinceMillis == Long.MIN_VALUE) {
            transportWaitingSinceMillis = nowMillis;
        }
        String id = governorIdentity;
        long window = governor.config().queueWarnWindowMs();
        if (id == null || distressReportedThisSweep
                || nowMillis - lastTransportProgressMillis < window + Math.min(lastTransportWaitMillis, window)
                || (lastStallReportMillis != Long.MIN_VALUE && nowMillis - lastStallReportMillis < window)) {
            return;
        }
        lastStallReportMillis = nowMillis;
        distressReportedThisSweep = true;
        DemotionEvent event = new DemotionEvent(aggregateCursor(), aggregateAcked(),
                DemotionEvent.REASON_TRANSPORT_BLOCK);
        SlowConsumerGovernor.ConsumerState state = governor.onDemotion(id, event, nowMillis);
        if (state == SlowConsumerGovernor.ConsumerState.QUARANTINED
                || state == SlowConsumerGovernor.ConsumerState.UNHEALTHY) {
            teardownHook.accept(ErrorCode.QUARANTINED, "slow-consumer policy: " + state + " (the client has read "
                    + "nothing for " + (nowMillis - lastTransportProgressMillis) + " ms)");
        }
    }

    /** Re-offers the held control frames in order; true iff none is held any more. */
    private boolean flushControl() {
        while (!pendingControl.isEmpty()) {
            if (!offerToTransport(pendingControl.peekFirst())) {
                return false;
            }
            pendingControl.pollFirst();
            basesProgressed = true;
        }
        return true;
    }

    /**
     * The watch-authorization gate (W7) - fail-closed on every doubt: a {@code null}
     * authorizer (no capability wired), an unauthenticated principal ({@code "plaintext"}), a
     * {@code false} verdict, or <b>any throwable</b> from the SPI all deny. The asserted-roles set
     * ({@link #edgeRoles}) is empty on the cert-DN / plaintext path (the adapter resolves the DN's
     * ACL-static / config-bound roles internally) and carries the verified principal's roles on the
     * token-auth path, so a bearer/basic/OIDC caller's claim-derived roles gate the edge exactly as the
     * HTTP plane's {@code AclService.isAllowed(id, roles, ...)} does.
     */
    private boolean authorize(WatchTarget target) {
        if (authorizer == null || "plaintext".equals(edgeIdentity)) {
            return false;
        }
        try {
            return authorizer.authorizeWatch(edgeIdentity, edgeRoles, target);
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * The legacy full-store SUBSCRIBE authorization gate. Unlike the watch {@link #authorize} gate this
     * does NOT short-circuit the {@code "plaintext"} identity: a {@code null} authorizer (no principal
     * model wired) admits the feed as an unauthenticated deployment, and a wired authorizer evaluates
     * {@code "plaintext"} against its grants like any other principal (normally none => denied). The
     * verified transport identity {@code edgeIdentity} is authoritative - over mTLS it is the cert
     * principal, so an attacker cannot self-assert an authorized {@code edgeId} in the wire frame. A
     * {@code false} verdict or any throwable denies (fail-closed, the same contract as the watch gate).
     */
    private boolean authorizeSubscribe() {
        if (authorizer == null) {
            return true;
        }
        try {
            return authorizer.authorizeSubscribe(edgeIdentity, edgeRoles);
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * The resume seq one shard's drain starts from: the component whose {@code gid == g}, or 0 for
     * "from now for that shard" when the vector has no component for {@code g}. At {@code N = 1}
     * with {@code g = 0} this is the single-shard single-component demux.
     */
    private static long startCursorS(WatchCursor cursor, int g) {
        for (WatchCursor.Component c : cursor.components()) {
            if (c.gid() == g) {
                return c.s();
            }
        }
        return 0L;
    }

    /**
     * The target-driven covered shard set (never cursor-inferred). Validates it is a non-empty
     * ascending subset of the connection's shard set (a boot/wiring invariant - the server's resolver
     * returns {@code shardFor}/{@code shardIds()} over the same {@code allGids}).
     */
    private int[] coveredGidsFor(WatchTarget target) {
        int[] covered = shardResolver.coveredGids(target);
        if (covered == null || covered.length == 0) {
            throw new IllegalStateException("shard resolver returned no coverage for target " + target);
        }
        for (int g : covered) {
            if (!knownGids.contains(g)) {
                throw new IllegalStateException(
                        "shard resolver returned gid " + g + " outside the connection shard set");
            }
        }
        return covered;
    }

    private static boolean contains(int[] gids, int g) {
        for (int x : gids) {
            if (x == g) {
                return true;
            }
        }
        return false;
    }

    // WatchMultiplexSink.Coordinator - the cross-shard coalescing seam (session thread).

    @Override
    public void onShardCreated(int gid, long latestSeq, EdgeFrame.Mode mode) {
        pendingShardModes.put(gid, new EdgeFrame.ShardMode(gid, latestSeq, mode));
    }

    /**
     * A shard drain's idleness starts nothing: a watch is bookmarked on a cadence of its own ({@link #emitDueBookmarks}),
     * which an idle shard's watches reach anyway. Never refuses: nothing goes on the wire for it.
     */
    @Override
    public boolean onIdleProgress(long serverNowMillis) {
        return true;
    }

    @Override
    public void onWatchTold(long watchId, int gid) {
        long[] told = toldMillis.get(watchId);
        WatchRegistry.WatchEntry e = watchRegistry.get(watchId);
        if (told == null || e == null) {
            return;
        }
        int[] covered = e.coveredGids();
        for (int i = 0; i < covered.length; i++) {
            if (covered[i] == gid) {
                told[i] = sweepNowMillis;
                return;
            }
        }
    }

    /**
     * Sends a coalesced {@code WATCH_PROGRESS} to every live watch that has been told nothing about one of its covered
     * shards for {@code heartbeatMs} (W5-7), whatever its shards' drains are doing: a busy shard whose commits match
     * none of a watch's keys sends that watch nothing else, and without a bookmark its client would hold, and
     * acknowledge, no position past its start. Up to {@link #MAX_PROGRESS_FRAMES_PER_SWEEP} a sweep, after the sweep's
     * data and bases, taking the due watches in id order from where the last bookmark stopped, so every due watch is
     * reached in turn. A frame is an N-component vector over the watch's
     * covered shards, each component that shard's DRAINED cursor (the no-silent-gap clamp is structural - the
     * component IS the drained cursor, never the raw buffer tip). An idle-but-healthy shard's component advances over
     * non-matching commits (the core drains the whole shard); a lagging shard's freezes while {@code server_now}
     * advances - quiet distinguishable from lagging. A shard whose base the watch is still owed has no component (W5-7,
     * W6-1): the drained cursor is not a position the watch holds until the base is on the wire. A refused offer ends
     * this sweep's bookmarks; the next sweep resumes at the same watch.
     */
    private void emitDueBookmarks(long nowMillis) {
        List<WatchRegistry.WatchEntry> due = new ArrayList<>();
        for (WatchRegistry.WatchEntry e : watchRegistry.liveEntries()) {
            long[] told = toldMillis.get(e.watchId());
            if (told == null) {
                continue;
            }
            for (long t : told) {
                if (nowMillis - t >= config.heartbeatMs()) {
                    due.add(e);
                    break;
                }
            }
        }
        if (due.isEmpty()) {
            return;
        }
        due.sort(java.util.Comparator.comparingLong(WatchRegistry.WatchEntry::watchId));
        int n = due.size();
        int start = 0;
        while (start < n && due.get(start).watchId() <= progressResumeAfter) {
            start++;
        }
        int budget = Math.min(n, MAX_PROGRESS_FRAMES_PER_SWEEP);
        for (int i = 0; i < budget; i++) {
            WatchRegistry.WatchEntry e = due.get((start + i) % n);
            if (!dataSink.offer(new EdgeFrame.WatchProgress(e.watchId(), progressVector(e), nowMillis))) {
                return;
            }
            progressResumeAfter = e.watchId();
            java.util.Arrays.fill(toldMillis.get(e.watchId()), nowMillis);
            basesProgressed = true;
        }
    }

    /** The per-covered-shard drained-cursor vector (ascending gid => strict-ascending invariant). */
    private WatchCursor progressVector(WatchRegistry.WatchEntry e) {
        int[] coveredGids = e.coveredGids();
        List<WatchCursor.Component> comps = new ArrayList<>(coveredGids.length);
        for (int g : coveredGids) {
            if (baseOwed(e.watchId(), g)) {
                continue;
            }
            long drainedS = Math.max(0L, cores.get(g).cursor());
            comps.add(new WatchCursor.Component(g, drainedS));
        }
        return new WatchCursor(topologyEpoch, comps);
    }

    /**
     * Whether {@code watchId} is owed a base of shard {@code g} not yet fully on the wire: its own from the shard's
     * sink, or, as the drain owner, the catch-up the shard's core is in the middle of.
     */
    private boolean baseOwed(long watchId, int g) {
        WatchMultiplexSink sink = sinks.get(g);
        if (sink.owesBase(watchId)) {
            return true;
        }
        return sink.snapshotOwner() == watchId
                && cores.get(g).state() == FanOutSessionCore.SessionState.CATCHUP;
    }

    private void broadcastCursorAck(long seq) {
        for (FanOutSessionCore core : cores.values()) {
            core.onCursorAck(seq);
        }
    }

    // Demotion listener (session thread, inside a core's demote callback).

    private void onDemotionEvent(int g, DemotionEvent event) {
        WatchMultiplexSink sink = sinks.get(g);
        if (sink != null && sink.isWatchConnection()) {
            // The re-snapshot that follows is the drain owner's: it is filtered to that watch's target and tagged with
            // its id, and the drain then jumps past every commit it folds in. Every other watch on this shard is owed
            // its own base, or it would silently miss those commits (W6-3, W5-10a).
            for (WatchRegistry.WatchEntry e : watchRegistry.liveEntries()) {
                if (e.watchId() != sink.snapshotOwner() && contains(e.coveredGids(), g)) {
                    sink.oweBase(e);
                }
            }
        }
        String id = governorIdentity;
        if (id == null) {
            return; // defensive: governorIdentity is set on the first SUBSCRIBE / WATCH_CREATE, both
                    // of which precede any drain (and thus any demotion); it cannot be null here.
        }
        if (DemotionEvent.REASON_GAP.equals(event.reason())) {
            if (gapReportedThisSweep) {
                return;
            }
            gapReportedThisSweep = true;
        } else {
            if (distressReportedThisSweep) {
                return;
            }
            distressReportedThisSweep = true;
        }
        SlowConsumerGovernor.ConsumerState state =
                governor.onDemotion(id, event, clock.currentTimeMillis());
        if (state == SlowConsumerGovernor.ConsumerState.QUARANTINED
                || state == SlowConsumerGovernor.ConsumerState.UNHEALTHY) {
            teardownHook.accept(ErrorCode.QUARANTINED, "slow-consumer policy: " + state
                    + " (" + event.reason() + ", cursor=" + event.cursor()
                    + ", lastAckedSeq=" + event.lastAckedSeq() + ")");
        }
    }


    /**
     * Drives the session - drain inbound commands, sweep the shard cores, feed the governor, run the
     * revocation poll, back off when idle - until {@code alive} goes false or any core reaches
     * {@code CLOSED}. Requests a teardown in its {@code finally} (idempotent on the transport side).
     * Runs on the transport's dedicated session thread.
     *
     * @param alive liveness gate composed by the transport (connection alive AND server running)
     */
    public void runSessionLoop(BooleanSupplier alive) {
        long idleParkNanos = 0;
        try {
            while (alive.getAsBoolean()) {
                // Drain inbound session commands FIRST so every core/registry mutation happens on
                // THIS thread (single-writer; neither is thread-safe). A posted command is progress.
                boolean drainedCommand = drainInboundCommands();

                int beforeDepth = aggregateInFlight();
                long beforeCursor = aggregateCursor();
                basesProgressed = false;
                long nowMillis = clock.currentTimeMillis();
                sweep(nowMillis);
                if (anyCoreClosed()) {
                    return;
                }

                // Governor feed: ack progress, queue-pressure EDGES, and the <= 1 Hz time-driven
                // evaluation while warned - all edge/cadence-gated, never per-frame. Aggregated across
                // the shard cores (Σ in-flight; Σ acked as the connection-level progress signal); at
                // N=1 these reduce to the single core, byte-identical.
                String id = governorIdentity;
                if (id != null && alive.getAsBoolean()) {
                    long acked = aggregateAcked();
                    if (acked > lastAckSeen) {
                        lastAckSeen = acked;
                        governor.onAckProgress(id, aggregateCursor(), acked, nowMillis);
                    }
                    boolean above = warnThreshold > 0 && aggregateInFlight() >= warnThreshold;
                    if (above != aboveWarn) {
                        aboveWarn = above;
                        governor.onQueuePressure(id, above, aggregateCursor(), acked, nowMillis);
                    }
                    if (above && nowMillis >= nextGovernorEvalMillis) {
                        nextGovernorEvalMillis = nowMillis + governorEvalCadenceMs;
                        governor.evaluate(id, nowMillis);
                    }
                }

                maybeReauthorizeWatches();

                boolean madeProgress = drainedCommand || basesProgressed
                        || aggregateCursor() != beforeCursor
                        || aggregateInFlight() != beforeDepth;
                if (madeProgress) {
                    idleParkNanos = 0;
                } else {
                    long capNanos = config.idlePollMs() * 1_000_000L;
                    idleParkNanos = Math.min(capNanos,
                            idleParkNanos == 0 ? 100_000L : idleParkNanos * 2);
                    LockSupport.parkNanos(idleParkNanos);
                }
            }
        } finally {
            teardownHook.accept(ErrorCode.SERVER_SHUTDOWN, "session ended");
        }
    }

    /**
     * Sweeps the shard cores in ascending-gid order on the session thread - the single-writer
     * discipline that lets the N cores + the shared registry stay lock-free ({@code readSince} is
     * lock-free multi-reader). Resets the per-sweep demotion-report flags first; after the cores, sends
     * this sweep's share of the bookmarks the live watches are due. Stops at the first
     * core that reaches {@code CLOSED} (a terminal, e.g. GAP_UNRECOVERABLE, already surfaced its
     * per-watch cancels via that shard's decorator); {@link #runSessionLoop} then tears the connection
     * down. Package-private: the deterministic test seam (a test acting as the session thread drains
     * commands, then calls this).
     */
    void sweep(long nowMillis) {
        sweepNowMillis = nowMillis;
        distressReportedThisSweep = false;
        gapReportedThisSweep = false;
        flushControl();
        for (int g : allGids) {
            FanOutSessionCore core = cores.get(g);
            if (core == null) {
                continue; // not materialized (a legacy connection drives only the primary core)
            }
            WatchMultiplexSink sink = sinks.get(g);
            // A base owed to a watch is sent while the drain is between catch-ups, and the shard is not drained
            // until it is on the wire: it is taken at or past the drained cursor, so nothing falls between the
            // base and the commits that follow it. A core mid catch-up finishes first, as its cutover jumps; the
            // core holds its drain while a base is owed, so the bases go out on the next sweep, before it drains.
            if (sink.basesOwed() && core.state() == FanOutSessionCore.SessionState.STREAMING) {
                WatchMultiplexSink.BaseFlush f = sink.flushBases(core.cursor(), replaySources.get(g),
                        Math.min(config.snapshotChunkBytes(), EdgeFrameCodec.MAX_SNAPSHOT_CHUNK_BYTES));
                if (sink.flushedBaseSeq() >= 0) {
                    core.baseSent(sink.flushedBaseSeq(), nowMillis);
                }
                basesProgressed |= f != WatchMultiplexSink.BaseFlush.BLOCKED;
                if (f != WatchMultiplexSink.BaseFlush.DONE) {
                    continue;
                }
            }
            core.tick(nowMillis);
            if (core.state() == FanOutSessionCore.SessionState.CLOSED) {
                return;
            }
        }
        emitDueBookmarks(nowMillis);
        maybeEmitSignedProgress(nowMillis);
        checkStalledReader(nowMillis);
    }

    /**
     * W8-4c: every {@link #signedProgressIntervalMs}, sends the full_chain_verify watch one signed progress statement
     * per covered shard, idle or not. {@code latestSeq} is the shard's DRAINED cursor - every delta up to it was
     * already offered to the transport ahead of this frame, so it never claims a commit the watch has not been sent
     * (the W5-7 no-silent-gap clamp). A shard mid catch-up is skipped until its snapshot is fully on the wire. The
     * statement is bound to the watch_id, which the driver picked at random as its client nonce.
     */
    private void maybeEmitSignedProgress(long nowMillis) {
        if (!fullChainConnection || chainSigner == null || nowMillis < nextSignedProgressMillis) {
            return;
        }
        WatchRegistry.WatchEntry entry = null;
        for (WatchRegistry.WatchEntry e : watchRegistry.liveEntries()) {
            entry = e;
        }
        if (entry == null || (entry.flags() & EdgeFrame.WATCH_FLAG_SIGNED_PROGRESS) == 0) {
            return;
        }
        boolean sent = false;
        for (int g : entry.coveredGids()) {
            FanOutSessionCore core = cores.get(g);
            if (core == null || core.state() != FanOutSessionCore.SessionState.STREAMING) {
                continue;
            }
            long latest = Math.max(0L, core.cursor());
            long epoch = signingEpochAt(g, latest);
            byte[] sig;
            try {
                sig = chainSigner.sign(ChainAttestation.SignedProgress.signingPayload(g, topologyEpoch, latest, epoch,
                        nowMillis, entry.watchId()));
            } catch (java.security.GeneralSecurityException | RuntimeException e) {
                LOG.warning("signed progress not sent for shard " + g + ": " + e.getMessage());
                continue;
            }
            byte[] body = new ChainAttestation.SignedProgress(latest, epoch, nowMillis, sig).encodeValue();
            if (!dataSink.offer(new EdgeFrame.WatchSnapshotChunk(entry.watchId(), g,
                    ChainAttestation.PROGRESS_CHUNK_INDEX, body))) {
                break; // backpressure: the next round retries; staleness is the driver's to judge
            }
            sent = true;
        }
        if (sent) {
            // A round in which every shard was mid catch-up is retried on the next sweep, not an interval later.
            nextSignedProgressMillis = nowMillis + signedProgressIntervalMs;
        }
    }

    private int aggregateInFlight() {
        int sum = 0;
        for (FanOutSessionCore core : cores.values()) {
            sum += core.inFlightFrames();
        }
        return sum;
    }

    private long aggregateCursor() {
        long sum = 0;
        for (FanOutSessionCore core : cores.values()) {
            sum += core.cursor();
        }
        return sum;
    }

    private long aggregateAcked() {
        long sum = 0;
        for (FanOutSessionCore core : cores.values()) {
            sum += core.lastAckedSeq();
        }
        return sum;
    }

    private boolean anyCoreClosed() {
        for (FanOutSessionCore core : cores.values()) {
            if (core.state() == FanOutSessionCore.SessionState.CLOSED) {
                return true;
            }
        }
        return false;
    }

    /**
     * Drains every queued inbound command onto the calling (session) thread. The session loop's first
     * step; also the deterministic test seam (a test acting as the session thread calls this, then
     * {@link #sweep(long)}, to advance without spinning up the real loop thread).
     *
     * @return true iff at least one command ran (the loop's progress signal)
     */
    boolean drainInboundCommands() {
        boolean drained = false;
        Runnable cmd;
        while ((cmd = sessionCommands.poll()) != null) {
            cmd.run();
            drained = true;
        }
        return drained;
    }
}
