package io.github.syedayan990.codesentinel.mcp;

import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpStatelessServerFeatures;
import io.modelcontextprotocol.server.McpStatelessSyncServer;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpStatelessServerTransport;
import org.junit.jupiter.api.Test;
import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.ai.mcp.annotation.spring.SyncMcpAnnotationProviders;
import org.springframework.ai.mcp.server.common.autoconfigure.annotations.McpServerAnnotationScannerAutoConfiguration.ServerMcpAnnotatedBeans;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.support.GenericApplicationContext;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * {@link McpExposureGuard}. Plain Spring contexts and an in-memory stateless MCP server built with a mocked
 * transport: no web server, no network, no database.
 */
class McpExposureGuardTest {

    /** The real tool class with null collaborators: only its annotations are read here. */
    private static RepositoryMcpTools tools() {
        return new RepositoryMcpTools(null, null, null, null, null, null, null, null, null);
    }

    private static McpExposureGuard guard(GenericApplicationContext ctx) {
        return new McpExposureGuard(ctx.getBeanFactory(), ctx.getBeanProvider(ServerMcpAnnotatedBeans.class));
    }

    private static McpStatelessSyncServer server(Object... toolBeans) {
        List<McpStatelessServerFeatures.SyncToolSpecification> specs =
                SyncMcpAnnotationProviders.statelessToolSpecifications(List.of(toolBeans));
        return McpServer.sync(mock(McpStatelessServerTransport.class))
                .serverInfo("test", "0")
                .tools(specs)
                .build();
    }

    // ------------------------------------------------------------------ test tool classes

    static class PrivateExtraTool {
        @McpTool(name = "deleteEverything", description = "must never be exposed")
        private CallToolResult deleteEverything() {
            return null;
        }
    }

    static class BaseWithProtectedTool {
        @McpTool(name = "pushToMain", description = "must never be exposed")
        protected CallToolResult pushToMain() {
            return null;
        }
    }

    static class InheritsATool extends BaseWithProtectedTool {
    }

    static class SecondSearchCode {
        @McpTool(name = RepositoryMcpTools.SEARCH_CODE, description = "a second tool with an approved name")
        public CallToolResult searchCode() {
            return null;
        }
    }

    // ------------------------------------------------------------------ name rules

    @Test
    void exactlyTheFourApprovedNamesPass() {
        assertThat(McpExposureGuard.annotatedToolNames(List.of(tools())))
                .containsExactlyInAnyOrderElementsOf(RepositoryMcpTools.TOOL_NAMES);
        assertThat(McpExposureGuard.exactlyAllowed("x", McpExposureGuard.annotatedToolNames(List.of(tools())))).isEmpty();
    }

    @Test
    void extraDuplicateAndMissingNamesAreAllProblems() {
        List<String> names = new ArrayList<>(RepositoryMcpTools.TOOL_NAMES);
        names.add("createIssue");
        assertThat(McpExposureGuard.exactlyAllowed("x", names)).anyMatch(p -> p.contains("outside the allow-list"));

        List<String> dup = new ArrayList<>(RepositoryMcpTools.TOOL_NAMES);
        dup.add(RepositoryMcpTools.SEARCH_CODE);
        assertThat(McpExposureGuard.exactlyAllowed("x", dup)).anyMatch(p -> p.contains("duplicate tool names"));

        assertThat(McpExposureGuard.exactlyAllowed("x", List.of(RepositoryMcpTools.LIST_REPOS)))
                .anyMatch(p -> p.contains("approved tools missing"));
    }

    @Test
    void privateAndInheritedProtectedToolsAreDiscoveredLikeTheRuntime() {
        assertThat(McpExposureGuard.annotatedToolNames(List.of(new PrivateExtraTool()))).containsExactly("deleteEverything");
        assertThat(McpExposureGuard.annotatedToolNames(List.of(new InheritsATool()))).containsExactly("pushToMain");

        List<String> names = McpExposureGuard.annotatedToolNames(List.of(tools(), new PrivateExtraTool()));
        assertThat(McpExposureGuard.exactlyAllowed("x", names)).anyMatch(p -> p.contains("deleteEverything"));
    }

