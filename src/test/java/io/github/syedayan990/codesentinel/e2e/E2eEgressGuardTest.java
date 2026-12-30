package io.github.syedayan990.codesentinel.e2e;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.UnknownHostException;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Phase 1E-B1 / 1E-B1.1: the outbound network guard (connections and name resolution).
 *
 * <p>The policy and gate tests are pure. The live tests instrument the JDK and Netty classes of THIS test JVM, so they
 * run only on request ({@code -Dcodesentinel.e2e.guard-selftest=true}) to keep the default suite's JVM unmodified.
 * They never contact a non-loopback host or a development service: refused connections target the loopback sentinel
 * 127.0.0.77, refused names are probed with "localhost" (answered locally by the OS if a hook were missing), and the
 * allowed-path checks use a server this test binds itself on 127.0.0.1 / ::1.
 */
class E2eEgressGuardTest {

    static final String LIVE = "codesentinel.e2e.guard-selftest";

    static InetSocketAddress at(String ip, int port) throws Exception {
        return new InetSocketAddress(InetAddress.getByName(ip), port);
    }

    @AfterEach
    void disarmAfterEach() {
        E2eEgressGate.policy = null;                         // app-loader copy used by the pure tests
        E2eEgressGuard.disarm();                             // bootstrap copy used by the live tests
    }

    @AfterAll
    static void disarm() {
        E2eEgressGuard.disarm();
    }

    // ------------------------------------------------------------------ pure

