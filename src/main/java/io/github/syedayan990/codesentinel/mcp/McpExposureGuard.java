package io.github.syedayan990.codesentinel.mcp;

import io.modelcontextprotocol.modern.server.feature.McpAsyncTool;
import io.modelcontextprotocol.modern.server.feature.McpAsyncToolRepository;
import io.modelcontextprotocol.modern.server.feature.McpSyncTool;
import io.modelcontextprotocol.modern.server.feature.McpSyncToolRepository;
import io.modelcontextprotocol.server.McpAsyncServer;
import io.modelcontextprotocol.server.McpStatelessAsyncServer;
import io.modelcontextprotocol.server.McpStatelessSyncServer;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.spec.McpSchema;
import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.ai.mcp.annotation.spring.AnnotationProviderUtil;
import org.springframework.ai.mcp.server.common.autoconfigure.annotations.McpServerAnnotationScannerAutoConfiguration.ServerMcpAnnotatedBeans;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.core.ResolvableType;
import org.springframework.stereotype.Component;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Fail-closed verification of what the MCP server publishes. Runs once in
 * {@link #afterSingletonsInstantiated()}: every singleton (including the MCP server, which received its tools during
 * its own creation) exists, and the embedded web server has not started yet, so a failure here means {@code /mcp} is
 * never served.
 *
 * <p>Three independent checks; any problem stops the application:
 * <ol>
 *   <li><b>Final registered tools (authoritative).</b> Every MCP server bean ({@link McpStatelessSyncServer},
 *       {@link McpStatelessAsyncServer}, {@link McpSyncServer}, {@link McpAsyncServer}) is asked for its tool list.
 *       That list is what clients can call, whatever path a tool came through (the {@code @McpTool} annotations, the
 *       ToolCallback converter, any {@code List<SyncToolSpecification>} bean, a server customizer). It must contain
 *       exactly {@link RepositoryMcpTools#TOOL_NAMES}, each exactly once (the server adds build-time tools without
 *       de-duplicating, so a duplicate name shows up twice).</li>
 *   <li><b>ToolCallback sources.</b> Spring AI's converter publishes every {@code ToolCallback},
 *       {@code ToolCallbackProvider}, {@code List<ToolCallback>} and {@code List<ToolCallbackProvider>} bean, and
 *       cannot be switched off without also disabling {@code @McpTool}. None may exist (the agent's RepoTools and
 *       write-capable ActionTools are created per run and must never become beans). Beans are resolved like the
 *       converter's {@code ObjectProvider} injection does: generic-aware and with eager initialization.</li>
 *   <li><b>Annotated methods.</b> {@code @McpTool} methods are discovered exactly as the runtime provider does
 *       ({@link AnnotationProviderUtil#beanMethods}: declared methods of the class and its superclasses, public or
 *       not), across all annotated beans. Names must be exactly the allow-list, each once.</li>
 * </ol>
 * The 2026-07-28 "modern" protocol registers tools in per-request repositories this guard cannot enumerate, so any
 * modern tool or tool-repository bean is refused (keep {@code spring.ai.mcp.server.protocol=STATELESS}).
 *
 * <p>Only bean names and tool names are reported, never bean contents.
 */
@Component
class McpExposureGuard implements SmartInitializingSingleton {

    static final ResolvableType LIST_OF_TOOL_CALLBACKS =
            ResolvableType.forClassWithGenerics(List.class, ToolCallback.class);
    static final ResolvableType LIST_OF_TOOL_CALLBACK_PROVIDERS =
            ResolvableType.forClassWithGenerics(List.class, ToolCallbackProvider.class);

    private final ListableBeanFactory beans;
    private final ObjectProvider<ServerMcpAnnotatedBeans> annotatedBeans;

    McpExposureGuard(ListableBeanFactory beans, ObjectProvider<ServerMcpAnnotatedBeans> annotatedBeans) {
        this.beans = beans;
        this.annotatedBeans = annotatedBeans;
    }

    @Override
    public void afterSingletonsInstantiated() {
        List<String> problems = problems();
        if (!problems.isEmpty()) {
            throw new IllegalStateException("MCP exposure guard: refusing to start, the MCP server could publish more "
                    + "than the read-only tools " + RepositoryMcpTools.TOOL_NAMES + ": " + problems);
        }
    }

    /** Every reason the exposure is not exactly the allow-list (empty = safe). */
    List<String> problems() {
        List<String> problems = new ArrayList<>();

        // 2. ToolCallback sources the converter would publish (generic-aware, eager like ObjectProvider.stream())
        addBeans(problems, "ToolCallback bean", ResolvableType.forClass(ToolCallback.class));
        addBeans(problems, "ToolCallbackProvider bean", ResolvableType.forClass(ToolCallbackProvider.class));
        addBeans(problems, "List<ToolCallback> bean", LIST_OF_TOOL_CALLBACKS);
        addBeans(problems, "List<ToolCallbackProvider> bean", LIST_OF_TOOL_CALLBACK_PROVIDERS);

        // modern-protocol registration paths cannot be enumerated here: refuse them
        addBeans(problems, "modern McpSyncToolRepository bean", ResolvableType.forClass(McpSyncToolRepository.class));
        addBeans(problems, "modern McpAsyncToolRepository bean", ResolvableType.forClass(McpAsyncToolRepository.class));
        addBeans(problems, "modern McpSyncTool bean", ResolvableType.forClass(McpSyncTool.class));
        addBeans(problems, "modern McpAsyncTool bean", ResolvableType.forClass(McpAsyncTool.class));

        // 3. @McpTool methods, discovered like the runtime provider
        ServerMcpAnnotatedBeans registry = annotatedBeans.getIfAvailable();
        if (registry != null) {
            problems.addAll(exactlyAllowed("@McpTool methods", annotatedToolNames(registry.getBeansByAnnotation(McpTool.class))));
        }

        // 1. the tools each MCP server actually registered
        for (Map.Entry<String, List<String>> server : registeredToolNames().entrySet()) {
            problems.addAll(exactlyAllowed("server bean '" + server.getKey() + "'", server.getValue()));
        }
        return problems;
    }

    private void addBeans(List<String> problems, String what, ResolvableType type) {
        String[] names = beans.getBeanNamesForType(type, true, true);
        if (names.length > 0) {
            problems.add(what + "(s) " + Arrays.toString(names) + " would be published as MCP tools");
        }
    }

    /** Tool names registered on every MCP server bean, by bean name. */
    private Map<String, List<String>> registeredToolNames() {
        Map<String, List<String>> out = new TreeMap<>();
        beans.getBeansOfType(McpStatelessSyncServer.class, true, true)
                .forEach((name, s) -> out.put(name, names(s.listTools())));
        beans.getBeansOfType(McpStatelessAsyncServer.class, true, true)
                .forEach((name, s) -> out.put(name, names(s.listTools().collectList().block())));
        beans.getBeansOfType(McpSyncServer.class, true, true)
                .forEach((name, s) -> out.put(name, names(s.listTools())));
        beans.getBeansOfType(McpAsyncServer.class, true, true)
                .forEach((name, s) -> out.put(name, names(s.listTools().collectList().block())));
        return out;
    }

    private static List<String> names(List<McpSchema.Tool> tools) {
        return tools == null ? List.of() : tools.stream().map(McpSchema.Tool::name).toList();
    }

    /** {@code @McpTool} names exactly as the runtime provider derives them, across all beans (duplicates kept). */
    static List<String> annotatedToolNames(List<Object> toolBeans) {
        List<String> names = new ArrayList<>();
        for (Object bean : toolBeans) {
            for (Method m : AnnotationProviderUtil.beanMethods(bean)) {
                McpTool tool = m.getAnnotation(McpTool.class);
                if (tool != null) {
                    names.add(tool.name() == null || tool.name().isBlank() ? m.getName() : tool.name());
                }
            }
        }
        return names;
    }

    /** Problems unless {@code names} is exactly the allow-list with every name exactly once. */
    static List<String> exactlyAllowed(String source, List<String> names) {
        Set<String> allowed = RepositoryMcpTools.TOOL_NAMES;
        Map<String, Integer> counts = new TreeMap<>();
        names.forEach(n -> counts.merge(n, 1, Integer::sum));

        List<String> problems = new ArrayList<>();
        List<String> unexpected = counts.keySet().stream().filter(n -> !allowed.contains(n)).toList();
        List<String> duplicated = counts.entrySet().stream().filter(e -> e.getValue() > 1).map(Map.Entry::getKey).toList();
        List<String> missing = allowed.stream().filter(n -> !counts.containsKey(n)).sorted().toList();
        if (!unexpected.isEmpty()) {
            problems.add(source + ": tools outside the allow-list " + unexpected);
        }
        if (!duplicated.isEmpty()) {
            problems.add(source + ": duplicate tool names " + duplicated);
        }
        if (!missing.isEmpty()) {
            problems.add(source + ": approved tools missing " + missing);
        }
        return problems;
    }
}
