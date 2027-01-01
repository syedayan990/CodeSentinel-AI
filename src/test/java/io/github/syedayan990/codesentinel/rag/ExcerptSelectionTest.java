package io.github.syedayan990.codesentinel.rag;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/** Merge overlaps, diversity cap, deterministic order. Pure, no I/O. */
class ExcerptSelectionTest {

    private static final RagProperties.Excerpts ON = RagProperties.Excerpts.DEFAULT;   // merge, 2 per file, 4 named

    /** A verbatim chunk: content line i is "L<i>". */
    private static ScoredChunk lines(long id, String path, String symbol, String type, int start, int end) {
        String content = IntStream.rangeClosed(start, end).mapToObj(i -> "L" + i).collect(Collectors.joining("\n"));
        return new ScoredChunk(new RetrievedChunk(id, path, symbol, type, start, end, content, "sha"),
                0.1 / id, 0.2 + id / 100.0, (double) id);
    }

    private static List<Long> ids(List<ScoredChunk> chunks) {
        return chunks.stream().map(c -> c.chunk().id()).toList();
    }

    @Test
    void overlappingWindowsOfOneMethodBecomeOneExcerptWithoutDuplicatedLines() {
        List<ScoredChunk> out = ExcerptSelection.select(List.of(
                lines(1, "src/A.java", "A.big", "METHOD", 66, 145),
                lines(2, "src/A.java", "A.big", "METHOD", 1, 80)), Set.of(), 12, ON, "q");

        assertThat(out).hasSize(1);
        RetrievedChunk m = out.get(0).chunk();
        assertThat(m.id()).isEqualTo(1);                       // keeps the best-ranked part's id
        assertThat(m.startLine()).isEqualTo(1);
        assertThat(m.endLine()).isEqualTo(145);
        String[] content = m.content().split("\n");
        assertThat(content).hasSize(145);
        assertThat(content[0]).isEqualTo("L1");
        assertThat(content[144]).isEqualTo("L145");
        assertThat(out.get(0).vectorDistance()).isCloseTo(0.21, org.assertj.core.data.Offset.offset(1e-9)); // the better
    }

    @Test
    void touchingRangesMergeTransitively() {
        List<ScoredChunk> out = ExcerptSelection.select(List.of(
                lines(1, "docs/x.md", null, "DOC", 1, 5),
                lines(2, "docs/x.md", null, "DOC", 11, 15),
                lines(3, "docs/x.md", null, "DOC", 6, 10)), Set.of(), 12, ON, "q");   // bridges 1 and 2

        assertThat(out).hasSize(1);
        assertThat(out.get(0).chunk().startLine()).isEqualTo(1);
        assertThat(out.get(0).chunk().endLine()).isEqualTo(15);
        assertThat(out.get(0).chunk().content().split("\n")).hasSize(15);
    }

    @Test
    void differentSymbolsTypeOverviewsAndNonVerbatimChunksNeverMerge() {
        ScoredChunk typeOverview = new ScoredChunk(new RetrievedChunk(3, "src/A.java", "A", "TYPE", 1, 3,
                "CLASS A (src/A.java)\nMethods:\n  void a()\n  void b()", "sha"), 0.01, 0.3, 3.0);
        List<ScoredChunk> out = ExcerptSelection.select(List.of(
                lines(1, "src/A.java", "A.a", "METHOD", 5, 9),
                lines(2, "src/A.java", "A.b", "METHOD", 9, 12),            // overlaps, other symbol
                typeOverview), Set.of(), 12, RagProperties.Excerpts.NONE, "q");
        assertThat(ids(out)).containsExactly(1L, 2L, 3L);

        assertThat(ExcerptSelection.canMerge(lines(1, "a", "S", "METHOD", 1, 5).chunk(),
                lines(2, "a", "S", "METHOD", 7, 9).chunk())).as("gap of one line").isFalse();
        assertThat(ExcerptSelection.canMerge(lines(1, "a", "S", "METHOD", 1, 5).chunk(),
                lines(2, "b", "S", "METHOD", 3, 9).chunk())).as("other file").isFalse();
        assertThat(ExcerptSelection.canMerge(typeOverview.chunk(),
                lines(4, "src/A.java", "A", "TYPE", 2, 4).chunk())).as("synthetic TYPE content").isFalse();
        RetrievedChunk map = RepoMapBuilder.scored("Repository map").chunk();
        assertThat(ExcerptSelection.canMerge(map, map)).isFalse();
    }

