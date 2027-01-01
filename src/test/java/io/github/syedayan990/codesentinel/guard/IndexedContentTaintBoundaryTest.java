package io.github.syedayan990.codesentinel.guard;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Credentials are masked at INDEX time (ChunkEmbedder), so a taint tracker
 * that cleaned indexed content would no longer see them and would not raise {@link TaintLabel#SECRET_MASKED}.
 *
 * <p>Why no behaviour change was needed (pinned here):
 * <ol>
 *   <li>No decision depends on {@code SECRET_MASKED}: {@link RiskPolicy#requiresAcknowledgement} only looks at
 *       {@code INJECTION_SUSPECTED}, {@code HIDDEN_TEXT} and risk flags. The label is informational (stored and
 *       shown with approvals).</li>
 *   <li>Every path that RECORDS taint (agent RepoTools, the action drafter, MCP readFileLines) reads raw file content
 *       from GitHub, never {@code code_chunks.content}; that raw content is still masked by
 *       {@link TaintTracker#clean} at read time, which raises {@code SECRET_MASKED} as before.</li>
 *   <li>Indexed content is read only by the RAG chat path (HybridRetriever, RepoMapBuilder, NamedFileExcerpt,
 *       TechnologyCheck), which records no taint labels at all.</li>
 * </ol>
 * The source scan below fails if a new reader of indexed chunk content appears, so its author must decide whether it
 * needs taint labels (and then re-derive {@code SECRET_MASKED} from the index mask).
 */
class IndexedContentTaintBoundaryTest {

    private static final Path MAIN = Path.of("src/main/java/io/github/syedayan990/codesentinel");

    /** Main classes allowed to SELECT code_chunks.content: the chat retrieval path only (no taint tracking). */
    private static final Set<String> ALLOWED_READERS = Set.of(
            "rag/HybridRetriever.java",
            "rag/RepoMapBuilder.java",
            // The whole-named-file excerpt is part of the chat retrieval path (called only
            // from HybridRetriever's shared fuse step); like every excerpt it is cleaned by PromptBuilder
            // (TaintTracker.clean) and inspected by the input guard, and it records no taint labels.
            "rag/NamedFileExcerpt.java",
            // The technology check belongs to the chat path too (RagService, after the input guard and the
            // ownership check) and records no taint labels. It searches indexed content, masked at index time, for a
            // technology's names and reads dependency names from project files; it calls no model. Every
            // repository string it quotes is put in a code span, and an answer the output guard would change
            // (secrets, hidden characters, links) is dropped for the normal path, as the symbol index does.
            "rag/TechnologyCheck.java");

    /**
     * SQL reading the content column of code_chunks (alias c or m); a Java accessor call {@code c.content()} (the
     * indexers writing masked chunks) is not a read of indexed content.
     */
    private static final Pattern READS_CONTENT = Pattern.compile("\\b[cm]\\.content\\b(?!\\s*\\()");

    @Test
    void onlyTheChatRetrievalPathReadsIndexedChunkContent() throws IOException {
        List<String> readers;
        try (Stream<Path> files = Files.walk(MAIN)) {
            readers = files.filter(p -> p.toString().endsWith(".java"))
                    .filter(p -> {
                        try {
                            String src = Files.readString(p, StandardCharsets.UTF_8);
                            return src.contains("code_chunks") && READS_CONTENT.matcher(src).find();
                        } catch (IOException e) {
                            throw new IllegalStateException(e);
                        }
                    })
                    .map(p -> MAIN.relativize(p).toString().replace('\\', '/'))
                    .sorted()
                    .toList();
        }
        assertThat(readers).as("readers of code_chunks.content outside the chat path need a taint decision")
                .isSubsetOf(ALLOWED_READERS)
                .contains("rag/HybridRetriever.java");
    }

    @Test
    void secretMaskedNeverDecidesARiskAcknowledgement() {
        assertThat(RiskPolicy.requiresAcknowledgement(Set.of(TaintLabel.SECRET_MASKED), Set.of())).isFalse();
        assertThat(RiskPolicy.requiresAcknowledgement(
                Set.of(TaintLabel.UNTRUSTED_REPO_CONTENT, TaintLabel.SECRET_MASKED), Set.of())).isFalse();
        // the labels that do decide are unaffected by index-time masking
        assertThat(RiskPolicy.requiresAcknowledgement(Set.of(TaintLabel.INJECTION_SUSPECTED), Set.of())).isTrue();
        assertThat(RiskPolicy.requiresAcknowledgement(Set.of(TaintLabel.HIDDEN_TEXT), Set.of())).isTrue();
    }

    @Test
    void rawContentReadAtRunTimeStillRaisesSecretMasked() {
        // what agent tools and MCP readFileLines inspect: raw GitHub text, masked here
        TaintTracker tracker = TaintTracker.inMemory();
        String cleaned = tracker.inspect("spring:\n  datasource:\n    password: hunter2hunter2\n");
        assertThat(cleaned).contains("password: ****").doesNotContain("hunter2");
        assertThat(tracker.labels()).contains(TaintLabel.SECRET_MASKED, TaintLabel.UNTRUSTED_REPO_CONTENT);
    }

    @Test
    void contentAlreadyMaskedAtIndexTimeIsNotMaskedTwiceAndRaisesNoLabel() {
        // documents the boundary: index-masked text carries no secret any more, so it yields no SECRET_MASKED;
        // this is safe only because no taint-recording path reads indexed content (first test)
        TaintTracker.Cleaned c = TaintTracker.clean("spring:\n  datasource:\n    password: ****\n");
        assertThat(c.secretsMasked()).isZero();
        assertThat(c.labels()).doesNotContain(TaintLabel.SECRET_MASKED);
    }
}
