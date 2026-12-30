package io.github.syedayan990.codesentinel.e2e;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/**
 * The E2E destination allow-list: a connection is allowed only to 127.0.0.1 or ::1 AND only to a port the harness
 * registered (the E2E PostgreSQL, the E2E Redis, the fakes, the inspection server). Everything else is refused,
 * including other loopback addresses (127.0.0.77 is the self-test sentinel), loopback ports that belong to the
 * development services (5432, 6380, ...), unresolved host names and every non-loopback address.
 */
public final class E2eEgressPolicy implements Predicate<InetSocketAddress> {

    private final Set<Integer> allowedPorts = ConcurrentHashMap.newKeySet();

    public E2eEgressPolicy allowPort(int port) {
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("port out of range");
        }
        allowedPorts.add(port);
        return this;
    }

    public Set<Integer> allowedPorts() {
        return Set.copyOf(allowedPorts);
    }

    @Override
    public boolean test(InetSocketAddress target) {
        if (target == null || target.isUnresolved()) {
            return false;
        }
        return isPermittedLoopback(target.getAddress()) && allowedPorts.contains(target.getPort());
    }

    static boolean isPermittedLoopback(InetAddress address) {
        if (address instanceof Inet4Address v4) {
            byte[] b = v4.getAddress();
            return b[0] == 127 && b[1] == 0 && b[2] == 0 && b[3] == 1;
        }
        if (address instanceof Inet6Address v6) {
            return v6.isLoopbackAddress();
        }
        return false;
    }
}
