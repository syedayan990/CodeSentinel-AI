package in.CodeSentinel.CodeSentinel_AI.e2e;

import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.handler.codec.dns.DefaultDnsQuestion;
import io.netty.handler.codec.dns.DnsRecordType;
import io.netty.resolver.DefaultNameResolver;
import io.netty.resolver.dns.DnsNameResolver;
import io.netty.resolver.dns.DnsNameResolverBuilder;
import io.netty.resolver.dns.SingletonDnsServerAddressStreamProvider;
import io.netty.util.concurrent.Future;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.concurrent.TimeUnit;

/**
 * Netty resolution probes for the egress self-test. The DNS resolver is deliberately configured so that even a missing
 * hook could not reach a real DNS server: its only name server is the loopback sentinel 127.0.0.77:53 (refused by
 * the UDP gate as well) and its hosts-file lookup is disabled, so the DNS client path itself is exercised.
 */
final class E2eNettyProbe {

    private E2eNettyProbe() {
    }

    /** Resolves through Netty's own DNS client (the resolver Reactor Netty uses by default). */
    static InetAddress resolveWithDnsResolver(String name) throws Exception {
        EventLoopGroup group = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        try (DnsNameResolver resolver = dnsResolver(group)) {
            return await(resolver.resolve(name));
        } finally {
            group.shutdownGracefully(0, 1, TimeUnit.SECONDS);
        }
    }

    /** A raw DNS protocol query, bypassing name parsing entirely. */
    static Object rawQuery(String name) throws Exception {
        EventLoopGroup group = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        try (DnsNameResolver resolver = dnsResolver(group)) {
            return await(resolver.query(new DefaultDnsQuestion(name, DnsRecordType.A)));
        } finally {
            group.shutdownGracefully(0, 1, TimeUnit.SECONDS);
        }
    }

    /** Resolves through Netty's InetAddress-backed resolver. */
    static InetAddress resolveWithDefaultResolver(String name) throws Exception {
        EventLoopGroup group = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        try {
            return await(new DefaultNameResolver(group.next()).resolve(name));
        } finally {
            group.shutdownGracefully(0, 1, TimeUnit.SECONDS);
        }
    }

    @SuppressWarnings("deprecation")
    private static DnsNameResolver dnsResolver(EventLoopGroup group) {
        InetSocketAddress sentinel = new InetSocketAddress(E2eEgressGuard.loopbackSentinel(), 53);
        return new DnsNameResolverBuilder(group.next())
                .datagramChannelType(NioDatagramChannel.class)
                .nameServerProvider(new SingletonDnsServerAddressStreamProvider(sentinel))
                .hostsFileEntriesResolver((host, types) -> null)
                .queryTimeoutMillis(1000)
                .maxQueriesPerResolve(1)
                .build();
    }

    private static <T> T await(Future<T> future) throws Exception {
        if (!future.await(5, TimeUnit.SECONDS)) {
            throw new IllegalStateException("Netty probe timed out");
        }
        if (!future.isSuccess()) {
            Throwable cause = future.cause();
            throw cause instanceof Exception e ? e : new IllegalStateException(cause);
        }
        return future.getNow();
    }
}
