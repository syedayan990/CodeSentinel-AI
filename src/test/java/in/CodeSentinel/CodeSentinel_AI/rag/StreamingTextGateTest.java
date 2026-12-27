package in.CodeSentinel.CodeSentinel_AI.rag;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.TreeSet;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * StreamingTextGate against the real (unchanged) Part 5A rules.
 *
 * <p>The expected final text for any raw model output is exactly what
 * {@code RagService.ask()} produces: {@code full = raw.trim()},
 * {@code found = !RagService.isNotFound(full, !extract(full, n).isEmpty())},
 * {@code answer = sanitize(full, n)}.
 *
 * <p>For every input, many partitions are replayed (one character per chunk, every
 * 2-way and 3-way split, single-character windows around sensitive characters,
 * seeded random multi-chunk splits including empty chunks). After every chunk:
 * emitted text is a prefix of the final answer (or empty when not found), no
 * surrogate pair is split, and nothing is emitted before the commit conditions
 * hold. At the end: emitted == final answer exactly, and the gate is consistent.
 */
class StreamingTextGateTest {

    private static final CitationExtractor EXTRACTOR = new CitationExtractor();
    private static final String TOKEN = PromptBuilder.NOT_FOUND_TOKEN;

    static final List<String> CORPUS = List.of(
            // plain citations, valid / invalid / mixed
            "Refunds are applied in `Refund.apply` [1]. Orders live in [2].",
            "Refunds go through Refund.apply [1]. Orders are in [2, 9]. Made up [7].",
            "It is in [5] and [3, 4].",
            "Run [1][7][2]. Mixed [2, 9]. Both [1, 2].",
            "Made up [7]. Real [1].",
            "Blank collapse a [9]   b [1].",
            "Tab\tseparated [1]\tthen [9]\tend.",
            "[1] starts with a citation.",
            "[9] starts with invalid then [1].",
            "Deep [01] leading zero [1].",
            "Huge [99999999999999999999] and [1].",
            "Comma spaces [3 ,1 ,  2] ok.",
            "Mixed [1, 9, 0, 2] ok.",
            "Unsupported [^1] (1) [1-3] [Excerpt 1] plus real [1].",
            "Trailing run [1][9]",
            "Unfinished marker at end [1",
            "Pending group [1, 2",
            "Cited [1] then dangling [",
            // subscripts and code
            "It reads args[1] and buf[7] [2]. Example:\n```java\nint x = items[0];   // [9]\n```\nAlso `arr[5]` is checked [1].",
            "Use foo()[1], grid[0][2] and map.get(k)[1] carefully [3].",
            "Call `args[1]` and `x[9]` and `[2]` here [1].",
            "Handled in `RagService`[2] and `Refund.apply` [1].",
            "Here is the code [2]:\n```java\nint first = arr[0];\n    return   values[7]   +   items[1];   // [3]\n```\nSee also [9].",
            "Look [1]\n~~~\nx = a[2]  [3]\n~~~",
            "Snippet [1]:\n```\nreturn list[2]; // [3] [9]",
            "Example [1]:\n````md\n```\ninner [2] and [9]\n```\n````\nOutside [3].",
            "Use ``a`b [2]`` then [1].",
            "See [1]\n   ```\n   x = a[2] [3]\n   ```\nDone.",
            "A [1]\n```\ncode [2]\n~~~\nstill code [3]",
            "  ```\n  indented two [9]\n  ```\nafter [1]",
            "    ```\nx [9]\n```\nok [1]",
            "```\nunclosed fence at start [1]",
            "Fence-like ```js`x [1] still prose [9].",
            "```js`x [1]\nnext [2]",
            "~~ two tildes [1]\n~~~\ncode [9]\n~~~\nafter [2]",
            "Two spans `a` and ``b`` then [1] and `c [9]` done.",
            "Unmatched `code [1] stays prose [2].",
            "Backtick at end [1] `",
            "Span closes later `x [9] y` [1] and `z",
            "## Heading\n- item one [1]\n- item two [9]\n> quote [2]",
            // whitespace and line endings
            "  \n  Leading and trailing whitespace [1].  \n\t ",
            "Line one [1]\n\nLine three [2]\n",
            "Windows lines [1].\r\nSecond line [9] and [2].\r\n```\r\ncode [3]\r\n```\r\nEnd [1].",
            "Lone CR line [1]\rnext [9] and [2]",
            "Ends with CR [1]\r",
            "",
            "   \n\t ",
            // unicode
            "Unicode gr\u00f6\u00dfe[1] is a subscript, but this is cited [2]. Emoji \uD83D\uDE00 here [1].",
            "Emoji at citation \uD83D\uDE00[1] and [2]\uD83D\uDE00.",
            "Ellipsis \u2026 and [1].",
            "Hinglish: `requireIndexedRepo` method repo ko `findById` se load karta hai [1].",
            // not-found token shapes (RagServiceTest cases and variants)
            TOKEN,
            "  " + TOKEN + " \n",
            "**" + TOKEN + "**",
            "`" + TOKEN + "`",
            TOKEN + ".",
            "\"" + TOKEN + "\"",
            "> " + TOKEN,
            "Sorry, " + TOKEN + " for this question.",
            "Refunds use apply [1]. " + TOKEN + " for emails.",
            TOKEN + " for emails, but refunds use apply [1].",
            TOKEN + "SITORY [1]",
            TOKEN + " [1]",
            "Quote > " + TOKEN + " [1] text",
            "NOT_FOUND [1] partial token only.",
            // uncited answers
            "Refunds are processed by the apply method.",
            "The handler reads args[1] and then items[2] from the request.",
            // special line terminators (progressive emission stops)
            "Para [1]\u2028next [9] and [2].",
            "Form\ffeed [1] then [9].",
            "Next line \u0085 [1] and [2].",
            "Vertical\u000Btab [1]."
    );

