package io.github.syedayan990.codesentinel.e2e;

import net.bytebuddy.agent.ByteBuddyAgent;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.dynamic.ClassFileLocator;
import net.bytebuddy.dynamic.DynamicType;
import net.bytebuddy.dynamic.loading.ClassInjector;
import net.bytebuddy.utility.JavaModule;

import java.io.IOException;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Field;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

import static net.bytebuddy.matcher.ElementMatchers.hasSuperType;
import static net.bytebuddy.matcher.ElementMatchers.isAbstract;
import static net.bytebuddy.matcher.ElementMatchers.isInterface;
import static net.bytebuddy.matcher.ElementMatchers.isNative;
import static net.bytebuddy.matcher.ElementMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.none;
import static net.bytebuddy.matcher.ElementMatchers.not;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;

/**
 * Installs the JVM-wide outbound network guard for the E2E harness (test classpath only; Byte Buddy and the Byte
 * Buddy agent are existing test dependencies via Mockito).
 *
 * <p><b>Connections.</b> Every TCP and UDP transport ends in the JDK socket layer, so {@link E2eEgressGate#check} is
 * inlined at the start of {@code sun.nio.ch.NioSocketImpl.connect} (java.net.Socket: HttpURLConnection, OkHttp, JDBC),
 * {@code SocketChannelImpl.connect/blockingConnect} (NIO: Reactor Netty, Lettuce, the JDK HttpClient) and
 * {@code DatagramChannelImpl.connect/send/blockingSend} (UDP, including Netty's DNS client).
 *
 * <p><b>Name resolution (Phase 1E-B1.1).</b> Audit of the Java 26 runtime (bytecode of 8,246 classes in java.base,
 * java.net.http, jdk.naming.dns, jdk.net, jdk.httpserver): the native OS resolver is reached ONLY through
 * <ul>
 *   <li>{@code Inet4/Inet6AddressImpl.lookupAllHostAddr(String, LookupPolicy)}: the sole callers of the private native
 *       forward lookups; called only by {@code InetAddress$PlatformResolver.lookupByName}</li>
 *   <li>{@code InetAddress$PlatformResolver.lookupByAddress}: the sole caller of the native reverse lookup</li>
 *   <li>{@code Inet4/Inet6AddressImpl.isReachable}: the sole callers of the native reachability probe</li>
 * </ul>
 * InetAddress.getByName/getAllByName/getLocalHost/getCanonicalHostName, InetSocketAddress, HttpURLConnection, the JDK
 * HttpClient and OkHttp's Dns.SYSTEM all reach the resolver through {@code InetAddressResolver} (no third-party
 * resolver provider is on the classpath). Netty resolves names itself ({@code DnsNameResolver}, the default of Reactor
 * Netty) or through InetAddress ({@code DefaultNameResolver}); both funnel into {@code SimpleNameResolver} subclasses'
 * {@code doResolve/doResolveAll(String, ...)}, and raw DNS goes through {@code DnsNameResolver.query/resolveAll(DnsQuestion)}.
 * The gate's checks are inlined at the entry of all of these, so a refused name never reaches a resolver. The entry
 * of {@code InetAddress.getAddressesFromNameService} is hooked as well: it catches a resolver's UnknownHostException
 * and silently substitutes the loopback address for "localhost", which would otherwise be a name shortcut.
 *
 * <p><b>Two gate copies.</b> Touching {@code E2eEgressGate.class} loads an application-loader copy before the
 * bootstrap copy is injected; classes of the application loader (Netty) then link to that copy, JDK classes to the
 * bootstrap one. {@link #arm} therefore arms both, and the refusal lists are read from both.
 *
 * <p><b>Fail closed.</b> {@link #install()} loads every required target class and fails unless each one was
 * transformed without error. {@link #selfTest()} proves the behaviour with LOOPBACK-only probes: the connection
 * sentinel 127.0.0.77, and the name "localhost", which the operating system answers locally, so even a broken hook
 * could not produce an external packet or DNS query.
 */
public final class E2eEgressGuard {

    static final String GATE = "io.github.syedayan990.codesentinel.e2e.E2eEgressGate";
    /** Loopback address that the policy never allows: the connection self-test target. */
    static final String SENTINEL = "127.0.0.77";
    static final int SENTINEL_PORT = 9;
    /** Name probe: refused by the gate; the OS would answer it locally if a hook were missing. */
    static final String NAME_PROBE = "localhost";

