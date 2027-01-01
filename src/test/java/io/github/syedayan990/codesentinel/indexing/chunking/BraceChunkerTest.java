package io.github.syedayan990.codesentinel.indexing.chunking;

import io.github.syedayan990.codesentinel.indexing.Language;
import org.junit.jupiter.api.Test;

import static io.github.syedayan990.codesentinel.indexing.chunking.PythonChunkerTest.fixture;
import static io.github.syedayan990.codesentinel.indexing.chunking.PythonChunkerTest.assertEachSymbolLiesInItsChunk;
import static io.github.syedayan990.codesentinel.indexing.chunking.PythonChunkerTest.outline;
import static io.github.syedayan990.codesentinel.indexing.chunking.PythonChunkerTest.symbols;
import static org.assertj.core.api.Assertions.assertThat;

class BraceChunkerTest {

    private final BraceChunker chunker = new BraceChunker(new LineChunker());

    private ChunkResult chunk(String name, Language language) {
        return chunker.chunk("chunking/" + name, fixture(name), language);
    }

    private static CodeChunk named(ChunkResult r, String chunkType, String symbol) {
        return r.chunks().stream().filter(c -> chunkType.equals(c.chunkType()) && symbol.equals(c.symbolName()))
                .findFirst().orElseThrow();
    }

    @Test
    void javaScriptFunctionsClassesAndArrowsAreUnitsAndBracesInStringsTemplatesRegexAndCommentsDoNotCount() {
        assertThat(outline(chunk("app.js", Language.JAVASCRIPT))).containsExactly(
                "LINES null 1-5",                  // import, a string and a template literal holding braces
                "METHOD add 6-11",                 // its JSDoc attached; a brace in a comment ignored
                "METHOD default 13-15",            // export default function
                "METHOD stream 17-21",             // async generator
                "TYPE Counter 23-23",
                "LINES Counter 23-24",             // class header and its private field
                "METHOD Counter.create 25-27",     // static
                "METHOD Counter.value 29-31",      // get
                "METHOD Counter.value 33-35",      // set
                "METHOD Counter.increment 37-39",  // arrow-function field
                "METHOD double 42-44",
                "LINES null 45-46",                // an expression arrow and a regex holding a brace
                "METHOD helper 47-49");            // module.exports.helper = function
    }

    @Test
    void aClassOverviewListsItsMethods() {
        assertThat(named(chunk("app.js", Language.JAVASCRIPT), "TYPE", "Counter").content()).isEqualTo("""
                CLASS Counter (chunking/app.js)
                Declaration: class Counter extends Base
                Methods:
                  static create()
                  get value()
                  set value(v)
                  increment = () =>
                """);
    }

    @Test
    void jsxComponentsWithAParenthesisedBodyAreUnitsButOneLineArrowsAreNot() {
        ChunkResult r = chunk("Component.jsx", Language.JAVASCRIPT);

        assertThat(outline(r)).containsExactly(
                "LINES null 1-2", "METHOD Button 3-7", "METHOD App 9-17", "LINES null 18-20");
        assertThat(named(r, "METHOD", "Button").content()).startsWith("export const Button").endsWith(");");
    }

    @Test
    void typeScriptInterfacesTypesEnumsGenericsModifiersAndNamespacesAreUnits() {
        assertThat(outline(chunk("models.ts", Language.TYPESCRIPT))).containsExactly(
                "TYPE User 1-1", "LINES User 1-4",
                "TYPE Point 6-6", "LINES Point 6-9",
                "LINES null 10-12",                // a union type alias stays a line chunk
                "TYPE Color 13-13", "LINES Color 13-16",
                "METHOD first 18-20",              // generic function
                "TYPE Repo 22-22",                 // a brace inside the type parameters is not the body
                "LINES Repo 22-24",
                "METHOD Repo.constructor 25-25",
                "METHOD Repo.find 27-29",          // modifiers and a generic return type
                "LINES Repo 30-32",                // an abstract member has no body
                "TYPE Geometry 34-34", "LINES Geometry 34-34",
                "METHOD Geometry.area 35-37",
                "TYPE UserApi 40-40", "LINES UserApi 40-40",
                "METHOD UserApi.getUser 41-43",    // Promise<{ name: string }>: a brace inside a type argument
                "METHOD load 46-48",               // Record<string, { id: number }>
                "METHOD point 50-52");             // an object return type, then the body
    }

    @Test
    void aTsxComponentAndAnObjectTypedParameterAreRead() {
        assertThat(outline(chunk("Widget.tsx", Language.TYPESCRIPT))).containsExactly(
                "LINES null 1-2", "TYPE Props 3-3", "LINES Props 3-3", "METHOD Widget 5-9", "METHOD Panel 11-13");
    }

    @Test
    void goFunctionsMethodsTypesGenericsRawStringsAndRunesAreRead() {
        ChunkResult r = chunk("server.go", Language.GO);

        assertThat(outline(r)).containsExactly(
                "LINES null 1-4",
                "TYPE Server 5-6", "LINES Server 5-9",    // its doc comment attached
                "TYPE Handler 11-11", "LINES Handler 11-13",
                "METHOD NewServer 15-18",
                "METHOD Server.Name 20-22",                // value receiver; braces in a format string
                "METHOD Server.Route 24-29",               // pointer receiver; a rune and a raw string hold braces
                "METHOD Map 31-37");                       // type parameters
        assertThat(named(r, "TYPE", "Server").content()).isEqualTo("""
                STRUCT Server (chunking/server.go)
                Declaration: type Server struct
                Methods:
                  func (s Server) Name() string
                  func (s *Server) Route(path string) string
                """);
        assertThat(r.chunks()).allSatisfy(c -> assertThat(c.language()).isEqualTo("go"));
    }