    // ---- expected 5A result ------------------------------------------------------------

    record Expected(boolean found, String answer) {
    }

    static Expected expected(String raw, int maxId) {
        String full = raw.trim();
        boolean hasValidCitations = !EXTRACTOR.extract(full, maxId).isEmpty();
        boolean found = !RagService.isNotFound(full, hasValidCitations);
        return new Expected(found, found ? EXTRACTOR.sanitize(full, maxId) : null);
    }

    // ---- replay ------------------------------------------------------------------------

    private static void replay(String raw, int maxId, List<String> chunks, String partition) {

        assertEquals(raw, String.join("", chunks), "partition must cover the input");

        Expected exp = expected(raw, maxId);
        StreamingTextGate gate = new StreamingTextGate(EXTRACTOR, maxId);
        StringBuilder emitted = new StringBuilder();
        StringBuilder seen = new StringBuilder();

        for (String chunk : chunks) {
            String delta = gate.accept(chunk);
            seen.append(chunk);
            emitted.append(delta);
            String e = emitted.toString();

            if (exp.found()) {
                assertTrue(exp.answer().startsWith(e),
                        () -> describe("emitted text is not a prefix of the final answer", raw, partition, e));
            }
            // Phase I: a not-found answer may show text once it can no longer be the token; it is retracted at done
            assertTrue(noSplitSurrogate(e), () -> describe("split surrogate pair", raw, partition, e));

            if (!e.isEmpty()) {
                String soFar = leadTrim(seen.toString());
                assertFalse(StreamingTextGate.letters(TOKEN).startsWith(StreamingTextGate.letters(soFar)),
                        () -> describe("emitted while text could still be the not-found token", raw, partition, e));
            }
        }

        String beforeFinish = emitted.toString();
        emitted.append(gate.finish(exp.found(), exp.answer()));

        if (exp.found()) {
            assertEquals(exp.answer(), emitted.toString(),
                    () -> describe("final emitted text differs from the 5A answer", raw, partition, emitted.toString()));
            assertFalse(gate.retracted());
        } else {
            assertEquals(beforeFinish, emitted.toString(), "nothing more is emitted for a not-found answer");
            assertEquals(!beforeFinish.isEmpty(), gate.retracted(),
                    () -> describe("retraction flag wrong", raw, partition, beforeFinish));
        }
        assertTrue(gate.consistent(), () -> describe("gate reported an inconsistency", raw, partition, emitted.toString()));
        assertEquals(raw, gate.rawText(), "raw text must be kept unmodified");
    }