    /** Classes that must carry the guard before anything may use the network. */
    static final List<String> REQUIRED_TARGETS = List.of(
            "sun.nio.ch.NioSocketImpl", "sun.nio.ch.SocketChannelImpl", "sun.nio.ch.DatagramChannelImpl",
            "java.net.InetAddress", "java.net.InetAddress$PlatformResolver", "java.net.InetAddress$HostsFileResolver",
            "java.net.Inet4AddressImpl", "java.net.Inet6AddressImpl",
            "io.netty.resolver.DefaultNameResolver", "io.netty.resolver.dns.DnsNameResolver");

    private static volatile Class<?> bootGate;
    private static volatile Instrumentation instrumentation;
    private static volatile boolean javaNetOpened;
    private static final Set<String> transformed = ConcurrentHashMap.newKeySet();
    private static final Map<String, String> errors = new ConcurrentHashMap<>();

    private E2eEgressGuard() {
    }

    // ------------------------------------------------------------------ advice (inlined; refers to the gate by name)

    public static final class GateAdvice {
        private GateAdvice() {
        }

        @Advice.OnMethodEnter
        static void enter(@Advice.AllArguments Object[] args) throws IOException {
            E2eEgressGate.check(args);
        }
    }

    public static final class NameAdvice {
        private NameAdvice() {
        }

        @Advice.OnMethodEnter
        static void enter(@Advice.Argument(0) String host) throws UnknownHostException {
            E2eEgressGate.checkHostname(host);
        }
    }

    public static final class ReverseAdvice {
        private ReverseAdvice() {
        }

        @Advice.OnMethodEnter
        static void enter() throws UnknownHostException {
            E2eEgressGate.refuseReverseLookup();
        }
    }

    public static final class ProbeAdvice {
        private ProbeAdvice() {
        }

        @Advice.OnMethodEnter
        static void enter() throws IOException {
            E2eEgressGate.refuseReachabilityProbe();
        }
    }

    public static final class DnsQueryAdvice {
        private DnsQueryAdvice() {
        }

        @Advice.OnMethodEnter
        static void enter() {
            E2eEgressGate.refuseDnsQuery();
        }
    }

    // ------------------------------------------------------------------ install