    @Test
    void atMostTwoExcerptsPerFileAndTheNextCandidatesMoveUp() {
        List<ScoredChunk> out = ExcerptSelection.select(List.of(
                lines(1, "src/A.java", "A.a", "METHOD", 1, 5),
                lines(2, "src/A.java", "A.b", "METHOD", 10, 15),
                lines(3, "src/A.java", "A.c", "METHOD", 20, 25),          // third of A: capped
                lines(4, "src/B.java", "B.a", "METHOD", 1, 5),
                lines(5, "src/A.java", "A.d", "METHOD", 30, 35),          // capped
                lines(6, "src/C.java", "C.a", "METHOD", 1, 5)), Set.of(), 4, ON, "how are refunds processed?");

        assertThat(ids(out)).containsExactly(1L, 2L, 4L, 6L);
    }

    @Test
    void pinnedIdentifierHitsAreExemptButStillCount() {
        List<ScoredChunk> out = ExcerptSelection.select(List.of(
                lines(1, "src/A.java", "A.a", "METHOD", 1, 5),
                lines(2, "src/A.java", "A.b", "METHOD", 10, 15),
                lines(3, "src/A.java", "A.c", "METHOD", 20, 25),          // pinned: kept although third
                lines(4, "src/A.java", "A.d", "METHOD", 30, 35)), Set.of(3L), 12, ON, "q");

        assertThat(ids(out)).containsExactly(1L, 2L, 3L);
    }

    @Test
    void aFileOrClassTheQuestionNamesMayGiveFourExcerpts() {
        List<ScoredChunk> pool = List.of(
                lines(1, "src/owner/OwnerController.java", "OwnerController.a", "METHOD", 1, 5),
                lines(2, "src/owner/OwnerController.java", "OwnerController.b", "METHOD", 10, 15),
                lines(3, "src/owner/OwnerController.java", "OwnerController.c", "METHOD", 20, 25),
                lines(4, "src/owner/OwnerController.java", "OwnerController.d", "METHOD", 30, 35),
                lines(5, "src/owner/OwnerController.java", "OwnerController.e", "METHOD", 40, 45));

        assertThat(ids(ExcerptSelection.select(pool, Set.of(), 12, ON, "OwnerController kya karti hai?")))
                .containsExactly(1L, 2L, 3L, 4L);
        assertThat(ids(ExcerptSelection.select(pool, Set.of(), 12, ON, "what does OwnerController.processFindForm do")))
                .hasSize(4);
        assertThat(ids(ExcerptSelection.select(pool, Set.of(), 12, ON, "OwnerController.java me kya hai")))
                .hasSize(4);
        assertThat(ids(ExcerptSelection.select(pool, Set.of(), 12, ON, "how do owners get saved?")))
                .containsExactly(1L, 2L);
    }

    @Test
    void namedFilesMatchFileNamesCaseInsensitivelyAndClassNamesExactly() {
        List<String> files = List.of("pom.xml", "src/main/resources/application.yml", "src/a/Pet.java", "src/a/App.java");
        assertThat(ExcerptSelection.namedFiles("pom.xml me kaunsi dependencies hain", files)).containsExactly("pom.xml");
        assertThat(ExcerptSelection.namedFiles("APPLICATION.YML kya set karta hai", files))
                .containsExactly("src/main/resources/application.yml");
        assertThat(ExcerptSelection.namedFiles("what does Pet hold?", files)).containsExactly("src/a/Pet.java");
        assertThat(ExcerptSelection.namedFiles("the pet store application", files)).isEmpty();   // lower-case words
    }

    @Test
    void theLimitApplesAfterMergingAndCappingAndOrderIsTheFusedOrder() {
        List<ScoredChunk> out = ExcerptSelection.select(List.of(
                lines(1, "a.md", null, "DOC", 1, 3),
                lines(2, "b.md", null, "DOC", 1, 3),
                lines(3, "a.md", null, "DOC", 4, 6),     // merges into 1, frees a slot
                lines(4, "c.md", null, "DOC", 1, 3),
                lines(5, "d.md", null, "DOC", 1, 3)), Set.of(), 3, ON, "q");

        assertThat(ids(out)).containsExactly(1L, 2L, 4L);
        assertThat(out.get(0).chunk().endLine()).isEqualTo(6);
    }

