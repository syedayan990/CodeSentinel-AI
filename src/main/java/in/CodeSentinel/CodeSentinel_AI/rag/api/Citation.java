
package in.CodeSentinel.CodeSentinel_AI.rag.api;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.stream.Collectors;

public record Citation(
        int id,
        String filePath,
        int startLine,
        int endLine,
        String symbol,
        String url
) {

    /** Path of the synthetic repository-map excerpt (answer-policy fix issue 4); see {@code rag.RepoMapBuilder}. */
    public static final String REPOSITORY_MAP = "repository-map";

    /** Citation of the repository map: no file, no lines, no URL (it is generated, not a file in the repository). */
    public static Citation repositoryMap(int id) {
        return new Citation(id, REPOSITORY_MAP, 0, 0, null, null);
    }

    /** True for a {@link #repositoryMap} citation (static so it never becomes a JSON property). */
    public static boolean isRepositoryMap(Citation c) {
        return c != null && REPOSITORY_MAP.equals(c.filePath()) && c.url() == null;
    }

    public static Citation of(
            int id,
            String repoFullName,
            String commitSha,
            String filePath,
            int startLine,
            int endLine,
            String symbol
    ) {
        String encodedPath = Arrays.stream(filePath.split("/", -1))
                .map(segment -> URLEncoder.encode(
                        segment,
                        StandardCharsets.UTF_8
                ).replace("+", "%20"))
                .collect(Collectors.joining("/"));

        String url = "https://github.com/"
                + repoFullName
                + "/blob/"
                + commitSha
                + "/"
                + encodedPath
                + "#L" + startLine
                + "-L" + endLine;

        return new Citation(
                id,
                filePath,
                startLine,
                endLine,
                symbol,
                url
        );
    }
}
