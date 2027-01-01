package io.github.syedayan990.codesentinel.rag;

import io.github.syedayan990.codesentinel.rag.RepoMapBuilder.TypeRow;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The repository map excerpt. Mocked JDBC; no database. */
class RepoMapBuilderTest {

    private static TypeRow type(String name, String kind, String path, String annotations) {
        return new TypeRow(name, kind, path, annotations);
    }

    @Test
    void mapListsPackagesTypesAnnotationsAndFilesImportantPackagesFirst() {
        String map = RepoMapBuilder.render(List.of(
                type("Vet", "CLASS", "src/main/java/org/x/vet/Vet.java", "Annotations: @Entity @Table(name = \"vets\")"),
                type("OwnerController", "CLASS", "src/main/java/org/x/owner/OwnerController.java",
                        "Annotations: @Controller @RequestMapping(\"/owners\")"),
                type("OwnerRepository", "INTERFACE", "src/main/java/org/x/owner/OwnerRepository.java", null),
                type("PetClinicApplication", "CLASS", "src/main/java/org/x/PetClinicApplication.java",
                        "Annotations: @SpringBootApplication"),
                type("Kind", "ENUM", "src/main/java/org/x/vet/Kind.java", null),
                type("PetDto", "RECORD", "src/main/java/org/x/owner/PetDto.java", null)),
                List.of("src/main/resources/static/x.json", "pom.xml", "README.md",
                        "src/main/resources/application.yml", "src/main/resources/db/migration/V1__init.sql"));

        assertThat(map).startsWith("Repository map");
        int app = map.indexOf("package org.x\n");
        int owner = map.indexOf("package org.x.owner\n");
        int vet = map.indexOf("package org.x.vet\n");
        assertThat(app).isPositive().isLessThan(owner);      // the @SpringBootApplication package first
        assertThat(owner).isLessThan(vet);                    // then controllers
        assertThat(map).contains("  CLASS PetClinicApplication @SpringBootApplication\n")
                .contains("  CLASS OwnerController @Controller @RequestMapping(\"/owners\")\n")
                .contains("  INTERFACE OwnerRepository\n")
                .contains("  RECORD PetDto\n")
                .contains("  ENUM Kind\n")
                .contains("  CLASS Vet @Entity @Table\n");      // stereotype names only; @Table's arguments are dropped
        // files: README, build, application config, migrations, then the rest
        int readme = map.indexOf("  README.md");
        int pom = map.indexOf("  pom.xml");
        int yml = map.indexOf("  src/main/resources/application.yml");
        int sql = map.indexOf("  src/main/resources/db/migration/V1__init.sql");
        int json = map.indexOf("  src/main/resources/static/x.json");
        assertThat(List.of(readme, pom, yml, sql, json)).isSorted();
        assertThat(map).contains("Indexed non-Java files:");
    }

    @Test
    void theMapIsCappedNearFiveThousandCharactersAndKeepsTheFileSection() {
        List<TypeRow> many = new ArrayList<>();
        IntStream.range(0, 600).forEach(i -> many.add(type("Type" + i, "CLASS",
                "src/main/java/org/x/p" + (i % 40) + "/Type" + i + ".java", null)));
        String map = RepoMapBuilder.render(many, List.of("README.md", "pom.xml"));

        assertThat(map.length()).isLessThanOrEqualTo(RepoMapBuilder.MAX_CHARS);
        assertThat(map).contains("... (more types not shown)").contains("  README.md").contains("  pom.xml");
    }

    @Test
    void anEmptyIndexHasNoMap() {
        assertThat(RepoMapBuilder.render(List.of(), List.of())).isNull();
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        assertThat(new RepoMapBuilder(jdbc).build(7L, 10L)).isEmpty();
    }

