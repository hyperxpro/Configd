package io.configd.netty;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.net.spi.InetAddressResolver;
import java.net.spi.InetAddressResolverProvider;
import java.util.stream.Stream;

/**
 * Test-only resolver for {@link NettyRaftConnectorDnsTest}: a name ending in {@value #SLOW_SUFFIX} takes
 * {@value #SLOW_MS} ms to fail, as a lookup against a resolver that does not answer does. Every other name goes to the
 * JDK's built-in resolver unchanged.
 */
public final class NettySlowDnsResolverProvider extends InetAddressResolverProvider {

    static final String SLOW_SUFFIX = ".netty-slow.invalid";
    static final long SLOW_MS = 10_000L;

    @Override
    public InetAddressResolver get(Configuration configuration) {
        InetAddressResolver builtin = configuration.builtinResolver();
        return new InetAddressResolver() {
            @Override
            public Stream<InetAddress> lookupByName(String host, LookupPolicy lookupPolicy)
                    throws UnknownHostException {
                if (host.endsWith(SLOW_SUFFIX)) {
                    try {
                        Thread.sleep(SLOW_MS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    throw new UnknownHostException(host + ": the resolver did not answer");
                }
                return builtin.lookupByName(host, lookupPolicy);
            }

            @Override
            public String lookupByAddress(byte[] addr) throws UnknownHostException {
                return builtin.lookupByAddress(addr);
            }
        };
    }

    @Override
    public String name() {
        return "configd-netty-slow-dns";
    }
}