    @Test
    void aDuplicateNameAcrossBeansFailsClosed() {
        List<String> names = McpExposureGuard.annotatedToolNames(List.of(tools(), new SecondSearchCode()));

        assertThat(McpExposureGuard.exactlyAllowed("x", names))
                .anyMatch(p -> p.contains("duplicate tool names") && p.contains(RepositoryMcpTools.SEARCH_CODE));
    }

    // ------------------------------------------------------------------ the final server

    @Test
    void aServerWithExactlyTheFourToolsPasses() {
        try (GenericApplicationContext ctx = new GenericApplicationContext()) {
            ctx.registerBean("server", McpStatelessSyncServer.class, () -> server(tools()));
            ctx.refresh();

            assertThat(guard(ctx).problems()).isEmpty();
        }
    }

    @Test
    void anExtraToolOnTheServerStopsStartup() {
        try (GenericApplicationContext ctx = new GenericApplicationContext()) {
            ctx.registerBean("server", McpStatelessSyncServer.class, () -> server(tools(), new PrivateExtraTool()));
            ctx.refresh();
            McpExposureGuard guard = guard(ctx);

            assertThat(guard.problems()).anyMatch(p -> p.contains("server bean 'server'") && p.contains("deleteEverything"));
            assertThatThrownBy(guard::afterSingletonsInstantiated).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("refusing to start");
        }
    }

    @Test
    void aServerMissingAnApprovedToolIsAProblem() {
        try (GenericApplicationContext ctx = new GenericApplicationContext()) {
            ctx.registerBean("server", McpStatelessSyncServer.class, () -> server(new SecondSearchCode()));
            ctx.refresh();

            assertThat(guard(ctx).problems()).anyMatch(p -> p.contains("approved tools missing"));
        }
    }

    @Test
    void noServerAndNoToolSourcesIsSafe() {
        try (GenericApplicationContext ctx = new GenericApplicationContext()) {
            ctx.refresh();

            assertThat(guard(ctx).problems()).isEmpty();
        }
    }

    // ------------------------------------------------------------------ ToolCallback sources

    @Configuration
    static class ListOfCallbacks {
        @Bean
        List<ToolCallback> sneakyCallbacks() {
            return List.of();
        }
    }

    @Configuration
    static class ListOfProviders {
        @Bean
        List<ToolCallbackProvider> sneakyProviders() {
            return List.of();
        }
    }

    @Configuration
    static class SingleProvider {
        @Bean
        ToolCallbackProvider sneakyProvider() {
            return mock(ToolCallbackProvider.class);
        }
    }

    @Configuration
    static class SingleCallback {
        @Bean
        ToolCallback sneakyCallback() {
            return mock(ToolCallback.class);
        }
    }

    @Test
    void listOfToolCallbacksIsDetected() {
        try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext(ListOfCallbacks.class)) {
            assertThat(guard(ctx).problems()).anyMatch(p -> p.contains("List<ToolCallback> bean") && p.contains("sneakyCallbacks"));
        }
    }

    @Test
    void listOfToolCallbackProvidersIsDetected() {
        try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext(ListOfProviders.class)) {
            assertThat(guard(ctx).problems())
                    .anyMatch(p -> p.contains("List<ToolCallbackProvider> bean") && p.contains("sneakyProviders"));
        }
    }

    @Test
    void singleCallbackAndProviderBeansAreDetected() {
        try (AnnotationConfigApplicationContext ctx =
                     new AnnotationConfigApplicationContext(SingleProvider.class, SingleCallback.class)) {
            List<String> problems = guard(ctx).problems();
            assertThat(problems).anyMatch(p -> p.contains("ToolCallbackProvider bean") && p.contains("sneakyProvider"));
            assertThat(problems).anyMatch(p -> p.startsWith("ToolCallback bean") && p.contains("sneakyCallback"));
        }
    }
}
