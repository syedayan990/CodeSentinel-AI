package io.github.syedayan990.codesentinel.rag;

import io.github.syedayan990.codesentinel.rag.TechnologyCheck.Asked;
import io.github.syedayan990.codesentinel.rag.TechnologyCheck.ProjectFile;
import io.github.syedayan990.codesentinel.rag.api.Citation;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementSetter;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.jdbc.core.RowCallbackHandler;

import java.sql.ResultSet;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.stream.IntStream;

import static io.github.syedayan990.codesentinel.rag.RagTestFixtures.SHA;
import static io.github.syedayan990.codesentinel.rag.RagTestFixtures.repo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Usage questions, the dependency readers and the deterministic answer. Mocked JDBC, no model. */
class TechnologyCheckTest {

    private static final long USER = 7L;
    private static final long REPO = 10L;

    private static Asked asked(String question) {
        return TechnologyCheck.asked(question).orElseThrow(() -> new AssertionError(question));
    }

    @Test
    void englishAndHinglishUsageQuestionsNameOneTechnology() {
        for (String q : List.of("Does this project use Kafka?", "does it use kafka", "Does requests use Kafka?",
                "Do we depend on Kafka?", "Does the app connect to kafka?", "Is Kafka used here?",
                "is kafka used in this project?", "Does it use the Kafka client?")) {
            assertThat(asked(q)).as(q).satisfies(a -> {
                assertThat(a.name()).isEqualTo("Kafka");
                assertThat(a.hinglish()).isFalse();
            });
        }
        for (String q : List.of("kya isme Redis use hua hai?", "kya is project me redis use hota hai",
                "Redis use hota hai kya?", "isme redis use kiya hai kya")) {
            assertThat(asked(q)).as(q).satisfies(a -> {
                assertThat(a.name()).isEqualTo("Redis");
                assertThat(a.hinglish()).isTrue();
            });
        }
        assertThat(asked("Does it use Next.js?").name()).isEqualTo("Next.js");
        assertThat(asked("does it use nextjs").name()).isEqualTo("Next.js");
        assertThat(asked("Does this project use spring boot?").name()).isEqualTo("Spring Boot");
        assertThat(asked("Does it use ioredis?").name()).as("an alias names its technology").isEqualTo("Redis");
    }

    @Test
    void ordinaryQuestionsConceptsAndSeveralTechnologiesAreNotUsageChecks() {
        for (String q : List.of("How does the Redis client connect?", "Where is Kafka configured?",
                "Explain how retries work", "Does it use Kafka or RabbitMQ?", "Does it use Kafka and Redis?",
                "Does it use caching?", "Does it use authentication?", "Is it used here?",
                "Does it use the thing we talked about?", "What does Session.send use?", "")) {
            assertThat(TechnologyCheck.asked(q)).as(q).isEmpty();
        }
        assertThat(TechnologyCheck.asked(null)).isEmpty();
    }

    @Test
    void aTechnologyOutsideTheGlossaryIsStillAskedByItsOwnName() {
        Asked a = asked("Does it use Sentry?");

        assertThat(a.name()).isEqualTo("Sentry");
        assertThat(a.known()).isNull();
    }

    @Test
    void theGlossaryHasFortyNamedOneLineDefinitions() {
        assertThat(TechnologyCheck.GLOSSARY).hasSize(40);
        assertThat(new HashSet<>(TechnologyCheck.GLOSSARY.stream().map(TechnologyCheck.Technology::name).toList()))
                .hasSize(40);
        assertThat(TechnologyCheck.GLOSSARY).allSatisfy(t -> {
            assertThat(t.definition()).doesNotContain("\n").endsWith(".").hasSizeLessThan(120);
            assertThat(t.aliases()).allSatisfy(alias -> assertThat(alias).isNotBlank());
        });
    }

    @Test
    void mavenAndGradleDeclareTheirArtifacts() {
        assertThat(TechnologyCheck.dependencies("pom.xml", """
                <project>
                  <artifactId>shop</artifactId>
                  <dependencies>
                    <!-- web -->
                    <dependency>
                      <groupId>org.springframework.boot</groupId>
                      <artifactId>spring-boot-starter-web</artifactId>
                    </dependency>
                    <dependency><groupId>org.postgresql</groupId><artifactId>postgresql</artifactId></dependency>
                  </dependencies>
                </project>""")).containsExactly("spring-boot-starter-web", "postgresql");
        assertThat(TechnologyCheck.dependencies("app/build.gradle.kts", """
                dependencies {
                    implementation("org.springframework.boot:spring-boot-starter-web")
                    // testImplementation("commented:out")
                    testImplementation 'org.junit.jupiter:junit-jupiter:5.10.0'
                    runtimeOnly "org.postgresql:postgresql"
                }""")).containsExactly("spring-boot-starter-web", "junit-jupiter", "postgresql");
    }

