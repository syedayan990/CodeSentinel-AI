package in.CodeSentinel.CodeSentinel_AI.optimize;

import in.CodeSentinel.CodeSentinel_AI.rag.api.Citation;
import in.CodeSentinel.CodeSentinel_AI.repos.Repo;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/** Part 10: only PURE location questions are recognized; overloads and constructors merge; the text is index-only. */
class SymbolIndexToolTest {

    @Test
    void pureLocationQuestionsNameTheirSymbol() {
        assertThat(SymbolIndexTool.target("Where is OwnerController?"))
                .contains(new SymbolIndexTool.SymbolTarget("OwnerController", null));
        assertThat(SymbolIndexTool.target("where is the `PetValidator` class defined"))
                .contains(new SymbolIndexTool.SymbolTarget("PetValidator", null));
        assertThat(SymbolIndexTool.target("OwnerController kahan hai?"))
                .contains(new SymbolIndexTool.SymbolTarget("OwnerController", null));
        assertThat(SymbolIndexTool.target("VetController kis file me hai?"))
                .contains(new SymbolIndexTool.SymbolTarget("VetController", null));
        assertThat(SymbolIndexTool.target("Which file defines OwnerController.processFindForm()?"))
                .contains(new SymbolIndexTool.SymbolTarget("processFindForm", "OwnerController"));
        assertThat(SymbolIndexTool.target("find OwnerController#initCreationForm"))
                .contains(new SymbolIndexTool.SymbolTarget("initCreationForm", "OwnerController"));
    }

    @Test
    void anythingMoreThanALocationIsNotASymbolQuestion() {
        for (String q : List.of("Where is OwnerController and what does it do?", "What does OwnerController do?",
                "How does OwnerController find owners?", "Where is it?", "where is the file", "Where is",
                "Where is " + "A".repeat(170), "")) {
            assertThat(SymbolIndexTool.target(q)).as(q).isEqualTo(Optional.empty());
        }
        assertThat(SymbolIndexTool.target(null)).isEmpty();
    }

    @Test
    void overviewQuestionsAreNeverSymbolLookups() {
        // answer-policy fix issue 4/10: the shortcut must not catch overview or Hinglish "explain" questions
        for (String q : List.of("explain this repo", "find the project structure", "where is the setup?",
                "project kya karta hai", "architecture samjhao", "where are the REST endpoints?",
                "locate the dependencies")) {
            assertThat(SymbolIndexTool.target(q)).as(q).isEmpty();
        }
    }

    @Test
    void aTypesCitationRangeIsItsExtentNotOnlyTheHeaderOfItsTypeChunk() {
        // TYPE chunks are header-only since the answer-policy fix (issue 5). The type's end line comes from the TYPE
        // header chunk that contains the declaration line OR the last member chunk ("Type." + member) of that file.
        for (String sql : List.of(SymbolIndexTool.LOOKUP, SymbolIndexTool.LOOKUP_IGNORE_CASE)) {
            assertThat(sql)
                    .contains("SELECT max(c.end_line)")
                    .contains("c.start_line <= s.line_number")
                    .contains("c.end_line >= s.line_number")
                    .contains("left(c.symbol_name, char_length(s.name) + 1) = s.name || '.'")
                    .contains("s.kind IN ('CLASS', 'INTERFACE', 'ENUM', 'RECORD', 'ANNOTATION')")
                    .contains("WHERE c.repo_id = s.repo_id")
                    .doesNotContain("c.start_line = s.line_number");
        }
    }

    @Test
    void aTypeCitationSpansFromItsDeclarationToTheReportedExtent() {
        ScriptedJdbc jdbc = new ScriptedJdbc();
        // OwnerController declared at line 40 (first annotation); header chunk ends at 44, last method chunk at 210
        jdbc.rowsBySql.put(SymbolIndexTool.LOOKUP, List.of(new SymbolIndexTool.Row("OwnerController", "CLASS", null,
                "src/main/java/o/OwnerController.java", 40, 210)));

        Optional<SymbolIndexTool.Answer> a = new SymbolIndexTool(jdbc).answer(7L, repo(),
                new SymbolIndexTool.SymbolTarget("OwnerController", null));

        assertThat(a).isPresent();
        Citation c = a.get().citations().get(0);
        assertThat(c.startLine()).isEqualTo(40);
        assertThat(c.endLine()).isEqualTo(210);
        assertThat(c.url()).endsWith("#L40-L210");
    }

    @Test
    void overloadsCountOnceAndATypesConstructorIsDropped() {
        List<SymbolIndexTool.Row> rows = List.of(
                new SymbolIndexTool.Row("OwnerController", "CLASS", null, "src/OwnerController.java", 10, 120),
                new SymbolIndexTool.Row("OwnerController", "CONSTRUCTOR", "OwnerController", "src/OwnerController.java", 20, null),
                new SymbolIndexTool.Row("save", "METHOD", "Repo", "src/Repo.java", 5, null),
                new SymbolIndexTool.Row("save", "METHOD", "Repo", "src/Repo.java", 9, null));
        List<SymbolIndexTool.Row> merged = SymbolIndexTool.mergeOverloads(rows);
        assertThat(merged).extracting(SymbolIndexTool.Row::kind).containsExactly("CLASS", "METHOD");
        assertThat(merged.get(1).line()).isEqualTo(5);
    }