    @Test
    void unbalancedBracesGiveTodaysLineWindows() {
        String source = fixture("unbalanced.js");

        assertThat(chunker.chunk("u.js", source, Language.JAVASCRIPT))
                .isEqualTo(new LineChunker().chunk("u.js", source, "javascript"));
        assertThat(chunker.chunk("u.js", source, Language.JAVASCRIPT).symbols()).isEmpty();
        assertThat(chunker.chunk("c.js", "const a = 1;\nconsole.log(a);\n", Language.JAVASCRIPT).symbols()).isEmpty();
    }

    @Test
    void javaScriptSymbolsNameFunctionsMethodsAndClassesButNotAnAnonymousDefaultExport() {
        ChunkResult app = chunk("app.js", Language.JAVASCRIPT);

        assertThat(symbols(app)).containsExactly(
                "FUNCTION add null 9",             // the function line, below its JSDoc
                "FUNCTION stream null 17",         // export default function (line 13) has no name to ask for
                "CLASS Counter null 23",
                "METHOD create Counter 25",
                "METHOD value Counter 29",         // getter and setter: the symbol index merges them
                "METHOD value Counter 33",
                "METHOD increment Counter 37",
                "FUNCTION double null 42",
                "FUNCTION helper null 47");
        assertEachSymbolLiesInItsChunk(app);

        ChunkResult jsx = chunk("Component.jsx", Language.JAVASCRIPT);
        assertThat(symbols(jsx)).containsExactly("FUNCTION Button null 3", "FUNCTION App null 9");
        assertEachSymbolLiesInItsChunk(jsx);
    }

    @Test
    void typeScriptSymbolsKeepTheirOwnKinds() {
        ChunkResult models = chunk("models.ts", Language.TYPESCRIPT);

        assertThat(symbols(models)).containsExactly(
                "INTERFACE User null 1", "TYPE Point null 6", "ENUM Color null 13",
                "FUNCTION first null 18",
                "CLASS Repo null 22", "METHOD constructor Repo 25", "METHOD find Repo 27",
                "NAMESPACE Geometry null 34", "METHOD area Geometry 35",
                "CLASS UserApi null 40", "METHOD getUser UserApi 41",
                "FUNCTION load null 46", "FUNCTION point null 50");
        assertThat(models.symbols().get(0).signature()).isEqualTo("export interface User");
        assertEachSymbolLiesInItsChunk(models);

        ChunkResult widget = chunk("Widget.tsx", Language.TYPESCRIPT);
        assertThat(symbols(widget)).containsExactly(
                "TYPE Props null 3", "FUNCTION Widget null 5", "FUNCTION Panel null 11");
        assertEachSymbolLiesInItsChunk(widget);
    }

    @Test
    void goMethodsAreNamedByTheirReceiverAsParent() {
        ChunkResult r = chunk("server.go", Language.GO);

        assertThat(symbols(r)).containsExactly(
                "STRUCT Server null 6",            // the type line, below its doc comment
                "INTERFACE Handler null 11",
                "FUNCTION NewServer null 16",
                "METHOD Name Server 20",
                "METHOD Route Server 24",
                "FUNCTION Map null 31");
        assertThat(r.symbols()).allSatisfy(s -> assertThat(s.filePath()).isEqualTo("chunking/server.go"));
        assertEachSymbolLiesInItsChunk(r);
    }

    @Test
    void anOversizedFunctionIsSplitIntoWindowsThatKeepItsLines() {
        String big = "function big() {\n" + "  work();\n".repeat(198) + "}\n";

        assertThat(outline(chunker.chunk("big.js", big, Language.JAVASCRIPT))).containsExactly(
                "METHOD big 1-80", "METHOD big 66-145", "METHOD big 131-200");
    }

    @Test
    void chunkingTheSameFileTwiceGivesTheSameChunks() {
        assertThat(chunk("models.ts", Language.TYPESCRIPT)).isEqualTo(chunk("models.ts", Language.TYPESCRIPT));
    }

    @Test
    void functionsAssignedToAnObjectsMembersAreUnitsNamedAfterTheObject() {
        ChunkResult r = chunk("response.js", Language.JAVASCRIPT);

        assertThat(outline(r)).containsExactly(
                "LINES null 1-5",                  // module.exports = res is not an API member
                "METHOD res.send 6-15",            // its JSDoc attached
                "METHOD res.json 17-20",
                "METHOD Response.status 22-25",    // a prototype method is named after its constructor
                "METHOD res.sendFile 27-29",       // async function
                "METHOD res.location 31-34",       // arrow with a block body
                "METHOD req.get 36-38",            // a chained assignment is one unit
                "LINES null 39-41");               // a one-line expression arrow stays a line chunk
        assertThat(symbols(r)).containsExactly(
                "METHOD send res 9", "METHOD json res 17", "METHOD status Response 22", "METHOD sendFile res 27",
                "METHOD location res 31", "METHOD get req 36", "METHOD header req 36");
        assertEachSymbolLiesInItsChunk(new ChunkResult(r.chunks(), r.symbols().subList(0, 6)));
        // the alias points into the one chunk of its assignment
        CodeChunk get = named(r, "METHOD", "req.get");
        assertThat(r.symbols().get(6).lineNumber()).isBetween(get.startLine(), get.endLine());
    }
}