    /** Injects the gate into the bootstrap loader and instruments every required target, or fails. Idempotent. */
    public static synchronized void install() {
        if (bootGate != null) {
            return;
        }
        if (Boolean.parseBoolean(System.getProperty("java.net.useSystemProxies", "false"))) {
            throw new IllegalStateException("refusing: java.net.useSystemProxies=true (system proxy auto-detection can fetch PAC files)");
        }
        Instrumentation inst = ByteBuddyAgent.install();
        instrumentation = inst;
        Class<?> gate;
        try {
            byte[] bytes = ClassFileLocator.ForClassLoader.read(E2eEgressGate.class);
            ClassInjector.UsingInstrumentation
                    .of(Files.createTempDirectory("cs-e2e-gate").toFile(), ClassInjector.UsingInstrumentation.Target.BOOTSTRAP, inst)
                    .injectRaw(Map.of(GATE, bytes));
            gate = Class.forName(GATE, true, null);
        } catch (IOException | ClassNotFoundException e) {
            throw new IllegalStateException("could not inject the egress gate into the bootstrap loader", e);
        }
        if (gate.getClassLoader() != null) {
            throw new IllegalStateException("egress gate is not in the bootstrap loader");
        }
        // load (without initialising) every required target first, so retransformation covers it now
        ClassLoader appLoader = E2eEgressGuard.class.getClassLoader();
        for (String name : REQUIRED_TARGETS) {
            try {
                Class.forName(name, false, name.startsWith("io.netty.") ? appLoader : null);
            } catch (ClassNotFoundException e) {
                throw new IllegalStateException("required guard target is missing: " + name, e);
            }
        }
        new AgentBuilder.Default()
                .disableClassFormatChanges()
                .with(AgentBuilder.RedefinitionStrategy.RETRANSFORMATION)
                .with(AgentBuilder.InitializationStrategy.NoOp.INSTANCE)
                .with(AgentBuilder.TypeStrategy.Default.REDEFINE)
                .with(new Recorder())
                .ignore(none())
                // connections
                .type(named("sun.nio.ch.NioSocketImpl").or(named("sun.nio.ch.SocketChannelImpl")).or(named("sun.nio.ch.DatagramChannelImpl")))
                .transform((b, t, l, m, d) -> b.visit(Advice.to(GateAdvice.class)
                        .on(named("connect").or(named("blockingConnect")).or(named("send")).or(named("blockingSend")))))
                // InetAddress: refuse before its "localhost" fallback can substitute the loopback address
                .type(named("java.net.InetAddress"))
                .transform((b, t, l, m, d) -> b.visit(Advice.to(NameAdvice.class)
                        .on(named("getAddressesFromNameService").and(takesArgument(0, String.class)))))
                // JDK resolvers (PlatformResolver, HostsFileResolver, and any InetAddressResolver implementation)
                .type(hasSuperType(named("java.net.spi.InetAddressResolver")).and(not(isInterface())))
                .transform((b, t, l, m, d) -> b
                        .visit(Advice.to(NameAdvice.class).on(named("lookupByName").and(takesArgument(0, String.class)).and(not(isAbstract()))))
                        .visit(Advice.to(ReverseAdvice.class).on(named("lookupByAddress").and(not(isAbstract())))))
                // the only callers of the native OS lookups and reachability probes
                .type(named("java.net.Inet4AddressImpl").or(named("java.net.Inet6AddressImpl")))
                .transform((b, t, l, m, d) -> b
                        .visit(Advice.to(NameAdvice.class).on(named("lookupAllHostAddr").and(not(isNative())).and(takesArgument(0, String.class))))
                        .visit(Advice.to(ProbeAdvice.class).on(named("isReachable").and(not(isNative())))))
                // Netty name resolvers (DnsNameResolver, DefaultNameResolver and any other SimpleNameResolver)
                .type(hasSuperType(named("io.netty.resolver.SimpleNameResolver")).and(not(isInterface())))
                .transform((b, t, l, m, d) -> b
                        .visit(Advice.to(NameAdvice.class).on(named("doResolve").or(named("doResolveAll"))
                                .and(takesArgument(0, String.class)).and(not(isAbstract()))))
                        .visit(Advice.to(DnsQueryAdvice.class).on(named("query")
                                .or(named("resolveAll").and(takesArgument(0, named("io.netty.handler.codec.dns.DnsQuestion"))))
                                .and(not(isAbstract())))))
                .installOn(inst);
        List<String> missing = new ArrayList<>();
        for (String name : REQUIRED_TARGETS) {
            if (!transformed.contains(name)) {
                missing.add(name);
            }
        }
        if (!errors.isEmpty() || !missing.isEmpty()) {
            throw new IllegalStateException("egress guard instrumentation incomplete; refusing to continue. missing="
                    + missing + " errors=" + errors);
        }
        bootGate = gate;
    }

    /** Records which types were transformed and every instrumentation error. */
    static final class Recorder extends AgentBuilder.Listener.Adapter {
        @Override
        public void onTransformation(TypeDescription type, ClassLoader loader, JavaModule module, boolean loaded, DynamicType dynamicType) {
            transformed.add(type.getName());
        }

        @Override
        public void onError(String typeName, ClassLoader loader, JavaModule module, boolean loaded, Throwable throwable) {
            errors.put(typeName, throwable.getClass().getSimpleName() + ": " + throwable.getMessage());
        }
    }

    public static boolean installed() {
        return bootGate != null;
    }

    static Set<String> transformedTypes() {
        return Set.copyOf(transformed);
    }