    @Test
    void theAnswerTextIsBuiltFromIndexFieldsOnly() {
        assertThat(SymbolIndexTool.text(List.of(new SymbolIndexTool.Row("OwnerController", "CLASS", null,
                "src/OwnerController.java", 10, 120))))
                .isEqualTo("`OwnerController` is a class in `src/OwnerController.java`, declared at line 10 [1].");
        assertThat(SymbolIndexTool.text(List.of(
                new SymbolIndexTool.Row("save", "METHOD", "OwnerRepository", "src/OwnerRepository.java", 5, null),
                new SymbolIndexTool.Row("save", "METHOD", "PetRepository", "src/PetRepository.java", 7, null))))
                .isEqualTo("`save` is declared in 2 places:\n"
                        + "- `save` is a method of `OwnerRepository` in `src/OwnerRepository.java`, declared at line 5 [1]\n"
                        + "- `save` is a method of `PetRepository` in `src/PetRepository.java`, declared at line 7 [2]");
        assertThat(SymbolIndexTool.text(List.of(new SymbolIndexTool.Row("Owner", "INTERFACE", null, "src/O.java", 1,
                null)))).startsWith("`Owner` is an interface");
    }

    // ------------------------------------------------------------------ lookup limits (fail closed)

    private static final String SHA = "0123456789abcdef0123456789abcdef01234567";
    private static final long USER = 7L;

    /** Returns scripted rows per query and records every query's arguments; no database. */
    static final class ScriptedJdbc extends JdbcTemplate {
        final Map<String, List<SymbolIndexTool.Row>> rowsBySql = new HashMap<>();
        final List<String> sqls = new ArrayList<>();
        final List<Object[]> args = new ArrayList<>();

        @Override
        @SuppressWarnings("unchecked")
        public <T> List<T> query(String sql, RowMapper<T> rowMapper, Object... params) {
            sqls.add(sql);
            args.add(params);
            return (List<T>) rowsBySql.getOrDefault(sql, List.of());
        }
    }

    private static Repo repo() {
        Repo repo = new Repo(USER, 555L, "octo/petclinic", "main", false);
        ReflectionTestUtils.setField(repo, "id", 10L);
        repo.markReady(SHA);
        return repo;
    }