    @Test
    @SuppressWarnings("unchecked")
    void buildQueriesOnlyTheAuthorizedRepositoryAndReturnsTheSyntheticExcerpt() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.query(eq(RepoMapBuilder.TYPES_SQL), any(RowMapper.class), eq(10L), eq(7L), eq(RepoMapBuilder.MAX_TYPES)))
                .thenReturn(List.of(type("App", "CLASS", "src/main/java/a/App.java", "Annotations: @SpringBootApplication")));
        when(jdbc.queryForList(RepoMapBuilder.FILES_SQL, String.class, 10L, 7L, RepoMapBuilder.MAX_FILES))
                .thenReturn(List.of("README.md"));

        ScoredChunk map = new RepoMapBuilder(jdbc).build(7L, 10L).orElseThrow();

        RetrievedChunk c = map.chunk();
        assertThat(c.id()).isEqualTo(RepoMapBuilder.MAP_ID).isEqualTo(-1L);
        assertThat(c.filePath()).isEqualTo("repository-map");
        assertThat(c.chunkType()).isEqualTo("REPO_MAP");
        assertThat(c.startLine()).isZero();
        assertThat(c.endLine()).isZero();
        assertThat(c.symbolName()).isNull();
        assertThat(c.content()).contains("CLASS App @SpringBootApplication").contains("README.md");
        assertThat(RepoMapBuilder.isMap(c)).isTrue();
        verify(jdbc).query(eq(RepoMapBuilder.TYPES_SQL), any(RowMapper.class), eq(10L), eq(7L), eq(RepoMapBuilder.MAX_TYPES));
    }

    @Test
    void everyQueryFiltersByRepositoryAndOwner() {
        for (String sql : List.of(RepoMapBuilder.TYPES_SQL, RepoMapBuilder.FILES_SQL)) {
            assertThat(sql).contains("JOIN repos r ON r.id = ").contains("repo_id = ? AND r.user_id = ?");
        }
    }

    @Test
    void packagesAreDerivedFromSourceRootsOrFolders() {
        assertThat(RepoMapBuilder.packageOf("src/main/java/com/acme/owner/Owner.java")).isEqualTo("com.acme.owner");
        assertThat(RepoMapBuilder.packageOf("module/src/main/java/com/acme/App.java")).isEqualTo("com.acme");
        assertThat(RepoMapBuilder.packageOf("src/main/java/App.java")).isEqualTo("(default)");
        assertThat(RepoMapBuilder.packageOf("tools/gen/Gen.java")).isEqualTo("tools.gen");
        assertThat(RepoMapBuilder.packageOf("App.java")).isEqualTo("(default)");
    }

    @Test
    void newLanguageTypesAreListedWithTheirFileAndThatFileIsNotListedAgain() {
        String map = RepoMapBuilder.render(List.of(
                type("Order", "CLASS", "app/services/order.py", "Annotations: @dataclass"),
                type("Server", "STRUCT", "internal/server/server.go", null),
                type("Props", "TYPE", "src/components/Widget.tsx", null),
                type("Geometry", "NAMESPACE", "src/models.ts", null),
                type("Owner", "CLASS", "src/main/java/org/x/owner/Owner.java", null)),
                List.of("README.md", "cmd/main.go"));

        assertThat(map).contains("package app.services\n  CLASS Order (order.py)\n")
                .contains("package internal.server\n  STRUCT Server (server.go)\n")
                .contains("  TYPE Props (Widget.tsx)\n")
                .contains("  NAMESPACE Geometry (models.ts)\n")
                .contains("  CLASS Owner\n")                   // a Java file is named after its type
                .contains("Indexed non-Java files:\n  README.md\n  cmd/main.go");
        assertThat(RepoMapBuilder.TYPES_SQL).contains("'STRUCT', 'TYPE', 'NAMESPACE'");
        // the file list leaves out every file that already appears through a top-level type
        assertThat(RepoMapBuilder.FILES_SQL).contains("AND NOT EXISTS (SELECT 1")
                .contains("s.repo_id = c.repo_id").contains("s.file_path = c.file_path")
                .contains("s.parent_name IS NULL")
                .contains("s.kind IN ('CLASS', 'INTERFACE', 'ENUM', 'STRUCT', 'TYPE', 'NAMESPACE')");
    }

    @Test
    void projectFilesOfEveryLanguageAreListedWithTheBuildFiles() {
        for (String f : List.of("pom.xml", "pyproject.toml", "setup.cfg", "requirements.txt", "package.json",
                "frontend/package.json", "go.mod")) {
            assertThat(RepoMapBuilder.fileImportance(f)).as(f).isEqualTo(1);
        }
        assertThat(RepoMapBuilder.fileImportance("tsconfig.json")).isEqualTo(5);
    }
}