    private static String describe(String what, String raw, String partition, String emitted) {
        return what + "\n  raw=" + escape(raw) + "\n  partition=" + partition + "\n  emitted=" + escape(emitted);
    }

    private static String escape(String s) {
        StringBuilder sb = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            switch (c) {
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20 || c > 0x7e) {
                        sb.append(String.format("\\u%04X", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.append('"').toString();
    }

    private static String leadTrim(String s) {
        int i = 0;
        while (i < s.length() && s.charAt(i) <= ' ') {
            i++;
        }
        return s.substring(i);
    }

    private static boolean noSplitSurrogate(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= s.length() || !Character.isLowSurrogate(s.charAt(i + 1))) {
                    return false;
                }
                i++;
            } else if (Character.isLowSurrogate(c)) {
                return false;
            }
        }
        return true;
    }

    // ---- partition generators ---------------------------------------------------------

    static List<String> split(String s, int... cuts) {
        List<String> out = new ArrayList<>();
        int prev = 0;
        for (int c : cuts) {
            out.add(s.substring(prev, c));
            prev = c;
        }
        out.add(s.substring(prev));
        return out;
    }

    static List<String> oneCharChunks(String s) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < s.length(); i++) {
            out.add(String.valueOf(s.charAt(i)));
        }
        if (out.isEmpty()) {
            out.add("");
        }
        return out;
    }

    /** Positions next to characters that drive the gate's decisions. */
    static TreeSet<Integer> sensitivePositions(String s) {
        TreeSet<Integer> pos = new TreeSet<>();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ("[]`~\r\n\t ,".indexOf(c) >= 0 || Character.isSurrogate(c) || Character.isDigit(c) || c > 0x7e) {
                pos.add(i);
            }
        }
        for (int at = s.indexOf(TOKEN); at >= 0; at = s.indexOf(TOKEN, at + 1)) {
            for (int i = at; i <= at + TOKEN.length() && i <= s.length(); i++) {
                pos.add(i);
            }
        }
        return pos;
    }

    /** Larger chunks elsewhere, single-character chunks in a window around position p. */
    static List<String> windowAround(String s, int p, int radius) {
        int from = Math.max(0, p - radius);
        int to = Math.min(s.length(), p + radius + 1);
        List<String> out = new ArrayList<>();
        out.add(s.substring(0, from));
        for (int i = from; i < to; i++) {
            out.add(String.valueOf(s.charAt(i)));
        }
        out.add(s.substring(to));
        return out;
    }

    static List<String> randomChunks(String s, Random rnd) {
        List<String> out = new ArrayList<>();
        int i = 0;
        while (i < s.length()) {
            int size = rnd.nextInt(8);         // 0..7, empty chunks included
            int end = Math.min(s.length(), i + size);
            out.add(s.substring(i, end));
            i = end;
        }
        out.add("");
        return out;
    }

    private static void forEachInput(Consumer<String> body) {
        for (String raw : CORPUS) {
            body.accept(raw);
        }
    }

    private static final int[] MAX_IDS = {1, 3};

    // ---- partition tests over the corpus ----------------------------------------------

    @Test
    void wholeInputAsOneChunk() {
        forEachInput(raw -> {
            for (int maxId : MAX_IDS) {
                replay(raw, maxId, List.of(raw), "single chunk");
            }
        });
    }

    @Test
    void oneCharacterPerChunk() {
        forEachInput(raw -> {
            for (int maxId : MAX_IDS) {
                replay(raw, maxId, oneCharChunks(raw), "one char per chunk");
            }
        });
    }

    @Test
    void everyTwoWaySplit() {
        forEachInput(raw -> {
            for (int maxId : MAX_IDS) {
                for (int i = 0; i <= raw.length(); i++) {
                    replay(raw, maxId, split(raw, i), "2-way @" + i);
                }
            }
        });
    }

    @Test
    void everyThreeWaySplitForShortInputs() {
        forEachInput(raw -> {
            if (raw.length() > 80) {
                return;
            }
            for (int i = 0; i <= raw.length(); i++) {
                for (int j = i; j <= raw.length(); j++) {
                    replay(raw, 3, split(raw, i, j), "3-way @" + i + "," + j);
                }
            }
        });
    }

    @Test
    void singleCharacterWindowsAroundSensitivePositions() {
        forEachInput(raw -> {
            for (int maxId : MAX_IDS) {
                for (int p : sensitivePositions(raw)) {
                    replay(raw, maxId, windowAround(raw, p, 3), "window r=3 @" + p);
                }
            }
        });
    }

    @Test
    void seededRandomMultiChunkPartitions() {
        forEachInput(raw -> {
            for (int seed = 1; seed <= 150; seed++) {
                Random rnd = new Random(seed * 31L + raw.length());
                replay(raw, 3, randomChunks(raw, rnd), "random seed=" + seed);
            }
        });
    }

    // ---- generated inputs ---------------------------------------------------------------

    private static final String[] FRAGMENTS = {
            "Refunds", "use", "apply", "the", "order", "x", ".", ",", ":", "!",
            " ", " ", " ", "  ", "\t", "\n", "\n", "\r\n", "\n\n",
            "[1]", "[2]", "[3]", "[9]", "[0]", "[1, 9]", "[2,3]", "[1][9]", "[", "]", "[1", "1]",
            "`", "``", "```", "````", "~~~", "~~", "`code`", "``a`b``", "`x [9]`",
            "arr[1]", "foo()[2]", "(see [2])",
            "```java\n", "\n```\n", "~~~\n", "    ```\n",
            TOKEN, "**", "\"", "> ", "#", "- ",
            "\uD83D\uDE00", "\u00e9", "\u2026"
    };

    static String generate(Random rnd) {
        int n = 1 + rnd.nextInt(30);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
            sb.append(FRAGMENTS[rnd.nextInt(FRAGMENTS.length)]);
        }
        return sb.toString();
    }

    @Test
    void generatedInputsWithManyPartitions() {
        for (int seed = 1; seed <= 400; seed++) {
            Random rnd = new Random(seed);
            String raw = generate(rnd);
            for (int maxId : MAX_IDS) {
                replay(raw, maxId, oneCharChunks(raw), "generated seed=" + seed + " one char");
                for (int r = 0; r < 20; r++) {
                    replay(raw, maxId, randomChunks(raw, rnd), "generated seed=" + seed + " random#" + r);
                }
                for (int p : sensitivePositions(raw)) {
                    replay(raw, maxId, windowAround(raw, p, 2), "generated seed=" + seed + " window @" + p);
                }
            }
        }
    }

    // ---- commit-on-certainty ------------------------------------------------------------

    // Phase I: the gate no longer waits for the first valid citation (that delayed every answer by its first
    // sentence); it waits only while the text could still be the not-found token.

    @Test
    void textIsEmittedBeforeTheFirstCitationOnceItCannotBeTheToken() {
        String raw = "The refund flow starts in `Refund.apply` and continues [1]. More text [2].";
        StreamingTextGate gate = new StreamingTextGate(EXTRACTOR, 3);
        StringBuilder emitted = new StringBuilder();
        for (String c : oneCharChunks(raw)) {
            emitted.append(gate.accept(c));
        }
        // "T" alone could not start "NOT_FOUND_IN_REPO": the first word is out long before [1]
        StreamingTextGate early = new StreamingTextGate(EXTRACTOR, 3);
        assertEquals("The refund", early.accept("The refund "));      // a trailing blank waits for the next word
        assertTrue(early.committed());
        emitted.append(gate.finish(true, expected(raw, 3).answer()));
        assertEquals(expected(raw, 3).answer(), emitted.toString());
    }

    @Test
    void textThatCouldStillBeTheTokenIsHeld() {
        StreamingTextGate gate = new StreamingTextGate(EXTRACTOR, 3);
        assertEquals("", gate.accept("NOT_FOU"));
        assertEquals("", gate.accept("ND_IN_REPO"));
        assertFalse(gate.committed());
        assertEquals("NOT_FOUND_IN_REPOS", gate.accept("S "));        // no longer the token
        assertTrue(gate.committed());
    }

    @Test
    void uncitedAnswerIsStreamedProgressively() {
        String raw = "Refunds are processed by the apply method.";
        StreamingTextGate gate = new StreamingTextGate(EXTRACTOR, 3);
        StringBuilder emitted = new StringBuilder();
        for (String c : oneCharChunks(raw)) {
            emitted.append(gate.accept(c));
        }
        assertEquals(raw, emitted.toString(), "shown as it arrives, not only at finish");
        Expected exp = expected(raw, 3);
        assertTrue(exp.found(), "5A treats an uncited answer as found");
        assertEquals("", gate.finish(true, exp.answer()));
        assertTrue(gate.committed());
    }

    @Test
    void invalidOnlyCitationsAreStreamedWithoutTheInvalidMarkers() {
        // Same input as RagServiceTest#answerWithOnlyInvalidCitations... (two excerpts).
        String raw = "It is in [5] and [3, 4].";
        replay(raw, 2, oneCharChunks(raw), "one char");
        StreamingTextGate gate = new StreamingTextGate(EXTRACTOR, 2);
        StringBuilder emitted = new StringBuilder();
        for (String c : oneCharChunks(raw)) {
            emitted.append(gate.accept(c));
            assertFalse(emitted.toString().contains("[5"), "an invalid marker is never shown");
        }
        emitted.append(gate.finish(true, expected(raw, 2).answer()));
        assertEquals("It is in and .", emitted.toString());
    }

    @Test
    void aCitationInsideCodeIsShownAsCode() {
        String raw = "Code `x [1]` and\n```\ny [2]\n```\nthen plain words.";
        replay(raw, 3, oneCharChunks(raw), "one char");
    }

    @Test
    void aNotFoundAnswerThatAlreadyShowedTextIsRetracted() {
        String raw = "Sorry, " + TOKEN + " for this question.";
        Expected exp = expected(raw, 3);
        assertFalse(exp.found());
        StreamingTextGate gate = new StreamingTextGate(EXTRACTOR, 3);
        StringBuilder emitted = new StringBuilder();
        for (String c : oneCharChunks(raw)) {
            emitted.append(gate.accept(c));
        }
        assertTrue(emitted.toString().startsWith("Sorry, "), "shown while streaming");
        assertEquals("", gate.finish(false, null));
        assertTrue(gate.retracted(), "the done event replaces the shown text");
        assertTrue(gate.consistent(), "a retraction is expected, not an inconsistency");
    }

    // ---- liveness: code is streamed without waiting for the line to end ------------------

    @Test
    void openFenceBodyIsStreamedMidLine() {
        StreamingTextGate gate = new StreamingTextGate(EXTRACTOR, 3);
        StringBuilder emitted = new StringBuilder();
        emitted.append(gate.accept("Cited [1].\n```java\n"));
        emitted.append(gate.accept("int total = items[0] + arr[9"));
        assertTrue(emitted.toString().endsWith("int total = items[0] + arr[9"),
                "inside an open fence everything is code and can be shown immediately");
    }

    @Test
    void tildeFenceOpenerLineIsTreatedAsCodeImmediately() {
        String raw = "Cited [1].\n~~~ info `open [9]\nbody [9]\n~~~\nafter [9] end";
        StreamingTextGate gate = new StreamingTextGate(EXTRACTOR, 3);
        String emitted = gate.accept("Cited [1].\n~~~ info `open [9");
        assertTrue(emitted.endsWith("~~~ info `open [9"),
                "a tilde opener line is code: no need to wait for the backtick or the bracket");
        replay(raw, 3, oneCharChunks(raw), "one char");
    }

    // ---- not-found semantics (unchanged 5A rules) ----------------------------------------

    @Test
    void notFoundShapesEmitNothing() {
        for (String raw : List.of(TOKEN, "  " + TOKEN + " \n", "**" + TOKEN + "**", "`" + TOKEN + "`",
                TOKEN + ".", "\"" + TOKEN + "\"", "> " + TOKEN, "Sorry, " + TOKEN + " for this question.")) {
            Expected exp = expected(raw, 3);
            assertFalse(exp.found(), "5A says not found: " + raw);
            replay(raw, 3, oneCharChunks(raw), "one char");
        }
    }

    @Test
    void tokenFollowedByALaterValidCitationIsFoundAndNothingLeaksEarly() {
        String raw = TOKEN + " for emails, but refunds use apply [1].";
        Expected exp = expected(raw, 3);
        assertTrue(exp.found(), "5A: token with a valid citation is found");

        StreamingTextGate gate = new StreamingTextGate(EXTRACTOR, 3);
        // Phase I: held while it could still be the bare token, i.e. through "NOT_FOUND_IN_REPO" and the blank
        int commitPoint = (TOKEN + " f").length();
        StringBuilder emitted = new StringBuilder();
        for (int i = 0; i < raw.length(); i++) {
            emitted.append(gate.accept(String.valueOf(raw.charAt(i))));
            if (i + 1 < commitPoint) {
                assertEquals("", emitted.toString(), "held while it could be the token (i=" + i + ")");
            }
        }
        emitted.append(gate.finish(true, exp.answer()));
        // D2 deferred: 5A keeps the token in a found answer, and the stream mirrors it exactly.
        assertEquals(exp.answer(), emitted.toString());
        assertTrue(emitted.toString().contains(TOKEN));
    }

    @Test
    void tokenAfterCommitIsMirroredExactlyAs5A() {
        String raw = "Refunds use apply [1]. " + TOKEN + " for emails.";
        Expected exp = expected(raw, 3);
        assertTrue(exp.found());
        assertEquals(raw, exp.answer(), "current 5A answer keeps the token (D2 deferred)");
        replay(raw, 3, oneCharChunks(raw), "one char");
    }

    @Test
    void nearMissTokenWithCitationIsFound() {
        String raw = TOKEN + "SITORY [1]";
        assertTrue(expected(raw, 3).found());
        replay(raw, 3, oneCharChunks(raw), "one char");
    }

    // ---- trimming ---------------------------------------------------------------------

    @Test
    void fourSpaceFenceIsJudgedAfterLeadingTrimLike5A() {
        String raw = "    ```\nx [9]\n```\nok [1]";
        assertNotEquals(EXTRACTOR.sanitize(raw, 3), EXTRACTOR.sanitize(raw.trim(), 3),
                "the case only matters because extractText() trims before sanitizing");
        replay(raw, 3, oneCharChunks(raw), "one char");
        replay(raw, 3, List.of(raw), "single chunk");
    }

    @Test
    void emptyAndWhitespaceOnlyOutputMatch5A() {
        for (String raw : List.of("", "   \n\t ")) {
            Expected exp = expected(raw, 3);
            assertTrue(exp.found(), "5A: empty text is found with an empty answer");
            assertEquals("", exp.answer());
            replay(raw, 3, oneCharChunks(raw), "one char");
        }
    }

    // ---- robustness -------------------------------------------------------------------

    @Test
    void theGapLineIsStreamedAfterACitedAnswer() {
        // answer-policy fix issue 1: the final uncited gap line is part of the streamed answer
        String raw = "Refunds go through `refundService.process` [1].\n"
                + "Not shown in the indexed code: how `RefundAudit` stores history.";
        replay(raw, 3, oneCharChunks(raw), "one char");
        replay(raw, 3, List.of(raw), "single chunk");
        for (int i = 1; i < raw.length(); i++) {
            replay(raw, 3, List.of(raw.substring(0, i), raw.substring(i)), "2-way @" + i);
        }
        assertTrue(expected(raw, 3).found());
        assertEquals(raw, expected(raw, 3).answer());
    }

    @Test
    void anAnswerThatIsOnlyTheGapLineStreamsNothing() {
        String raw = "Not shown in the indexed code: how refunds are audited.";
        assertFalse(expected(raw, 3).found());
        replay(raw, 3, oneCharChunks(raw), "one char");
        replay(raw, 3, List.of(raw), "single chunk");
    }

    @Test
    void nullChunksAreIgnored() {
        StreamingTextGate gate = new StreamingTextGate(EXTRACTOR, 3);
        assertEquals("", gate.accept(null));
        assertFalse(gate.sawText());
        assertEquals("", gate.accept(""));
        assertTrue(gate.sawText(), "an empty chunk still counts as text");
    }

    @Test
    void surrogatePairsAreNeverSplitAcrossEmissions() {
        String raw = "Cited [1] \uD83D\uDE00\uD83D\uDE00 emoji [2]\uD83D\uDE00 end.";
        replay(raw, 3, oneCharChunks(raw), "one char");
        StreamingTextGate gate = new StreamingTextGate(EXTRACTOR, 3);
        gate.accept("Cited [1] x\uD83D");
        assertFalse(Character.isHighSurrogate(gate.emitted().charAt(gate.emitted().length() - 1)));
    }

    @Test
    void specialLineTerminatorStopsProgressiveEmissionButFinishCompletes() {
        String raw = "Para [1] first.\u2028next [9] and [2].";
        StreamingTextGate gate = new StreamingTextGate(EXTRACTOR, 3);
        String before = gate.accept("Para [1] first.");
        assertTrue(gate.committed());
        assertEquals("Para [1] first.", before);
        assertEquals("", gate.accept("\u2028next [9] and [2]."));
        Expected exp = expected(raw, 3);
        String rest = gate.finish(true, exp.answer());
        assertEquals(exp.answer(), before + rest);
        assertTrue(gate.consistent());
    }

    @Test
    void finishReportsInconsistencyInsteadOfEmittingContradictoryText() {
        StreamingTextGate gate = new StreamingTextGate(EXTRACTOR, 3);
        String first = gate.accept("Refunds use apply [1]. More");
        assertFalse(first.isEmpty());
        assertEquals("", gate.finish(true, "Something else entirely"));
        assertFalse(gate.consistent());

        // Phase I: shown text followed by a not-found result is an expected retraction (the done event replaces the
        // text), no longer reported as an inconsistency
        StreamingTextGate gate2 = new StreamingTextGate(EXTRACTOR, 3);
        gate2.accept("Refunds use apply [1]. More");
        assertEquals("", gate2.finish(false, null));
        assertTrue(gate2.consistent());
        assertTrue(gate2.retracted());
    }

    @Test
    void gateCannotBeUsedAfterFinish() {
        StreamingTextGate gate = new StreamingTextGate(EXTRACTOR, 3);
        gate.finish(true, "");
        assertThrows(IllegalStateException.class, () -> gate.accept("x"));
        assertThrows(IllegalStateException.class, () -> gate.finish(true, ""));
    }

    @Test
    void lettersHelperMatchesTheTokenLetters() {
        assertEquals("notfoundinrepo", StreamingTextGate.letters(TOKEN));
        assertEquals("notfou", StreamingTextGate.letters("**NOT_FOU"));
        assertEquals("", StreamingTextGate.letters("[1] 2 `*`"));
    }
}
