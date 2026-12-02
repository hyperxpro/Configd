package io.configd.transport;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.net.spi.InetAddressResolver;
import java.net.spi.InetAddressResolverProvider;
import java.security.Security;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/**
 * Test-only resolver for {@link Verify15RaftConnectorDnsFindingTest}: a name ending in {@value #SLOW_SUFFIX} takes
 * {@value #SLOW_MS} ms to fail, as a lookup against a resolver that does not answer does; one ending in
 * {@value #FAST_SUFFIX} fails at once, as an NXDOMAIN does. Every other name goes to the JDK's built-in resolver
 * unchanged.
 * <p>
 * A name a test maps with {@link #map} resolves to the address mapped last. The JVM caches a successful lookup for 30 s
 * by default ({@code networkaddress.cache.ttl}), which would hide a name the test moves; this provider is loaded by the
 * JVM's first lookup, before the cache policy is read, and turns the positive cache off for the test JVM. The negative
 * cache is left as it is.
 */
public final class Verify15SlowDnsResolverProvider extends InetAddressResolverProvider {

    static {
        Security.setProperty("networkaddress.cache.ttl", "0");
    }

    private static final Map<String, InetAddress> MAPPED = new ConcurrentHashMap<>();

    /** Resolves {@code name} to {@code address} from now on. */
    static void map(String name, InetAddress address) {
        FAILING.remove(name);
        MAPPED.put(name, address);
    }

    private static final java.util.Set<String> FAILING = ConcurrentHashMap.newKeySet();

    /** Round 16: {@code name} fails at once (a resolver that answers SERVFAIL) until it is {@link #map mapped}. */
    static void fail(String name) {
        MAPPED.remove(name);
        FAILING.add(name);
    }

    private static final Map<String, Long> DELAYED = new ConcurrentHashMap<>();

    /** Round 16: each lookup of {@code name} takes {@code ms} before it answers as mapped. */
    static void delay(String name, long ms) {
        DELAYED.put(name, ms);
    }

    /** Round 16: the thread of each lookup, in order, as {@code name@thread@t=nanoTime}. */
    static final java.util.List<String> LOOKUP_THREADS = new java.util.concurrent.CopyOnWriteArrayList<>();

    static final String SLOW_SUFFIX = ".v15-slow.invalid";
    static final String FAST_SUFFIX = ".v15-fast.invalid";
    static final long SLOW_MS = 10_000L;

    @Override
    public InetAddressResolver get(Configuration configuration) {
        InetAddressResolver builtin = configuration.builtinResolver();
        return new InetAddressResolver() {
            @Override
            public Stream<InetAddress> lookupByName(String host, LookupPolicy lookupPolicy)
                    throws UnknownHostException {
                Thread t = Thread.currentThread();
                LOOKUP_THREADS.add(host + "@" + (t.isVirtual() ? "virtual:" : "platform:") + t.getName() + "@t="
                        + System.nanoTime());
                Long delayMs = DELAYED.get(host);
                if (delayMs != null) {
                    try {
                        Thread.sleep(delayMs);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                if (FAILING.contains(host)) {
                    throw new UnknownHostException(host + ": the resolver failed (round-16 flap)");
                }
                if (host.endsWith(SLOW_SUFFIX)) {
                    try {
                        Thread.sleep(SLOW_MS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    throw new UnknownHostException(host + ": the resolver did not answer");
                }
                if (host.endsWith(FAST_SUFFIX)) {
                    throw new UnknownHostException(host + ": no such name");
                }
                InetAddress mapped = MAPPED.get(host);
                if (mapped != null) {
                    return Stream.of(InetAddress.getByAddress(host, mapped.getAddress()));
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
        return "configd-verify15-slow-dns";
    }
}