    @Test
    void withMergingAndCapOffTheFusedListIsOnlyCut() {
        List<ScoredChunk> pool = List.of(
                lines(1, "a.md", null, "DOC", 1, 3),
                lines(2, "a.md", null, "DOC", 2, 4),
                lines(3, "a.md", null, "DOC", 5, 6));
        assertThat(ids(ExcerptSelection.select(pool, Set.of(), 2, RagProperties.Excerpts.NONE, "q")))
                .containsExactly(1L, 2L);
        assertThat(ExcerptSelection.select(List.of(), Set.of(), 5, ON, "q")).isEmpty();
        assertThat(ExcerptSelection.select(pool, Set.of(), 0, ON, "q")).isEmpty();
    }

    @Test
    void housekeepingFilesTakeOneSlotUnlessTheQuestionAsksForThem() {
        List<ScoredChunk> ranked = List.of(
                lines(1, ".github/ISSUE_TEMPLATE.md", null, "DOC", 1, 5),
                lines(2, "HISTORY.md", null, "DOC", 1, 5),
                lines(3, ".github/workflows/codeql-analysis.yml", null, "CONFIG", 1, 5),
                lines(4, "src/requests/api.py", "get", "METHOD", 1, 5),
                lines(5, ".pre-commit-config.yaml", null, "CONFIG", 1, 5),
                lines(6, "docs/_themes/flask_theme_support.py", null, "LINES", 1, 5),
                lines(7, "src/requests/sessions.py", "Session.request", "METHOD", 1, 5));

        assertThat(ids(ExcerptSelection.select(ranked, Set.of(), 12, ON, "how does get work?")))
                .containsExactly(1L, 4L, 7L);
        for (String asks : List.of("what changed in 2.3?", "what's new in this release", "Whats new here",
                "any breaking changes?", "what does the CI workflow do?", "is there a security policy?")) {
            assertThat(ExcerptSelection.select(ranked, Set.of(), 12, ON, asks)).as(asks).hasSize(7);
        }
        // a file the question names is never held back, and does not use up the one housekeeping place
        assertThat(ids(ExcerptSelection.select(ranked, Set.of(), 12, ON, "what is in ISSUE_TEMPLATE.md?")))
                .contains(1L, 2L).doesNotContain(3L);
        assertThat(ExcerptSelection.isHousekeeping("src/history.py")).isFalse();
        assertThat(ExcerptSelection.isHousekeeping("lib/news.js")).isFalse();
        assertThat(ExcerptSelection.asksForHousekeeping("what is new in the api?")).isFalse();
    }

    @Test
    void examplesTakeOneSlotOnlyWhenTheAskedNameIsPinnedOutsideThem() {
        List<ScoredChunk> ranked = List.of(
                lines(1, "lib/response.js", "res.redirect", "METHOD", 1, 5),
                lines(2, "examples/auth/index.js", null, "LINES", 1, 5),
                lines(3, "examples/cookies/index.js", null, "LINES", 1, 5),
                lines(4, "lib/utils.js", "compileETag", "METHOD", 1, 5));

        assertThat(ids(ExcerptSelection.select(ranked, Set.of(1L), 12, ON, "how does res.redirect work?")))
                .containsExactly(1L, 2L, 4L);
        assertThat(ExcerptSelection.select(ranked, Set.of(), 12, ON, "show an example of a redirect"))
                .hasSize(4);
    }

    @Test
    void aMergeNeverGrowsPastTwoWindows() {
        List<ScoredChunk> ranked = IntStream.range(0, 9)
                .mapToObj(i -> lines(i + 1, "HISTORY.md", null, "DOC", 1431 + i * 80, 1510 + i * 80))
                .toList();

        List<ScoredChunk> out = ExcerptSelection.select(ranked, Set.of(), 12, ON, "what changed?");

        assertThat(out).allSatisfy(c -> assertThat(c.chunk().endLine() - c.chunk().startLine() + 1)
                .isLessThanOrEqualTo(ExcerptSelection.MAX_MERGED_LINES));
        assertThat(out).hasSize(2);                            // the per-file cap still applies to the pieces
    }
}