    @Test
    void thePolicyAllowsOnlyRegisteredPortsOn127001AndIpv6Loopback() throws Exception {
        E2eEgressPolicy policy = new E2eEgressPolicy().allowPort(15432).allowPort(16379).allowPort(50001);
        assertThat(policy.test(at("127.0.0.1", 15432))).isTrue();
        assertThat(policy.test(at("::1", 16379))).isTrue();
        assertThat(policy.test(at("127.0.0.1", 50001))).isTrue();
        // development services on loopback are refused because their ports are not registered
        assertThat(policy.test(at("127.0.0.1", 5432))).as("dev PostgreSQL").isFalse();
        assertThat(policy.test(at("127.0.0.1", 6380))).as("application Redis").isFalse();
        assertThat(policy.test(at("127.0.0.1", 6379))).as("default Redis").isFalse();
        assertThat(policy.test(at("127.0.0.1", 8081))).as("dev management port").isFalse();
        assertThat(policy.test(at("127.0.0.1", 53))).as("a local DNS resolver").isFalse();
        // other loopback addresses (the sentinel) and every external address are refused, whatever the port
        assertThat(policy.test(at(E2eEgressGuard.SENTINEL, 15432))).isFalse();
        for (String external : new String[]{"203.0.113.7", "140.82.112.6", "10.0.0.1", "192.168.1.1", "0.0.0.0", "2001:db8::1", "::"}) {
            assertThat(policy.test(at(external, 443))).as(external).isFalse();
        }
        assertThat(policy.test(InetSocketAddress.createUnresolved("api.openai.com", 443))).isFalse();
        assertThat(policy.test(InetSocketAddress.createUnresolved("localhost", 15432))).as("unresolved names fail closed").isFalse();
        assertThat(policy.test(null)).isFalse();
        assertThatThrownBy(() -> policy.allowPort(0)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theGateRefusesWhatThePolicyRefusesAndRecordsOnlyTheAddress() throws Exception {
        E2eEgressGate.policy = new E2eEgressPolicy().allowPort(15432);
        E2eEgressGate.check(new Object[]{at("127.0.0.1", 15432), 1000});
        assertThatThrownBy(() -> E2eEgressGate.check(new Object[]{at("203.0.113.7", 443), 1000}))
                .isInstanceOf(java.net.ConnectException.class).hasMessageContaining("203.0.113.7:443");
        assertThatThrownBy(() -> E2eEgressGate.check(new Object[]{"api.github.com", 443}))
                .hasMessageContaining("api.github.com:443");
        assertThatThrownBy(() -> E2eEgressGate.check(new Object[]{InetAddress.getByName("127.0.0.1"), 5432}))
                .hasMessageContaining("127.0.0.1:5432");
        E2eEgressGate.policy = target -> {
            throw new IllegalStateException("broken policy");
        };
        assertThatThrownBy(() -> E2eEgressGate.check(new Object[]{at("127.0.0.1", 15432)})).as("fails closed")
                .isInstanceOf(java.net.ConnectException.class);
        assertThat(E2eEgressGate.violations).contains("203.0.113.7:443", "api.github.com:443", "127.0.0.1:5432");
    }

    @Test
    void whileArmedOnlyNumericLoopbackLiteralsMayBeResolved() {
        E2eEgressGate.policy = new E2eEgressPolicy();
        for (String allowed : new String[]{"127.0.0.1", "::1", "[::1]", "0:0:0:0:0:0:0:1"}) {
            assertThatCode(() -> E2eEgressGate.checkHostname(allowed)).as(allowed).doesNotThrowAnyException();
        }
        for (String refused : new String[]{"localhost", "LOCALHOST", "localhost.", "api.openai.com", "api.github.com",
                "github.invalid", "127.0.0.1.nip.io", "127.1", "0x7f000001", "203.0.113.7", "10.0.0.1", "127.0.0.2", "", "wpad",
                "host\u0000name"}) {
            assertThatThrownBy(() -> E2eEgressGate.checkHostname(refused)).as(refused)
                    .isInstanceOf(UnknownHostException.class).hasMessageContaining(E2eEgressGate.RESOLUTION_MESSAGE.strip());
        }
        assertThatThrownBy(() -> E2eEgressGate.checkHostname(null)).isInstanceOf(UnknownHostException.class);
        assertThatThrownBy(E2eEgressGate::refuseReverseLookup).isInstanceOf(UnknownHostException.class);
        assertThatThrownBy(E2eEgressGate::refuseDnsQuery).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(E2eEgressGate::refuseReachabilityProbe).isInstanceOf(java.net.ConnectException.class);
        assertThat(E2eEgressGate.resolutionRefusals).contains("name localhost", "name api.openai.com", "reverse lookup",
                "raw DNS query", "reachability probe", "name host?name");
    }

    @Test
    void disarmedTheResolutionGateIsAPassThrough() {
        E2eEgressGate.policy = null;
        assertThatCode(() -> E2eEgressGate.checkHostname("localhost")).doesNotThrowAnyException();
        assertThatCode(E2eEgressGate::refuseReverseLookup).doesNotThrowAnyException();
        assertThatCode(E2eEgressGate::refuseDnsQuery).doesNotThrowAnyException();
        assertThatCode(E2eEgressGate::refuseReachabilityProbe).doesNotThrowAnyException();
    }

    @Test
    void aFailedSelfTestRefusesToContinue() {
        assertThatThrownBy(() -> E2eEgressGuard.requireSelfTestPassed(Map.of("DNS: OkHttp to a host name", "NOT BLOCKED at resolution")))
                .hasMessageContaining("refusing to continue").hasMessageContaining("OkHttp");
    }

    // ------------------------------------------------------------------ live (explicit opt-in)

    @Test
    @EnabledIfSystemProperty(named = LIVE, matches = "true")
    void everyRequiredJdkAndNettyTargetIsInstrumented() {
        E2eEgressGuard.install();
        assertThat(E2eEgressGuard.transformedTypes()).containsAll(E2eEgressGuard.REQUIRED_TARGETS);
    }

    @Test
    @EnabledIfSystemProperty(named = LIVE, matches = "true")
    void everyTransportAndEveryResolutionPathIsBlocked() throws Exception {
        E2eEgressGuard.install();
        try (ServerSocket local = new ServerSocket(0, 1, InetAddress.getByAddress(new byte[]{127, 0, 0, 1}))) {
            E2eEgressGuard.arm(new E2eEgressPolicy().allowPort(local.getLocalPort()));
            int violationsBefore = E2eEgressGuard.violations().size();
            Map<String, String> results = E2eEgressGuard.selfTest();
            assertThat(results).hasSize(21).allSatisfy((path, outcome) -> assertThat(outcome).as(path).isEqualTo("BLOCKED"));
            E2eEgressGuard.requireSelfTestPassed(results);
            var recorded = E2eEgressGuard.violations();
            assertThat(recorded.subList(violationsBefore, recorded.size()))
                    .as("only the loopback sentinel, or a refused name left UNRESOLVED (never looked up), reaches the socket gate")
                    .isNotEmpty().allMatch(v -> v.startsWith(E2eEgressGuard.SENTINEL + ":") || v.startsWith(E2eEgressGuard.NAME_PROBE + ":"));
        }
    }

    @Test
    @EnabledIfSystemProperty(named = LIVE, matches = "true")
    void aHostNameIsRefusedBeforeAnyResolverOrDnsQueryRuns() throws Exception {
        E2eEgressGuard.install();
        E2eEgressGuard.arm(new E2eEgressPolicy());
        E2eEgressGuard.clearJdkNameCache();                 // no answer remembered from another test
        // JDK: refused at the resolver entry, so InetAddress reports the gate's refusal (not an OS lookup result)
        int refusals = E2eEgressGuard.resolutionRefusals().size();
        assertThatThrownBy(() -> InetAddress.getByName("localhost")).isInstanceOf(UnknownHostException.class)
                .hasMessageContaining(E2eEgressGate.RESOLUTION_MESSAGE.strip());
        assertThat(E2eEgressGuard.resolutionRefusals().subList(refusals, E2eEgressGuard.resolutionRefusals().size())).contains("name localhost");
        // Netty's own DNS client: refused at doResolve, before any UDP query (no new connection violation at all)
        int violations = E2eEgressGuard.violations().size();
        assertThatThrownBy(() -> E2eNettyProbe.resolveWithDnsResolver("e2e-egress-probe.invalid"))
                .hasMessageContaining(E2eEgressGate.RESOLUTION_MESSAGE.strip());
        assertThatThrownBy(() -> E2eNettyProbe.rawQuery("e2e-egress-probe.invalid"))
                .hasMessageContaining(E2eEgressGate.RESOLUTION_MESSAGE.strip());
        assertThat(E2eEgressGuard.violations()).as("no DNS packet was even attempted").hasSize(violations);
        assertThat(E2eEgressGuard.resolutionRefusals()).contains("name e2e-egress-probe.invalid", "raw DNS query");
    }

    @Test
    @EnabledIfSystemProperty(named = LIVE, matches = "true")
    void numericLoopbackStillWorksThroughEveryClient() throws Exception {
        E2eEgressGuard.install();
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getByAddress(new byte[]{127, 0, 0, 1}), 0), 0);
        server.createContext("/", ex -> {
            ex.sendResponseHeaders(204, -1);
            ex.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            E2eEgressGuard.arm(new E2eEgressPolicy().allowPort(port));
            String url = "http://127.0.0.1:" + port + "/";
            assertThat(InetAddress.getByName("127.0.0.1").isLoopbackAddress()).isTrue();
            assertThat(InetAddress.getByName("::1").isLoopbackAddress()).isTrue();
            assertThat(E2eNettyProbe.resolveWithDnsResolver("127.0.0.1").getHostAddress()).isEqualTo("127.0.0.1");
            assertThat(E2eNettyProbe.resolveWithDefaultResolver("127.0.0.1").getHostAddress()).isEqualTo("127.0.0.1");
            var c = (java.net.HttpURLConnection) java.net.URI.create(url).toURL().openConnection();
            assertThat(c.getResponseCode()).as("HttpURLConnection").isEqualTo(204);
            c.disconnect();
            try (var client = java.net.http.HttpClient.newHttpClient()) {
                assertThat(client.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(url)).build(),
                        java.net.http.HttpResponse.BodyHandlers.discarding()).statusCode()).as("JDK HttpClient").isEqualTo(204);
            }
            assertThat(E2eEgressGuard.okHttp(url)).as("OkHttp").isEqualTo(204);
            assertThat(E2eEgressGuard.reactorNetty(url)).as("Reactor Netty").isEqualTo(204);
        } finally {
            server.stop(0);
        }
        // IPv6 loopback, where the machine supports it
        ServerSocket v6;
        try {
            v6 = new ServerSocket(0, 1, InetAddress.getByName("::1"));
        } catch (IOException e) {
            Assumptions.abort("IPv6 loopback not available: " + e.getMessage());
            return;
        }
        try (v6; Socket s = new Socket()) {
            E2eEgressGuard.arm(new E2eEgressPolicy().allowPort(v6.getLocalPort()));
            s.connect(new InetSocketAddress(InetAddress.getByName("::1"), v6.getLocalPort()), 2000);
            assertThat(s.isConnected()).as("::1").isTrue();
        }
    }

    @Test
    @EnabledIfSystemProperty(named = LIVE, matches = "true")
    void unregisteredLoopbackPortsRemainBlocked() throws Exception {
        E2eEgressGuard.install();
        InetAddress loopback = InetAddress.getByAddress(new byte[]{127, 0, 0, 1});
        try (ServerSocket allowed = new ServerSocket(0, 1, loopback); ServerSocket unregistered = new ServerSocket(0, 1, loopback)) {
            E2eEgressGuard.arm(new E2eEgressPolicy().allowPort(allowed.getLocalPort()));
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress(loopback, allowed.getLocalPort()), 2000);
                assertThat(s.isConnected()).isTrue();
            }
            try (Socket s = new Socket()) {
                assertThatThrownBy(() -> s.connect(new InetSocketAddress(loopback, unregistered.getLocalPort()), 2000))
                        .hasMessageContaining(E2eEgressGate.MESSAGE.strip());
            }
            assertThat(E2eEgressGuard.violations()).contains("127.0.0.1:" + unregistered.getLocalPort());
        }
    }
}