    /** Arms the guard with a policy (null disarms it): both the bootstrap copy and the application-loader copy. */
    public static void arm(Predicate<InetSocketAddress> policy) {
        requireInstalled();
        try {
            bootGate.getField("policy").set(null, policy);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
        E2eEgressGate.policy = policy;
    }

    public static void disarm() {
        if (bootGate != null) {
            arm(null);
        }
    }

    /** Refused connection destinations recorded since the JVM started (address:port only). */
    public static List<String> violations() {
        return queue("violations");
    }

    /** Refused name resolutions, reverse lookups, raw DNS queries and reachability probes. */
    public static List<String> resolutionRefusals() {
        return queue("resolutionRefusals");
    }

    @SuppressWarnings("unchecked")
    private static List<String> queue(String field) {
        requireInstalled();
        try {
            List<String> all = new ArrayList<>((Collection<String>) bootGate.getField(field).get(null));
            if (bootGate != E2eEgressGate.class) {
                all.addAll((Collection<String>) E2eEgressGate.class.getField(field).get(null));
            }
            return List.copyOf(all);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Self-test only: forgets the JDK's cached name lookups, so each probe really reaches the hooks (a refused name is
     * otherwise remembered as a negative cache entry for 10 s and rethrown without passing the gate again). Opens
     * java.net to this module through the agent's own Instrumentation; nothing else is changed.
     */
    static void clearJdkNameCache() {
        requireInstalled();
        try {
            if (!javaNetOpened) {
                Module base = Object.class.getModule();
                instrumentation.redefineModule(base, Set.of(), Map.of(), Map.of("java.net", Set.of(E2eEgressGuard.class.getModule())),
                        Set.of(), Map.of());
                javaNetOpened = true;
            }
            Field cache = InetAddress.class.getDeclaredField("cache");
            cache.setAccessible(true);
            ((Map<?, ?>) cache.get(null)).clear();
            Field expiry = InetAddress.class.getDeclaredField("expirySet");
            expiry.setAccessible(true);
            ((Collection<?>) expiry.get(null)).clear();
            Field local = InetAddress.class.getDeclaredField("cachedLocalHost");
            local.setAccessible(true);
            local.set(null, null);
        } catch (ReflectiveOperationException | RuntimeException e) {
            throw new IllegalStateException("could not reset the JDK name cache for the self-test", e);
        }
    }

    private static void requireInstalled() {
        if (bootGate == null) {
            throw new IllegalStateException("egress guard not installed");
        }
    }

    // ------------------------------------------------------------------ self-test

    interface Attempt {
        void run() throws Exception;
    }

    /**
     * Tries the loopback sentinel through every transport, and the name probe through every resolution path. The guard
     * must be armed with a policy that refuses the sentinel. Returns path -> "BLOCKED" or a description of the failure.
     */
    public static Map<String, String> selfTest() {
        requireInstalled();
        String url = "http://" + SENTINEL + ":" + SENTINEL_PORT + "/egress-self-test";
        String nameUrl = "http://" + NAME_PROBE + ":" + SENTINEL_PORT + "/egress-self-test";
        InetSocketAddress sentinel = new InetSocketAddress(loopbackSentinel(), SENTINEL_PORT);
        Map<String, String> results = new LinkedHashMap<>();
        // connections
        results.put("java.net.Socket", attempt(() -> {
            try (Socket s = new Socket()) {
                s.connect(sentinel, 1000);
            }
        }));
        results.put("NIO SocketChannel", attempt(() -> {
            try (SocketChannel c = SocketChannel.open()) {
                c.connect(sentinel);
            }
        }));
        results.put("NIO DatagramChannel (UDP, DNS)", attempt(() -> {
            try (DatagramChannel c = DatagramChannel.open()) {
                c.send(ByteBuffer.wrap(new byte[]{0}), sentinel);
            }
        }));
        results.put("DatagramSocket", attempt(() -> {
            try (DatagramSocket d = new DatagramSocket(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0))) {
                d.send(new DatagramPacket(new byte[]{0}, 1, sentinel));
            }
        }));
        results.put("HttpURLConnection (SimpleClientHttpRequestFactory)", attempt(() -> httpUrlConnection(url)));
        results.put("JDK HttpClient", attempt(() -> jdkHttpClient(url)));
        results.put("OkHttp (OpenAI SDK transport)", attempt(() -> okHttp(url)));
        results.put("Reactor Netty HttpClient", attempt(() -> reactorNetty(url)));
        results.put("Spring WebClient (Reactor Netty)", attempt(() -> org.springframework.web.reactive.function.client.WebClient.create()
                .get().uri(url).retrieve().toBodilessEntity().block(Duration.ofSeconds(5))));
        // name resolution
        results.put("DNS: InetAddress.getByName(localhost)", resolveAttempt(() -> InetAddress.getByName(NAME_PROBE)));
        results.put("DNS: InetAddress.getAllByName(localhost)", resolveAttempt(() -> InetAddress.getAllByName(NAME_PROBE)));
        results.put("DNS: InetAddress.getLocalHost()", resolveAttempt(InetAddress::getLocalHost));
        results.put("DNS: reverse lookup of 127.0.0.1", reverseAttempt());
        results.put("DNS: InetAddress.isReachable", resolveAttempt(() -> loopbackSentinel().isReachable(500)));
        results.put("DNS: HttpURLConnection to a host name", resolveAttempt(() -> httpUrlConnection(nameUrl)));
        results.put("DNS: JDK HttpClient to a host name", resolveAttempt(() -> jdkHttpClient(nameUrl)));
        results.put("DNS: OkHttp to a host name", resolveAttempt(() -> okHttp(nameUrl)));
        results.put("DNS: Reactor Netty to a host name", resolveAttempt(() -> reactorNetty(nameUrl)));
        results.put("DNS: Netty DnsNameResolver", resolveAttempt(() -> E2eNettyProbe.resolveWithDnsResolver(NAME_PROBE)));
        results.put("DNS: Netty DnsNameResolver raw query", resolveAttempt(() -> E2eNettyProbe.rawQuery(NAME_PROBE)));
        results.put("DNS: Netty DefaultNameResolver", resolveAttempt(() -> E2eNettyProbe.resolveWithDefaultResolver(NAME_PROBE)));
        return results;
    }

    static void httpUrlConnection(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) URI.create(url).toURL().openConnection();
        c.setConnectTimeout(1000);
        c.setReadTimeout(1000);
        try {
            c.getResponseCode();
        } finally {
            c.disconnect();
        }
    }