    @Test
    void packageJsonDeclaresItsDependencyAndDevDependencyKeys() {
        assertThat(TechnologyCheck.dependencies("package.json", """
                {
                  "name": "ky",
                  "scripts": { "test": "ava" },
                  "dependencies": { "@sindresorhus/is": "^7.0.0" },
                  "devDependencies": {
                    "typescript": "^5.4.0",
                    "ava": "^6.1.0"
                  }
                }""")).containsExactly("@sindresorhus/is", "typescript", "ava");
    }

    @Test
    void pythonProjectFilesDeclareNamesWithoutVersionsMarkersOrExtras() {
        assertThat(TechnologyCheck.dependencies("pyproject.toml", """
                [project]
                name = "requests"
                dependencies = [
                    "charset_normalizer>=2,<4",
                    # a comment
                    "idna>=2.5,<4",
                    "urllib3[socks]>=1.21.1,<3",
                    'certifi>=2017.4.17; python_version >= "3.8"',
                ]

                [project.optional-dependencies]
                socks = ["PySocks>=1.5.6"]
                """)).containsExactly("charset_normalizer", "idna", "urllib3", "certifi");
        assertThat(TechnologyCheck.dependencies("pyproject.toml", """
                [tool.poetry.dependencies]
                python = "^3.10"
                fastapi = "^0.110"
                sqlalchemy = { version = "^2.0", extras = ["asyncio"] }

                [tool.poetry.group.dev.dependencies]
                pytest = "^8"
                """)).containsExactly("fastapi", "sqlalchemy");
        assertThat(TechnologyCheck.dependencies("requirements.txt", """
                # runtime
                requests[socks]>=2
                flask==3.0.0  # web
                -r dev.txt
                --index-url https://example.invalid/simple

                gunicorn ; sys_platform != "win32"
                """)).containsExactly("requests", "flask", "gunicorn");
        assertThat(TechnologyCheck.dependencies("setup.cfg", """
                [options]
                install_requires =
                    click>=8
                    rich
                python_requires = >=3.9
                """)).containsExactly("click", "rich");
    }

    @Test
    void goModDeclaresSingleAndBlockRequirements() {
        assertThat(TechnologyCheck.dependencies("go.mod", """
                module github.com/spf13/cobra

                go 1.15

                require github.com/inconshreveable/mousetrap v1.1.0

                require (
                	github.com/cpuguy83/go-md2man/v2 v2.0.6
                	github.com/spf13/pflag v1.0.6 // indirect
                )
                """)).containsExactly("github.com/inconshreveable/mousetrap", "github.com/cpuguy83/go-md2man/v2",
                "github.com/spf13/pflag");
    }

    private static final List<ProjectFile> PYPROJECT = List.of(new ProjectFile("pyproject.toml", 1, 40, ""));

    @Test
    void theEnglishAnswerDefinesSearchesAndListsTheDeclaredDependencies() {
        assertThat(TechnologyCheck.text(asked("Does requests use Kafka?"), 412, PYPROJECT,
                List.of("urllib3", "idna", "charset-normalizer", "certifi"))).isEqualTo("""
                **Kafka**: a distributed event-streaming platform for publishing and consuming messages between \
                services.

                This repository doesn't appear to use Kafka: it isn't mentioned in the indexed code, configuration \
                or build files (412 files searched).

                Its declared dependencies (from `pyproject.toml` [1]): `urllib3`, `idna`, `charset-normalizer`, \
                `certifi`.""");
    }

    @Test
    void theHinglishAnswerKeepsTheEnglishDefinition() {
        assertThat(TechnologyCheck.text(asked("kya isme Kafka use hua hai?"), 412, PYPROJECT, List.of("idna")))
                .isEqualTo("""
                        **Kafka**: a distributed event-streaming platform for publishing and consuming messages \
                        between services.

                        Yeh repository Kafka use karta hua nahi dikhta: indexed code, configuration aur build files \
                        mein iska koi zikr nahi mila (412 files dekhi gayi).

                        Iski declared dependencies (`pyproject.toml` [1] se): `idna`.""");
    }

    @Test
    void anUnknownTechnologyGetsNoDefinitionAndLongListsAndMissingProjectFilesAreSaidPlainly() {
        List<String> many = IntStream.rangeClosed(1, 18).mapToObj(i -> "dep" + i).toList();
        String text = TechnologyCheck.text(asked("Does it use Sentry?"), 9, PYPROJECT, many);

        assertThat(text).startsWith("This repository doesn't appear to use Sentry:")
                .contains("`dep15`, and 3 more.").doesNotContain("`dep16`");
        assertThat(TechnologyCheck.text(asked("Does it use Kafka?"), 9, List.of(), List.of()))
                .endsWith("No project or build file is indexed, so its declared dependencies can't be listed.");
    }