    private static List<SymbolIndexTool.Row> overloadsOfOneMethod(int count) {
        List<SymbolIndexTool.Row> rows = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            rows.add(new SymbolIndexTool.Row("save", "METHOD", "OwnerRepository", "src/OwnerRepository.java", 10 + i,
                    null));
        }
        return rows;
    }

    @Test
    void aLookupThatReachesTheQueryLimitFallsBackEvenIfItWouldMergeToOneSymbol() {
        ScriptedJdbc jdbc = new ScriptedJdbc();
        jdbc.rowsBySql.put(SymbolIndexTool.LOOKUP, overloadsOfOneMethod(SymbolIndexTool.QUERY_LIMIT));
        SymbolIndexTool tool = new SymbolIndexTool(jdbc);

        assertThat(tool.answer(USER, repo(), new SymbolIndexTool.SymbolTarget("save", "OwnerRepository"))).isEmpty();
        assertThat(jdbc.args.get(0)[10]).isEqualTo(SymbolIndexTool.QUERY_LIMIT);
    }

    @Test
    void belowTheQueryLimitOverloadsStillMergeIntoOneAnswer() {
        ScriptedJdbc jdbc = new ScriptedJdbc();
        jdbc.rowsBySql.put(SymbolIndexTool.LOOKUP, overloadsOfOneMethod(SymbolIndexTool.QUERY_LIMIT - 1));
        SymbolIndexTool tool = new SymbolIndexTool(jdbc);

        Optional<SymbolIndexTool.Answer> answer =
                tool.answer(USER, repo(), new SymbolIndexTool.SymbolTarget("save", "OwnerRepository"));

        assertThat(answer).isPresent();
        assertThat(answer.get().citations()).hasSize(1);
        assertThat(answer.get().citations().get(0).startLine()).isEqualTo(10);        // the first declaration
        assertThat(answer.get().text()).isEqualTo("`save` is a method of `OwnerRepository` in "
                + "`src/OwnerRepository.java`, declared at line 10 [1].");
    }

    @Test
    void theCaseInsensitiveLookupReachingTheQueryLimitAlsoFallsBack() {
        ScriptedJdbc jdbc = new ScriptedJdbc();
        jdbc.rowsBySql.put(SymbolIndexTool.LOOKUP_IGNORE_CASE, overloadsOfOneMethod(SymbolIndexTool.QUERY_LIMIT));
        SymbolIndexTool tool = new SymbolIndexTool(jdbc);

        assertThat(tool.answer(USER, repo(), new SymbolIndexTool.SymbolTarget("SAVE", null))).isEmpty();
        assertThat(jdbc.sqls).containsExactly(SymbolIndexTool.LOOKUP, SymbolIndexTool.LOOKUP_IGNORE_CASE);
        assertThat(jdbc.args.get(1)).containsExactly(10L, "SAVE", USER, SymbolIndexTool.QUERY_LIMIT);

        jdbc.rowsBySql.put(SymbolIndexTool.LOOKUP_IGNORE_CASE, overloadsOfOneMethod(SymbolIndexTool.QUERY_LIMIT - 1));
        assertThat(tool.answer(USER, repo(), new SymbolIndexTool.SymbolTarget("SAVE", null))).isPresent();
    }

    @Test
    void moreThanMaxSymbolsDistinctDeclarationsFallBack() {
        List<SymbolIndexTool.Row> rows = new ArrayList<>();
        for (int i = 0; i <= SymbolIndexTool.MAX_SYMBOLS; i++) {
            rows.add(new SymbolIndexTool.Row("save", "METHOD", "Repo" + i, "src/Repo" + i + ".java", 5, null));
        }
        assertThat(rows.size()).isGreaterThan(SymbolIndexTool.MAX_SYMBOLS).isLessThan(SymbolIndexTool.QUERY_LIMIT);
        ScriptedJdbc jdbc = new ScriptedJdbc();
        jdbc.rowsBySql.put(SymbolIndexTool.LOOKUP, rows);

        assertThat(new SymbolIndexTool(jdbc).answer(USER, repo(), new SymbolIndexTool.SymbolTarget("save", null)))
                .isEmpty();
    }

    @Test
    void theLookupFiltersByRepositoryAndOwnerAndNumbersCitationsInOrder() {
        ScriptedJdbc jdbc = new ScriptedJdbc();
        jdbc.rowsBySql.put(SymbolIndexTool.LOOKUP, List.of(
                new SymbolIndexTool.Row("save", "METHOD", "OwnerRepository", "src/OwnerRepository.java", 5, null),
                new SymbolIndexTool.Row("save", "METHOD", "PetRepository", "src/PetRepository.java", 7, null)));

        SymbolIndexTool.Answer answer = new SymbolIndexTool(jdbc)
                .answer(USER, repo(), new SymbolIndexTool.SymbolTarget("save", null)).orElseThrow();

        Object[] params = jdbc.args.get(0);
        assertThat(params).hasSize(11);
        assertThat(params[8]).isEqualTo(10L);           // s.repo_id = ?
        assertThat(params[9]).isEqualTo(USER);          // r.user_id = ? (repository owner)
        assertThat(SymbolIndexTool.LOOKUP).contains("JOIN repos r ON r.id = s.repo_id").contains("r.user_id = ?");
        assertThat(SymbolIndexTool.LOOKUP_IGNORE_CASE).contains("JOIN repos r ON r.id = s.repo_id")
                .contains("r.user_id = ?");
        assertThat(answer.citations()).extracting(Citation::id).containsExactly(1, 2);
        assertThat(answer.citations()).extracting(Citation::filePath)
                .containsExactly("src/OwnerRepository.java", "src/PetRepository.java");
        assertThat(answer.citations()).allMatch(c -> c.url().contains("/blob/" + SHA + "/"));
        assertThat(answer.text()).contains("[1]").contains("[2]");
    }

    // ------------------------------------------------------------------ Markdown-safe paths

    @Test
    void aPathWithBackticksAndLineBreaksStaysInsideOneCodeSpanOnOneLine() {
        String path = "src/a``b`\n- [9] injected line\r\tx\u001b.java";
        String text = SymbolIndexTool.text(List.of(new SymbolIndexTool.Row("Evil", "CLASS", null, path, 3, null)));

        assertThat(text).isEqualTo("`Evil` is a class in ```src/a``b`\\n- [9] injected line\\r\\tx\\u001b.java```, "
                + "declared at line 3 [1].");
        assertThat(text).doesNotContain("\n").doesNotContain("\r").doesNotContain("\t").doesNotContain("\u001b");
    }

    @Test
    void codeSpansUseALongerDelimiterAndPadContentThatTouchesABacktick() {
        assertThat(SymbolIndexTool.codeSpan("src/Plain.java")).isEqualTo("`src/Plain.java`");
        assertThat(SymbolIndexTool.codeSpan("a`b")).isEqualTo("``a`b``");
        assertThat(SymbolIndexTool.codeSpan("a```b")).isEqualTo("````a```b````");
        assertThat(SymbolIndexTool.codeSpan("`edge`")).isEqualTo("`` `edge` ``");
        assertThat(SymbolIndexTool.codeSpan("a b\u0085c")).isEqualTo("`a\\u2028b\\u0085c`");
    }
}