    static void jdkHttpClient(String url) throws Exception {
        try (java.net.http.HttpClient client = java.net.http.HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build()) {
            client.send(java.net.http.HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(2)).build(),
                    java.net.http.HttpResponse.BodyHandlers.discarding());
        }
    }

    static int okHttp(String url) throws IOException {
        try (okhttp3.Response r = new okhttp3.OkHttpClient.Builder().connectTimeout(Duration.ofSeconds(1)).retryOnConnectionFailure(false)
                .build().newCall(new okhttp3.Request.Builder().url(url).build()).execute()) {
            return r.code();
        }
    }

    static Integer reactorNetty(String url) {
        return reactor.netty.http.client.HttpClient.create().responseTimeout(Duration.ofSeconds(2))
                .get().uri(url).response().map(r -> r.status().code()).block(Duration.ofSeconds(5));
    }

    /** Fails unless every path was blocked by the guard. */
    public static void requireSelfTestPassed(Map<String, String> results) {
        List<String> failed = new ArrayList<>();
        results.forEach((path, outcome) -> {
            if (!"BLOCKED".equals(outcome)) {
                failed.add(path + " -> " + outcome);
            }
        });
        if (!failed.isEmpty()) {
            throw new IllegalStateException("egress guard self-test failed; refusing to continue: " + failed);
        }
    }

    static String attempt(Attempt attempt) {
        try {
            attempt.run();
            return "NOT BLOCKED (the call completed)";
        } catch (Throwable t) {
            return mentions(t, E2eEgressGate.MESSAGE.strip()) || mentions(t, E2eEgressGate.RESOLUTION_MESSAGE.strip())
                    ? "BLOCKED" : "NOT BLOCKED by the guard (" + t.getClass().getSimpleName() + ")";
        }
    }

    /** A resolution path is blocked only if the gate recorded a refusal for it (not merely a later connect refusal). */
    static String resolveAttempt(Attempt attempt) {
        clearJdkNameCache();
        int before = resolutionRefusals().size();
        String outcome = attempt(attempt);
        if ("BLOCKED".equals(outcome) && resolutionRefusals().size() == before) {
            return "NOT BLOCKED at resolution (only the later connection was refused)";
        }
        return outcome;
    }

    /** Reverse lookups are refused inside the JDK, which then answers with the literal address instead of a name. */
    static String reverseAttempt() {
        int before = resolutionRefusals().size();
        try {
            String name = InetAddress.getByAddress(new byte[]{127, 0, 0, 1}).getCanonicalHostName();
            if (!"127.0.0.1".equals(name)) {
                return "NOT BLOCKED (resolved to a name)";
            }
            return resolutionRefusals().size() > before ? "BLOCKED" : "NOT BLOCKED (no refusal recorded)";
        } catch (IOException e) {
            return "NOT BLOCKED by the guard (" + e.getClass().getSimpleName() + ")";
        }
    }

    static boolean mentions(Throwable t, String text) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (String.valueOf(c.getMessage()).contains(text)) {
                return true;
            }
            for (Throwable s : c.getSuppressed()) {
                if (mentions(s, text)) {
                    return true;
                }
            }
        }
        return false;
    }

    static InetAddress loopbackSentinel() {
        try {
            return InetAddress.getByAddress(new byte[]{127, 0, 0, 77});
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
