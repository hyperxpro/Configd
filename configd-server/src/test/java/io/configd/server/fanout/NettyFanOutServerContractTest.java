package io.configd.server.fanout;

import io.configd.common.Clock;
import io.configd.distribution.CommitNotificationSource;
import io.configd.distribution.ReplaySource;
import io.configd.distribution.fanout.FanOutConfig;
import io.configd.distribution.fanout.SlowConsumerGovernor;
import io.configd.transport.TlsManager;

import java.net.InetSocketAddress;

class NettyFanOutServerContractTest extends AbstractFanOutServerContract {

    @Override
    protected FanOutEndpoint newServer(InetSocketAddress bind, TlsManager tls,
                                       CommitNotificationSource source, ReplaySource replay,
                                       FanOutConfig config, int queueFrames, int maxSessions,
                                       SlowConsumerGovernor governor,
                                       RegistryFanOutSessionMetrics metrics, Clock clock) {
        return new NettyFanOutServer(bind, tls, source, replay, config, queueFrames, maxSessions,
                governor, metrics, clock);
    }

    @Override
    protected long bytesWrittenToClients(FanOutEndpoint endpoint) {
        return ((NettyFanOutServer) endpoint).bytesWrittenToClients();
    }
}
