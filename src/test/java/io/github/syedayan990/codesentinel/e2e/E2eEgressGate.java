package io.github.syedayan990.codesentinel.e2e;

import java.io.IOException;
import java.net.ConnectException;
import java.net.DatagramPacket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.UnixDomainSocketAddress;
import java.net.UnknownHostException;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Predicate;

/**
 * The connect-time gate of the E2E egress guard. {@link E2eEgressGuard} copies this class's bytes into the
 * BOOTSTRAP class loader and inlines a call to {@link #check(Object[])} at the start of the JDK's own socket
 * entry points ({@code sun.nio.ch.NioSocketImpl.connect}, {@code SocketChannelImpl.connect/blockingConnect},
 * {@code DatagramChannelImpl.connect/send/blockingSend}). Every TCP and UDP transport in the JVM ends there:
 * HttpURLConnection, OkHttp, the JDK HttpClient, Reactor Netty (NIO) and Netty's own DNS resolver (UDP).
 *
 * <p>Phase 1E-B1.1 adds the NAME-RESOLUTION gate. While armed, every host-name lookup is refused before the JDK or
 * Netty can ask a resolver: {@link #checkHostname} at the entry of every {@code InetAddressResolver.lookupByName}
 * (PlatformResolver, HostsFileResolver), of {@code Inet4/Inet6AddressImpl.lookupAllHostAddr(String, LookupPolicy)}
 * (the only callers of the native OS lookups) and of Netty's {@code doResolve/doResolveAll}; {@link #refuseReverseLookup}
 * at every {@code lookupByAddress}; {@link #refuseDnsQuery} at Netty's raw DNS {@code query/resolveAll(DnsQuestion)};
 * {@link #refuseReachabilityProbe} at {@code Inet4/Inet6AddressImpl.isReachable} (native ICMP/echo probes). Only the
 * exact numeric loopback literals are accepted; "localhost" and every other name are refused.
 *
 * <p>It must reference java.base types only, because it lives in the bootstrap loader. A {@code null} policy means
 * disarmed (pass-through); an armed policy refuses every destination it does not accept, before any packet is sent.
 */
public final class E2eEgressGate {

    /** Destination policy; null = disarmed. Set reflectively on the bootstrap copy by {@link E2eEgressGuard}. */
    public static volatile Predicate<InetSocketAddress> policy;

    /** Refused destinations (address:port only; never payloads). */
    public static final ConcurrentLinkedQueue<String> violations = new ConcurrentLinkedQueue<>();

    public static final String MESSAGE = "E2E egress guard blocked a non-allowed destination: ";

    /** Refused name resolutions, reverse lookups, raw DNS queries and reachability probes (names only). */
    public static final ConcurrentLinkedQueue<String> resolutionRefusals = new ConcurrentLinkedQueue<>();

    public static final String RESOLUTION_MESSAGE = "E2E egress guard refused host-name resolution: ";

    /** The only strings a resolver may be asked for while armed: numeric loopback literals. */
    static final Set<String> LOOPBACK_LITERALS = Set.of("127.0.0.1", "::1", "[::1]", "0:0:0:0:0:0:0:1");

    public static boolean armed() {
        return policy != null;
    }

    /** Refuses any host name that is not a numeric loopback literal, before a resolver is consulted. */
    public static void checkHostname(String host) throws UnknownHostException {
        if (policy == null) {
            return;
        }
        if (host != null && LOOPBACK_LITERALS.contains(host)) {
            return;
        }
        String shown = describe(host);
        refused("name " + shown);
        throw new UnknownHostException(RESOLUTION_MESSAGE + shown);
    }

    /** Reverse lookups (address to name) are refused; InetAddress.getHostName() then falls back to the literal. */
    public static void refuseReverseLookup() throws UnknownHostException {
        if (policy == null) {
            return;
        }
        refused("reverse lookup");
        throw new UnknownHostException(RESOLUTION_MESSAGE + "reverse lookup");
    }

    /** Netty's raw DNS protocol entry points (query / resolveAll(DnsQuestion)) are never needed by the harness. */
    public static void refuseDnsQuery() {
        if (policy == null) {
            return;
        }
        refused("raw DNS query");
        throw new IllegalStateException(RESOLUTION_MESSAGE + "raw DNS query");
    }

    /** InetAddress.isReachable sends ICMP or TCP echo probes from native code: refused while armed. */
    public static void refuseReachabilityProbe() throws IOException {
        if (policy == null) {
            return;
        }
        refused("reachability probe");
        throw new ConnectException(MESSAGE + "reachability probe");
    }

    private static void refused(String what) {
        if (resolutionRefusals.size() < 1000) {
            resolutionRefusals.add(what);
        }
    }

    private static String describe(String host) {
        if (host == null) {
            return "<null>";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < host.length() && i < 253; i++) {
            char c = host.charAt(i);
            sb.append(c < 0x20 || c == 0x7f ? '?' : c);
        }
        return sb.toString();
    }

    private E2eEgressGate() {
    }

    public static void check(Object[] args) throws IOException {
        Predicate<InetSocketAddress> p = policy;
        if (p == null || args == null) {
            return;
        }
        InetSocketAddress target = null;
        String host = null;
        int port = 0;
        for (Object a : args) {
            if (a instanceof UnixDomainSocketAddress) {
                return;                                          // local IPC, not network
            } else if (a instanceof InetSocketAddress isa) {
                target = isa;
            } else if (a instanceof DatagramPacket dp) {
                SocketAddress sa = dp.getSocketAddress();
                if (sa instanceof InetSocketAddress isa) {
                    target = isa;
                }
            } else if (a instanceof InetAddress ia) {
                target = new InetSocketAddress(ia, 0);
            } else if (a instanceof String s) {
                host = s;
            } else if (a instanceof Integer i) {
                port = i;
            }
        }
        if (target == null && host != null) {
            target = InetSocketAddress.createUnresolved(host, Math.max(0, Math.min(65535, port)));
        } else if (target != null && target.getPort() == 0 && port > 0 && port <= 65535 && target.getAddress() != null) {
            target = new InetSocketAddress(target.getAddress(), port);
        }
        if (target == null) {
            return;                                              // e.g. a connected datagram send: checked at connect()
        }
        boolean allowed;
        try {
            allowed = p.test(target);
        } catch (RuntimeException e) {
            allowed = false;                                     // fail closed
        }
        if (!allowed) {
            String where = (target.isUnresolved() ? target.getHostString() : target.getAddress().getHostAddress())
                    + ":" + target.getPort();
            if (violations.size() < 1000) {
                violations.add(where);
            }
            throw new ConnectException(MESSAGE + where);
        }
    }
}
