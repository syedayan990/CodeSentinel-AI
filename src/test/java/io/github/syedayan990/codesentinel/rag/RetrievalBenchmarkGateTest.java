package io.github.syedayan990.codesentinel.rag;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Phase 1A: {@link RetrievalBenchmarkIT} can never reach a database (or a paid API) by default. Pure unit test: it
 * evaluates the gate with explicit property maps, never with this JVM's environment, and creates no DataSource.
 */
class RetrievalBenchmarkGateTest {

    private static RetrievalBenchmarkIT.Gate gate(Map<String, String> props) {
        return RetrievalBenchmarkIT.Gate.from(props::get);
    }

    @Test
    void theClassIsDisabledByJUnitUnlessExplicitlyOptedIn() {
        EnabledIfSystemProperty enabled = RetrievalBenchmarkIT.class.getAnnotation(EnabledIfSystemProperty.class);
        assertThat(enabled).as("class-level opt-in gate, evaluated before any test method runs").isNotNull();
        assertThat(enabled.named()).isEqualTo("codesentinel.benchmark.live").isEqualTo(RetrievalBenchmarkIT.OPT_IN);
        assertThat(enabled.matches()).isEqualTo("true");
        // only the exact value "true" enables it
        assertThat("TRUE".matches(enabled.matches())).isFalse();
        assertThat("1".matches(enabled.matches())).isFalse();
    }

    @Test
    void theDefaultPathRefusesBeforeAnyDataSourceIsCreated() {
        int before = RetrievalBenchmarkIT.CONNECTION_ATTEMPTS.get();

        // nothing configured; and environment-style credentials are not an authorization
        assertThatThrownBy(() -> RetrievalBenchmarkIT.readOnlyJdbc(gate(Map.of())))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining(RetrievalBenchmarkIT.OPT_IN);
        assertThatThrownBy(() -> RetrievalBenchmarkIT.readOnlyJdbc(gate(Map.of("DB_USERNAME", "u",
                "DB_PASSWORD", "p")))).isInstanceOf(IllegalStateException.class);
        // a URL without the opt-in is refused too
        assertThatThrownBy(() -> RetrievalBenchmarkIT.readOnlyJdbc(gate(Map.of(RetrievalBenchmarkIT.JDBC_URL,
                "jdbc:postgresql://127.0.0.1:1/x")))).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(RetrievalBenchmarkIT.OPT_IN);

        assertThat(RetrievalBenchmarkIT.CONNECTION_ATTEMPTS.get()).as("no DataSource created").isEqualTo(before);
    }

    @Test
    void anOptedInRunStillNeedsAnExplicitPostgresUrlBecauseThereIsNoDefault() {
        int before = RetrievalBenchmarkIT.CONNECTION_ATTEMPTS.get();
        assertThatThrownBy(() -> gate(Map.of(RetrievalBenchmarkIT.OPT_IN, "true")).requireJdbcUrl())
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("there is no default");
        assertThatThrownBy(() -> gate(Map.of(RetrievalBenchmarkIT.OPT_IN, "true", RetrievalBenchmarkIT.JDBC_URL, " "))
                .requireJdbcUrl()).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> gate(Map.of(RetrievalBenchmarkIT.OPT_IN, "true", RetrievalBenchmarkIT.JDBC_URL,
                "jdbc:mysql://localhost/x")).requireJdbcUrl()).isInstanceOf(IllegalStateException.class);
        assertThat(gate(Map.of(RetrievalBenchmarkIT.OPT_IN, "true", RetrievalBenchmarkIT.JDBC_URL,
                " jdbc:postgresql://localhost:55432/bench ")).requireJdbcUrl())
                .isEqualTo("jdbc:postgresql://localhost:55432/bench");
        assertThat(RetrievalBenchmarkIT.CONNECTION_ATTEMPTS.get()).isEqualTo(before);
    }

    @Test
    void paidEmbeddingsNeedTheirOwnSeparateAuthorization() {
        assertThat(gate(Map.of()).paidEmbeddingsAuthorized()).isFalse();
        assertThatThrownBy(() -> gate(Map.of(RetrievalBenchmarkIT.OPT_IN, "true", RetrievalBenchmarkIT.EMBED, "true"))
                .paidEmbeddingsAuthorized()).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(RetrievalBenchmarkIT.PAID_EMBEDDINGS);
        assertThat(gate(Map.of(RetrievalBenchmarkIT.OPT_IN, "true", RetrievalBenchmarkIT.PAID_EMBEDDINGS, "true"))
                .paidEmbeddingsAuthorized()).as("paid flag without embed").isFalse();
        assertThat(gate(Map.of(RetrievalBenchmarkIT.EMBED, "true", RetrievalBenchmarkIT.PAID_EMBEDDINGS, "true"))
                .paidEmbeddingsAuthorized()).as("without the benchmark opt-in").isFalse();
        assertThat(gate(Map.of(RetrievalBenchmarkIT.OPT_IN, "true", RetrievalBenchmarkIT.EMBED, "true",
                RetrievalBenchmarkIT.PAID_EMBEDDINGS, "true")).paidEmbeddingsAuthorized()).isTrue();
    }

    @Test
    void theSourceNoLongerDefaultsToTheDevelopmentDatabase() throws Exception {
        String source = Files.readString(Path.of("src/test/java/io/github/syedayan990/codesentinel/rag/RetrievalBenchmarkIT.java"),
                StandardCharsets.UTF_8);
        assertThat(source).doesNotContain("codesentinel_db").doesNotContain("localhost:5432")
                .doesNotContain("Boolean.getBoolean(\"benchmark.embed\")");
    }
}