    @Test
    void searchTermsMatchWholeNamesThatMayHoldPunctuation() {
        assertThat(TechnologyCheck.wholeWord("next.config"))
                .isEqualTo("(^|[^[:alnum:]_])next\\.config([^[:alnum:]_]|$)");
        assertThat(TechnologyCheck.wholeWord("@aws-sdk")).isEqualTo("(^|[^[:alnum:]_])@aws-sdk([^[:alnum:]_]|$)");
        assertThat(TechnologyCheck.EVIDENCE_SQL).contains("WHERE r.id = ? AND r.user_id = ?")
                .contains("c.content ~* ANY(?::text[])").contains("c.file_path ~* ANY(?::text[])");
        assertThat(TechnologyCheck.PROJECT_FILES_SQL).contains("JOIN repos r ON r.id = c.repo_id")
                .contains("WHERE c.repo_id = ? AND r.user_id = ?");
    }

    @SuppressWarnings("unchecked")
    static JdbcTemplate index(String hit, long files, String path, String content) throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.query(eq(TechnologyCheck.EVIDENCE_SQL), any(PreparedStatementSetter.class),
                any(ResultSetExtractor.class))).thenReturn(new TechnologyCheck.Evidence(hit, files));
        ResultSet rs = mock(ResultSet.class);
        when(rs.getString("file_path")).thenReturn(path);
        when(rs.getString("content")).thenReturn(content);
        when(rs.getInt("start_line")).thenReturn(1);
        doAnswer(inv -> {
            if (path != null) {
                inv.<RowCallbackHandler>getArgument(1).processRow(rs);
            }
            return null;
        }).when(jdbc).query(eq(TechnologyCheck.PROJECT_FILES_SQL), any(RowCallbackHandler.class), anyLong(),
                anyLong(), anyInt());
        return jdbc;
    }

    @Test
    void nothingMentioningKafkaGivesTheAnswerCitingTheProjectFile() throws Exception {
        JdbcTemplate jdbc = index(null, 412, "pyproject.toml", "[project]\ndependencies = [\"idna\", \"certifi\"]");

        Optional<TechnologyCheck.Answer> a = new TechnologyCheck(jdbc)
                .answer(USER, repo(REPO, USER, "psf/requests", SHA), asked("Does requests use Kafka?"));

        assertThat(a).hasValueSatisfying(answer -> {
            assertThat(answer.text()).contains("(412 files searched)").endsWith("`idna`, `certifi`.");
            assertThat(answer.citations()).singleElement().satisfies(c -> {
                assertThat(c.filePath()).isEqualTo("pyproject.toml");
                assertThat(c.startLine()).isEqualTo(1);
                assertThat(c.endLine()).isEqualTo(2);
                assertThat(c.url()).contains("psf/requests/blob/" + SHA + "/pyproject.toml#L1-L2");
            });
        });
    }

    @Test
    void anyMentionOrAnEmptyIndexLeavesTheQuestionToTheNormalPath() throws Exception {
        JdbcTemplate found = index("package.json", 80, "package.json", "{}");
        assertThat(new TechnologyCheck(found).answer(USER, repo(REPO, USER, "octo/shop", SHA),
                asked("Does it use Redis?"))).isEmpty();
        verify(found, never()).query(eq(TechnologyCheck.PROJECT_FILES_SQL), any(RowCallbackHandler.class),
                anyLong(), anyLong(), anyInt());

        assertThat(new TechnologyCheck(index(null, 0, null, null)).answer(USER, repo(REPO, USER, "octo/shop", SHA),
                asked("Does it use Redis?"))).isEmpty();
    }

    @Test
    void aDependencyNameTheOutputGuardWouldChangeLeavesTheQuestionToTheNormalPath() throws Exception {
        JdbcTemplate jdbc = index(null, 12, "package.json",
                "{\"dependencies\": {\"AKIAIOSFODNN7EXAMPLE\": \"1.0.0\"}}");     // AWS's documented example key

        assertThat(new TechnologyCheck(jdbc).answer(USER, repo(REPO, USER, "octo/shop", SHA),
                asked("Does it use Kafka?"))).isEmpty();
    }

    @Test
    void aDependencyNameWithAHiddenCharacterLeavesTheQuestionToTheNormalPath() throws Exception {
        // a package.json key is any string; a zero-width space in it could make one name look like another
        JdbcTemplate jdbc = index(null, 12, "package.json",
                "{\"dependencies\": {\"left\u200Bpad\": \"1.3.0\", \"lodash\": \"4.17.21\"}}");

        assertThat(new TechnologyCheck(jdbc).answer(USER, repo(REPO, USER, "octo/shop", SHA),
                asked("Does it use Kafka?"))).isEmpty();
        // the same file without the hidden character is answered
        JdbcTemplate plain = index(null, 12, "package.json",
                "{\"dependencies\": {\"left-pad\": \"1.3.0\", \"lodash\": \"4.17.21\"}}");
        assertThat(new TechnologyCheck(plain).answer(USER, repo(REPO, USER, "octo/shop", SHA),
                asked("Does it use Kafka?"))).hasValueSatisfying(a -> assertThat(a.text())
                .endsWith("`left-pad`, `lodash`."));
    }

    @Test
    void theCitationPointsAtTheProjectFileLines() {
        Citation c = Citation.of(1, "octo/shop", SHA, "go.mod", 1, 9, null);
        assertThat(c.url()).endsWith("/go.mod#L1-L9");
    }
}
